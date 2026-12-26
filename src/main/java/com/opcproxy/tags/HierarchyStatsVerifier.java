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

import java.util.*;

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
    /** Защита от цикла в parent_id — как в AssetStatsService. */
    private static final int MAX_DEPTH = 64;

    private record Expected(long nodeId, String name, int total, int good, int bad, int alarms) {}

    /**
     * Эталон для сверки со stat-узлами OPC UA.
     *
     * <p>Правила ОБЯЗАНЫ совпадать с AssetStatsService, иначе сверка бессмысленна:
     * <ul>
     *   <li>агрегация вверх по дереву — узел видит теги всего поддерева;</li>
     *   <li>Good = транспорт CONNECTED И качество Good (TagValueSnapshot.statsGood);</li>
     *   <li>Bad = !Good — Uncertain и «нет данных» входят в Bad, как в UA-узлах.</li>
     * </ul>
     *
     * <p>Отличие от счётчиков экрана «По структуре завода» осознанное: там
     * Bad = Quality.isBad() (Uncertain не считается аварией для оператора).
     */
    @Scheduled(initialDelay = 25_000, fixedDelay = 30_000)
    public void verify() {
        try {
            List<HierarchyNode> all = nodes.findAll();
            if (all.isEmpty()) {
                log.info("HIER-STATS: узлов иерархии нет — статистика не проверяема. "
                        + "Создайте Plant/Unit на экране «Иерархия».");
                return;
            }

            Map<Long, Long> parentOf = new HashMap<>();
            for (HierarchyNode n : all) {
                if (n.getParent() != null) {
                    parentOf.put(n.getId(), n.getParent().getId());
                }
            }

            Map<Long, int[]> agg = new HashMap<>();
            int unbound = 0;
            for (Tag t : tags.findAll()) {
                var tv = registry.getTagValue(t.getId()).orElse(null);
                var snap = tv != null ? tv.snapshot() : null;
                boolean good = snap != null && snap.statsGood();
                boolean alarm = snap != null && hasActiveAlarm(snap.attributes());

                Long nodeId = t.getHierarchyNode() != null ? t.getHierarchyNode().getId() : null;
                if (nodeId == null) {
                    unbound++;
                    continue;
                }
                Long cur = nodeId;
                int depth = 0;
                Set<Long> seen = new HashSet<>();
                while (cur != null && depth++ < MAX_DEPTH && seen.add(cur)) {
                    int[] a = agg.computeIfAbsent(cur, k -> new int[4]);
                    a[0]++;
                    if (good) a[1]++; else a[2]++;
                    if (alarm) a[3]++;
                    cur = parentOf.get(cur);
                }
            }

            List<Expected> expected = new ArrayList<>();
            for (HierarchyNode n : all) {
                int[] a = agg.getOrDefault(n.getId(), new int[4]);
                expected.add(new Expected(n.getId(), n.getName(), a[0], a[1], a[2], a[3]));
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
            log.info("HIER-STATS: узлов={} | тегов без узла={} | правила совпадают с "
                            + "AssetStatsService — числа должны сходиться со stats-узлами в UaExpert (F5)",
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