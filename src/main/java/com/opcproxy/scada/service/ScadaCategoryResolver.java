package com.opcproxy.scada.service;

import com.opcproxy.opcda.async.TagConfigChangedEvent;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.enums.HierarchyNodeType;
import com.opcproxy.persistence.repository.TagRepository;
import com.opcproxy.tags.TagRegistry;
import com.opcproxy.ui.dto.HierarchyNodeDto;
import com.opcproxy.ui.services.HierarchyService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Активные категории тревог и состав поддеревьев — данные, а не enum.
 *
 * <p>categoryCode = {@code HierarchyNode.node} (slug) ближайших CATEGORY-предков.
 * Тег под «Пожаром» и «Ремонтом» одновременно даёт ОБА кода (union).
 *
 * <p>Активность категории берётся из chain-атрибутов реестра (*.alarm = true) —
 * тот же источник, что у AlarmEventRecorder и UA-цепочки, поэтому HMI,
 * журнал и UA-клиент не расходятся.
 *
 * <p>Индекс (структура + состав тегов) пересобирается по config-событию
 * с debounce 300 мс — burst импорта даёт один проход. Активные категории
 * считаются по индексу без обращения к БД.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ScadaCategoryResolver {

    private static final int MAX_DEPTH = 64;

    private final TagRepository tagRepository;
    private final HierarchyService hierarchyService;
    private final TagRegistry tagRegistry;

    private final AtomicBoolean dirty = new AtomicBoolean(true);

    /** Неизменяемый снимок: подменяется целиком, читатели не видят полусобранное. */
    private record Index(Map<Long, Long> parentOf,
                         Map<Long, String> categoryCodeOf,
                         Map<Long, Long> tagNode,
                         Map<Long, Set<Long>> subtreeTags) {
        static final Index EMPTY = new Index(Map.of(), Map.of(), Map.of(), Map.of());
    }

    private volatile Index index = Index.EMPTY;

    @EventListener(ApplicationReadyEvent.class)
    public void init() {
        rebuild();
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onTagConfigChanged(TagConfigChangedEvent event) {
        dirty.set(true);
    }

    @Scheduled(fixedDelay = 300)
    public void flushDirty() {
        if (dirty.compareAndSet(true, false)) {
            rebuild();
        }
    }

    /** Полный пересчёт индекса: узлы + привязки тегов + поддеревья. */
    public void rebuild() {
        try {
            List<HierarchyNodeDto> nodes = hierarchyService.findAllDtos();
            Map<Long, Long> parentOf = new HashMap<>();
            Map<Long, String> categoryCodeOf = new HashMap<>();
            Map<Long, List<Long>> kids = new HashMap<>();
            for (HierarchyNodeDto d : nodes) {
                if (d.id() == null) {
                    continue;
                }
                if (d.parentId() != null) {
                    parentOf.put(d.id(), d.parentId());
                    kids.computeIfAbsent(d.parentId(), k -> new ArrayList<>()).add(d.id());
                }
                if (d.nodeType() == HierarchyNodeType.CATEGORY) {
                    String code = d.node() == null || d.node().isBlank()
                            ? HierarchyService.slugify(d.name()) : d.node();
                    if (code != null && !code.isBlank()) {
                        categoryCodeOf.put(d.id(), code.trim().toLowerCase(Locale.ROOT));
                    }
                }
            }

            Map<Long, Long> tagNode = new HashMap<>();
            Map<Long, Set<Long>> subtree = new HashMap<>();
            for (Tag t : tagRepository.findAll()) {
                if (t.getId() == null || t.getHierarchyNode() == null
                        || t.getHierarchyNode().getId() == null) {
                    continue;
                }
                Long nid = t.getHierarchyNode().getId();
                tagNode.put(t.getId(), nid);
                // тег входит в поддерево каждого своего предка
                Long cur = nid;
                int guard = 0;
                Set<Long> seen = new HashSet<>();
                while (cur != null && guard++ < MAX_DEPTH && seen.add(cur)) {
                    subtree.computeIfAbsent(cur, k -> new LinkedHashSet<>()).add(t.getId());
                    cur = parentOf.get(cur);
                }
            }

            Map<Long, Set<Long>> frozen = new HashMap<>();
            subtree.forEach((k, v) -> frozen.put(k, Set.copyOf(v)));
            index = new Index(Map.copyOf(parentOf), Map.copyOf(categoryCodeOf),
                    Map.copyOf(tagNode), Map.copyOf(frozen));
            log.debug("SCADA-CAT: узлов={}, категорий={}, привязанных тегов={}",
                    parentOf.size(), categoryCodeOf.size(), tagNode.size());
        } catch (Exception e) {
            log.warn("SCADA-CAT: индекс не пересобран: {}", e.getMessage());
        }
    }

    /**
     * Коды категорий, где сейчас есть активный аларм. Без БД: обход
     * привязанных тегов + chain-атрибуты реестра + подъём по parent-карте.
     */
    public Set<String> activeCategories() {
        Index ix = index;
        if (ix.tagNode().isEmpty()) {
            return Set.of();
        }
        Set<String> out = new LinkedHashSet<>();
        for (Map.Entry<Long, Long> e : ix.tagNode().entrySet()) {
            if (!alarmActive(e.getKey())) {
                continue;
            }
            Long cur = e.getValue();
            int guard = 0;
            Set<Long> seen = new HashSet<>();
            while (cur != null && guard++ < MAX_DEPTH && seen.add(cur)) {
                String code = ix.categoryCodeOf().get(cur);
                if (code != null) {
                    out.add(code);
                }
                cur = ix.parentOf().get(cur);
            }
        }
        return out;
    }

    /** Теги узла и всех потомков; пустое множество — узел неизвестен/пуст. */
    public Set<Long> subtreeTags(Long nodeId) {
        return nodeId == null ? Set.of() : index.subtreeTags().getOrDefault(nodeId, Set.of());
    }

    /** Все CATEGORY-коды структуры — для палитры/легенды и инспектора. */
    public Set<String> knownCategories() {
        return Set.copyOf(index.categoryCodeOf().values());
    }

    private boolean alarmActive(Long tagId) {
        var tv = tagRegistry.getTagValue(tagId).orElse(null);
        if (tv == null || tv.getAttributes() == null) {
            return false;
        }
        for (var e : tv.getAttributes().entrySet()) {
            if (e.getKey() != null && e.getKey().endsWith(".alarm")
                    && e.getValue() != null && e.getValue().asBoolean(false)) {
                return true;
            }
        }
        return false;
    }
}