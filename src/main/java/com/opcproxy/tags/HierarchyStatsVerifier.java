package com.opcproxy.tags;

import com.opcproxy.core.Variant;
import com.opcproxy.opcda.async.TagConfigChangedEvent;
import com.opcproxy.persistence.entity.HierarchyNode;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.repository.HierarchyNodeRepository;
import com.opcproxy.persistence.repository.TagRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Блок 2: сверка статистики узлов иерархии с фактическим составом тегов.
 *
 * <p>Считает ожидаемые TotalTags / GoodTags / BadTags / ActiveAlarms из БД и
 * TagRegistry и пишет их в лог — это эталон для сверки со stat-узлами OPC UA.
 *
 * <p>При изменении СОСТАВА (число тегов на узел / число непривязанных)
 * публикует TagConfigChangedEvent(null, null): его слушают AssetStatsService
 * (пересчёт кэша) и AddressSpaceBuilder (syncAll). Так stat-узлы новых узлов
 * получают ненулевые значения без перезапуска.
 *
 * <p>Качество в отпечаток НЕ входит: оно меняется постоянно (симулятор),
 * и пересчёт каждые 30 с только жёг бы CPU. Качество обновляется штатным
 * слушателем значений внутри AssetStatsService.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class HierarchyStatsVerifier {

    private final TagRepository tags;
    private final HierarchyNodeRepository nodes;
    private final TagRegistry registry;
    private final ApplicationEventPublisher events;

    private String lastFingerprint = "";

    private record Expected(long nodeId, String name, int total, int good, int bad, int alarms) {}

    @Scheduled(initialDelay = 25_000, fixedDelay = 30_000)
    public void verify() {
        try {
            List<HierarchyNode> all = nodes.findAll();
            if (all.isEmpty()) {
                log.info("HIER-STATS: узлов иерархии нет — статистика не проверяема. "
                        + "Создайте Plant/Unit на экране «Иерархия».");
                return;
            }

            Map<Long, List<Tag>> byNode = new HashMap<>();
            int unbound = 0;
            for (Tag t : tags.findAll()) {
                if (t.getHierarchyNode() == null) {
                    unbound++;
                } else {
                    byNode.computeIfAbsent(t.getHierarchyNode().getId(), k -> new ArrayList<>()).add(t);
                }
            }

            List<Expected> expected = new ArrayList<>();
            for (HierarchyNode n : all) {
                int total = 0, good = 0, bad = 0, alarms = 0;
                for (Tag t : byNode.getOrDefault(n.getId(), List.of())) {
                    total++;
                    var tv = registry.getTagValue(t.getId()).orElse(null);
                    String q = (tv == null || tv.getQuality() == null) ? "" : tv.getQuality();
                    if (q.startsWith("Good")) good++; else bad++;
                    if (tv != null && hasActiveAlarm(tv.getAttributes())) alarms++;
                }
                expected.add(new Expected(n.getId(), n.getName(), total, good, bad, alarms));
            }

            StringBuilder fp = new StringBuilder();
            for (Expected e : expected) {
                fp.append(e.nodeId()).append(':').append(e.total()).append(',');
            }
            fp.append("unbound=").append(unbound);
            String fingerprint = fp.toString();

            if (!fingerprint.equals(lastFingerprint)) {
                boolean first = lastFingerprint.isEmpty();
                lastFingerprint = fingerprint;
                if (!first) {
                    log.info("HIER-STATS: состав тегов изменился → принудительный пересчёт "
                            + "кэша статистики и синхронизация AddressSpace");
                }
                events.publishEvent(new TagConfigChangedEvent(null, null));
            }

            for (Expected e : expected) {
                log.info("HIER-STATS: узел {} '{}' → TotalTags={} GoodTags={} BadTags={} ActiveAlarms={}",
                        e.nodeId(), e.name(), e.total(), e.good(), e.bad(), e.alarms());
            }
            log.info("HIER-STATS: узлов={} | тегов без узла={} | "
                            + "сверьте эти числа со stat-узлами в UaExpert (F5 на папке узла)",
                    all.size(), unbound);
        } catch (Exception ex) {
            log.warn("HIER-STATS failed: {}", ex.getMessage());
        }
    }

    /** Аларм активен, если любой chain-атрибут *.alarm = true. */
    private static boolean hasActiveAlarm(Map<String, Variant> attrs) {
        if (attrs == null || attrs.isEmpty()) return false;
        for (var e : attrs.entrySet()) {
            if (e.getKey() != null && e.getKey().endsWith(".alarm")
                    && e.getValue() != null && e.getValue().asBoolean(false)) {
                return true;
            }
        }
        return false;
    }
}