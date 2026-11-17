package com.opcproxy.tags;

import com.opcproxy.core.Quality;
import com.opcproxy.persistence.entity.HierarchyNode;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.repository.HierarchyNodeRepository;
import com.opcproxy.persistence.repository.TagRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Service
@RequiredArgsConstructor
public class AssetStatsService {

    private final TagRepository tagRepository;
    private final HierarchyNodeRepository hierarchyRepository;
    private final TagRegistry tagRegistry;
    private final ApplicationEventPublisher eventPublisher;

    private final Map<Long, NodeStatsDto> statsCache = new ConcurrentHashMap<>();
    private final Map<Long, Long> tagToNodeMap = new ConcurrentHashMap<>();
    private final Map<Long, Long> parentMap = new ConcurrentHashMap<>(); // Кеш связей
    private final Map<Long, TagState> lastStates = new ConcurrentHashMap<>();

    private record TagState(boolean isGood, boolean isAlarm) {}

    @EventListener(ApplicationReadyEvent.class)
    public void init() {
        rebuildCache();
        log.info("AssetStatsService initialized. Nodes in cache: {}", statsCache.size());
    }

    public synchronized void rebuildCache() {
        statsCache.clear();
        tagToNodeMap.clear();
        parentMap.clear();
        lastStates.clear();

        // 1. Загружаем все узлы и строим карту родителей
        List<HierarchyNode> allNodes = hierarchyRepository.findAll();
        for (HierarchyNode n : allNodes) {
            if (n.getParent() != null) {
                parentMap.put(n.getId(), n.getParent().getId());
            }
        }

        // 2. Загружаем все теги и строим карту привязки
        List<Tag> allTags = tagRepository.findAll();
        for (Tag tag : allTags) {
            if (tag.getHierarchyNode() != null) {
                tagToNodeMap.put(tag.getId(), tag.getHierarchyNode().getId());
            }
        }

        // 3. Первичный подсчет
        for (Tag tag : allTags) {
            Long nodeId = tagToNodeMap.get(tag.getId());
            if (nodeId != null) {
                boolean isGood = false;
                boolean isAlarm = false;

                TagValueSnapshot snap = tagRegistry.getSnapshot(tag.getId());
                if (snap != null) {
                    isGood = Quality.of(snap.quality()).isGood();
                    isAlarm = isAlarm(snap.attributes());
                }
                lastStates.put(tag.getId(), new TagState(isGood, isAlarm));
                applyDelta(nodeId, 1, isGood ? 1 : 0, isGood ? 0 : 1, isAlarm ? 1 : 0, false);
            }
        }

        // Оповещаем OPC UA об обновлении после пересборки
        for (Long nodeId : statsCache.keySet()) {
            eventPublisher.publishEvent(new AssetStatsUpdatedEvent(nodeId, getStats(nodeId)));
        }
    }

    @EventListener
    public void onTagValueUpdated(TagValueUpdatedEvent event) {
        Long tagId = event.getTagId();
        Long nodeId = tagToNodeMap.get(tagId);
        if (nodeId == null) return;

        boolean newIsGood = Quality.of(event.getQuality()).isGood();
        boolean newIsAlarm = isAlarm(event.getAttributes());

        TagState oldState = lastStates.getOrDefault(tagId, new TagState(false, false));

        int dGood = (newIsGood ? 1 : 0) - (oldState.isGood ? 1 : 0);
        int dBad = (!newIsGood ? 1 : 0) - (!oldState.isGood ? 1 : 0);
        int dAlarm = (newIsAlarm ? 1 : 0) - (oldState.isAlarm ? 1 : 0);

        if (dGood != 0 || dBad != 0 || dAlarm != 0) {
            lastStates.put(tagId, new TagState(newIsGood, newIsAlarm));
            applyDelta(nodeId, 0, dGood, dBad, dAlarm, true);
        }
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onTagConfigChanged(com.opcproxy.opcda.async.TagConfigChangedEvent event) {
        rebuildCache();
    }

    public NodeStatsDto getStats(Long nodeId) {
        if (nodeId == null) return NodeStatsDto.EMPTY;
        return statsCache.getOrDefault(nodeId, NodeStatsDto.EMPTY);
    }

    private void applyDelta(Long nodeId, int dTotal, int dGood, int dBad, int dAlarm, boolean publish) {
        Long currentId = nodeId;
        while (currentId != null) {
            final Long cid = currentId;
            NodeStatsDto updated = statsCache.compute(cid, (k, v) -> {
                if (v == null) v = NodeStatsDto.EMPTY;
                return new NodeStatsDto(
                        Math.max(0, v.totalTags() + dTotal),
                        Math.max(0, v.goodTags() + dGood),
                        Math.max(0, v.badTags() + dBad),
                        Math.max(0, v.activeAlarms() + dAlarm)
                );
            });
            if (publish) {
                eventPublisher.publishEvent(new AssetStatsUpdatedEvent(cid, updated));
            }
            // Идем к родителю по карте, без обращения к БД
            currentId = parentMap.get(cid);
        }
    }

    private boolean isAlarm(Map<String, com.opcproxy.core.Variant> attrs) {
        if (attrs == null || attrs.isEmpty()) return false;
        return attrs.entrySet().stream()
                .filter(e -> e.getKey().endsWith(".alarm"))
                .anyMatch(e -> e.getValue() != null && e.getValue().asBoolean(false));
    }
}