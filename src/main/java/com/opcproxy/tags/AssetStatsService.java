package com.opcproxy.tags;

import com.opcproxy.core.Quality;
import com.opcproxy.core.SubscriptionState;
import com.opcproxy.core.Variant;
import com.opcproxy.opcda.async.TagConfigChangedEvent;
import com.opcproxy.persistence.entity.HierarchyNode;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.repository.HierarchyNodeRepository;
import com.opcproxy.persistence.repository.TagRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Статистика узлов иерархии (Asset Model) в реальном времени.
 *
 * <p>Считает TotalTags / GoodTags / BadTags / ActiveAlarms для узла и
 * агрегирует вверх по дереву через кэш родителей (без обращений к БД).
 *
 * <p>Инварианты:
 * <ul>
 *   <li>пересборка и обработка значений сериализованы одним монитором —
 *       слушатель не видит наполовину очищенные карты;</li>
 *   <li>события публикуются ВНЕ лока (UA-обновления не держат монитор);</li>
 *   <li>после пересборки событие приходит на КАЖДЫЙ узел иерархии, а не только
 *       на присутствующие в кэше — узел, потерявший все теги, получает нули;</li>
 *   <li>пересборка объединяется (debounce 300 мс): burst CSV-импорта даёт один
 *       проход вместо N;</li>
 *   <li>обход родителей защищён от цикла в parent_id;</li>
 *   <li>total задаётся только пересборкой — слушатель значений меняет лишь
 *       good/bad/alarm, поэтому счётчик тегов не дрейфует.</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AssetStatsService {

    /** Защита от цикла в parent_id при агрегации вверх. */
    private static final int MAX_DEPTH = 64;

    private final TagRepository tagRepository;
    private final HierarchyNodeRepository hierarchyRepository;
    private final TagRegistry tagRegistry;
    private final ApplicationEventPublisher eventPublisher;

    private final Map<Long, NodeStatsDto> statsCache = new ConcurrentHashMap<>();
    private final Map<Long, Long> tagToNodeMap = new ConcurrentHashMap<>();
    private final Map<Long, Long> parentMap = new ConcurrentHashMap<>();
    private final Map<Long, TagState> lastStates = new ConcurrentHashMap<>();

    /** Отложенная пересборка: burst событий конфигурации → один проход. */
    private final AtomicBoolean rebuildPending = new AtomicBoolean(false);

    private record TagState(boolean isGood, boolean isAlarm) {}

    @EventListener(ApplicationReadyEvent.class)
    public void init() {
        rebuildCache();
        log.info("AssetStatsService initialized. Nodes in cache: {}", statsCache.size());
    }

    /**
     * Конфигурация изменилась (тег создан/удалён/перепривязан, узел иерархии
     * изменён). Не пересобираем синхронно — помечаем и объединяем.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onTagConfigChanged(TagConfigChangedEvent event) {
        rebuildPending.set(true);
    }

    /** Debounce: не чаще одного прохода в 300 мс. */
    @Scheduled(fixedDelay = 300)
    public void flushPendingRebuild() {
        if (rebuildPending.compareAndSet(true, false)) {
            rebuildCache();
        }
    }

    public void rebuildCache() {
        List<AssetStatsUpdatedEvent> outbox = new ArrayList<>();
        synchronized (this) {
            Map<Long, NodeStatsDto> newStats = new HashMap<>();
            Map<Long, Long> newTagToNode = new HashMap<>();
            Map<Long, Long> newParents = new HashMap<>();
            Map<Long, TagState> newStates = new HashMap<>();
            Set<Long> allNodeIds = new LinkedHashSet<>();

            for (HierarchyNode n : hierarchyRepository.findAll()) {
                allNodeIds.add(n.getId());
                if (n.getParent() != null) {
                    newParents.put(n.getId(), n.getParent().getId());
                }
            }

            for (Tag tag : tagRepository.findAll()) {
                if (tag.getHierarchyNode() == null || tag.getId() == null) continue;
                Long nodeId = tag.getHierarchyNode().getId();
                newTagToNode.put(tag.getId(), nodeId);

                boolean isGood = false;
                boolean isAlarm = false;
                TagValueSnapshot snap = tagRegistry.getSnapshot(tag.getId());
                if (snap != null) {
                    // Статическая форма: вызывает только аксессоры снимка.
                    // Instance-метод snap.statsGood() на mock(TagValueSnapshot)
                    // возвращал false по умолчанию (inline mock maker мокает записи)
                    // и обнулял goodTags. Предикат остаётся единым — в TagValueSnapshot.
                    isGood = TagValueSnapshot.statsGood(
                            snap.subscriptionState(), snap.quality());
                    isAlarm = isAlarm(snap.attributes());
                }
                newStates.put(tag.getId(), new TagState(isGood, isAlarm));
                accumulate(newStats, newParents, nodeId,
                        1, isGood ? 1 : 0, isGood ? 0 : 1, isAlarm ? 1 : 0);
            }

            statsCache.clear();
            statsCache.putAll(newStats);
            tagToNodeMap.clear();
            tagToNodeMap.putAll(newTagToNode);
            parentMap.clear();
            parentMap.putAll(newParents);
            lastStates.clear();
            lastStates.putAll(newStates);

            // Событие на КАЖДЫЙ узел: пустой обязан получить нули.
            for (Long nodeId : allNodeIds) {
                outbox.add(new AssetStatsUpdatedEvent(nodeId,
                        statsCache.getOrDefault(nodeId, NodeStatsDto.EMPTY)));
            }
        }
        // Публикация вне лока.
        outbox.forEach(eventPublisher::publishEvent);
    }

    /**
     * Изменение значения/качества/атрибутов тега.
     * synchronized — тот же монитор, что у rebuildCache().
     */
    @EventListener
    public synchronized void onTagValueUpdated(TagValueUpdatedEvent event) {
        Long tagId = event.getTagId();
        Long nodeId = tagToNodeMap.get(tagId);
        if (nodeId == null) return;

        // Единый предикат из TagValueSnapshot — тот же, что в rebuildCache
        // и в HierarchyStatsVerifier. FORCE_GOOD не маскирует статистику:
        // Bad_DeviceFailure + FORCE_GOOD → subscriptionState=ERROR → Bad.
        boolean newIsGood = TagValueSnapshot.statsGood(
                event.getSubscriptionState(), event.getQuality());
        boolean newIsAlarm = isAlarm(event.getAttributes());

        TagState prev = lastStates.get(tagId);
        if (prev != null && prev.isGood() == newIsGood && prev.isAlarm() == newIsAlarm) {
            return;
        }
        boolean oldIsGood = prev != null && prev.isGood();
        boolean oldIsAlarm = prev != null && prev.isAlarm();
        lastStates.put(tagId, new TagState(newIsGood, newIsAlarm));

        // ФИКС: вычитаемое аларм-дельты было инвертировано — (oldIsAlarm ? 0 : 1).
        // Из-за этого false→true давало 0 (аларм не появлялся), true→false тоже 0
        // (не снимался), а неизменные состояния давали ±1. ActiveAlarms в UA
        // обновлялся только полной пересборкой кэша.
        applyDelta(nodeId, 0,
                (newIsGood ? 1 : 0) - (oldIsGood ? 1 : 0),
                (newIsGood ? 0 : 1) - (oldIsGood ? 0 : 1),
                (newIsAlarm ? 1 : 0) - (oldIsAlarm ? 1 : 0),
                true);
    }

    /** Текущая статистика узла; для неизвестного/пустого — нули. */
    public NodeStatsDto getStats(Long nodeId) {
        if (nodeId == null) return NodeStatsDto.EMPTY;
        return statsCache.getOrDefault(nodeId, NodeStatsDto.EMPTY);
    }

    // ------------------------------------------------------------------

    /** Применить дельту к узлу и всем предкам, с публикацией события. */
    private void applyDelta(Long nodeId, int dTotal, int dGood, int dBad, int dAlarm, boolean publish) {
        Long currentId = nodeId;
        int depth = 0;
        Set<Long> seen = new HashSet<>();
        while (currentId != null && depth++ < MAX_DEPTH) {
            if (!seen.add(currentId)) {
                log.warn("AssetStats: цикл в parent_id на узле {} — агрегация остановлена", currentId);
                break;
            }
            final Long cid = currentId;
            NodeStatsDto updated = statsCache.compute(cid, (k, v) -> {
                NodeStatsDto base = v == null ? NodeStatsDto.EMPTY : v;
                return new NodeStatsDto(
                        Math.max(0, base.totalTags() + dTotal),
                        Math.max(0, base.goodTags() + dGood),
                        Math.max(0, base.badTags() + dBad),
                        Math.max(0, base.activeAlarms() + dAlarm));
            });
            if (publish) {
                eventPublisher.publishEvent(new AssetStatsUpdatedEvent(cid, updated));
            }
            currentId = parentMap.get(cid);
        }
    }

    /** То же, но в локальные карты при пересборке (без публикации и без клампа). */
    private static void accumulate(Map<Long, NodeStatsDto> target, Map<Long, Long> parents,
                                   Long nodeId, int dTotal, int dGood, int dBad, int dAlarm) {
        Long currentId = nodeId;
        int depth = 0;
        Set<Long> seen = new HashSet<>();
        while (currentId != null && depth++ < MAX_DEPTH) {
            if (!seen.add(currentId)) break;
            NodeStatsDto base = target.getOrDefault(currentId, NodeStatsDto.EMPTY);
            target.put(currentId, new NodeStatsDto(
                    base.totalTags() + dTotal,
                    base.goodTags() + dGood,
                    base.badTags() + dBad,
                    base.activeAlarms() + dAlarm));
            currentId = parents.get(currentId);
        }
    }

    private boolean isAlarm(Map<String, Variant> attrs) {
        if (attrs == null || attrs.isEmpty()) return false;
        return attrs.entrySet().stream()
                .filter(e -> e.getKey() != null && e.getKey().endsWith(".alarm"))
                .anyMatch(e -> e.getValue() != null && e.getValue().asBoolean(false));
    }
}