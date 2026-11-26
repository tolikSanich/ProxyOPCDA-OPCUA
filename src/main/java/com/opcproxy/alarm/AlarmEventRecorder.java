package com.opcproxy.alarm;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opcproxy.core.Variant;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.repository.TagRepository;
import com.opcproxy.tags.TagRegistry;
import com.opcproxy.tags.chain.item.LevelAlarmChainItem;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * H-6: регистрация переходов уставок.
 *
 * <p>Опрашивает атрибуты chain-аларма в TagRegistry (pull-модель, как HistoryRecorder),
 * ловит false→true и true→false и пишет события в alarm_event. Цвет и уставка
 * фиксируются на момент события — журнал остаётся достоверным при последующей
 * правке конфигурации тега.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AlarmEventRecorder {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String DEFAULT_HIGH = "#e53935";
    private static final String DEFAULT_LOW = "#1e88e5";

    private final TagRepository tags;
    private final TagRegistry registry;
    private final AlarmEventService service;
    private final AlarmProperties props;

    private record Watch(long tagId, String name, String level, String attrKey,
                         double preset, String color) {}

    private volatile List<Watch> watches = List.of();
    private volatile long watchesAt;
    private final Map<String, Boolean> last = new ConcurrentHashMap<>();

    @Scheduled(fixedDelayString = "${app.alarm.sample-ms:500}")
    public void poll() {
        if (!props.isEnabled()) return;
        refreshWatches();
        List<Watch> ws = watches;
        if (ws.isEmpty()) return;

        Instant now = Instant.now();
        for (Watch w : ws) {
            var tvOpt = registry.getTagValue(w.tagId());
            if (tvOpt.isEmpty()) continue;
            var tv = tvOpt.get();
            Map<String, Variant> attrs = tv.getAttributes();
            Variant v = attrs == null ? null : attrs.get(w.attrKey());
            boolean active = v != null && v.asBoolean(false);

            String key = w.tagId() + ":" + w.level();
            Boolean prev = last.put(key, active);
            if (prev != null && prev == active) continue;
            if (prev == null && !active) continue;   // первичная норма — не событие

            Double value = null;
            Object raw = tv.getValue();
            if (raw instanceof Number n) value = n.doubleValue();
            else if (raw instanceof Boolean b) value = b ? 1.0 : 0.0;

            Instant ts = tv.getTimestamp() != null ? tv.getTimestamp() : now;
            service.insert(w.tagId(), w.name(), ts, w.level(), active,
                    value, w.preset(), tv.getQuality(), w.color());
        }
    }

    private void refreshWatches() {
        long now = System.currentTimeMillis();
        if (now - watchesAt < props.getTagRefreshMs()) return;
        watchesAt = now;
        try {
            List<Watch> out = new ArrayList<>();
            for (Tag t : tags.findAll()) {
                if (t.getId() == null || t.getAttributes() == null || t.getAttributes().isBlank()) continue;
                Map<String, Object> m = parse(t.getAttributes());
                if (m.isEmpty() || Boolean.FALSE.equals(bool(m.get("alarmEnabled")))) continue;

                Double k = dbl(m.get("scaleFactor"));
                double f = Boolean.FALSE.equals(bool(m.get("alarmOnScaledValue"))) && k != null && k != 0 ? k : 1.0;
                String hi = str(m.get("highColor"), DEFAULT_HIGH);
                String lo = str(m.get("lowColor"), DEFAULT_LOW);

                add(out, t, m, "highHighPreset", "highHighActive", "HH", LevelAlarmChainItem.HIGHHIGH_ALARM, hi, f);
                add(out, t, m, "highPreset", "highActive", "HIGH", LevelAlarmChainItem.HIGH_ALARM, hi, f);
                add(out, t, m, "lowPreset", "lowActive", "LOW", LevelAlarmChainItem.LOW_ALARM, lo, f);
                add(out, t, m, "lowLowPreset", "lowLowActive", "LL", LevelAlarmChainItem.LOWLOW_ALARM, lo, f);
            }
            watches = out;
            last.keySet().retainAll(out.stream().map(w -> w.tagId() + ":" + w.level()).toList());
        } catch (Exception e) {
            log.debug("alarm watches refresh: {}", e.getMessage());
        }
    }

    private static void add(List<Watch> out, Tag t, Map<String, Object> m,
                            String presetKey, String activeKey, String level, String attrKey,
                            String color, double f) {
        Double p = dbl(m.get(presetKey));
        if (p == null || !Boolean.TRUE.equals(bool(m.get(activeKey)))) return;
        out.add(new Watch(t.getId(), t.getName(), level, attrKey, p * f, color));
    }

    @Scheduled(fixedDelay = 3_600_000, initialDelay = 180_000)
    public void retention() {
        if (!props.isEnabled()) return;
        int n = service.purge(props.getRetentionDays());
        if (n > 0) log.info("alarm journal: удалено {} событий старше {} дн.", n, props.getRetentionDays());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parse(String json) {
        try {
            Map<String, Object> m = JSON.readValue(json, Map.class);
            return m == null ? Map.of() : m;
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static Double dbl(Object o) {
        if (o instanceof Number n) return n.doubleValue();
        if (o instanceof String s) { try { return Double.parseDouble(s.trim()); } catch (Exception ignore) { } }
        return null;
    }

    private static Boolean bool(Object o) {
        if (o instanceof Boolean b) return b;
        if (o instanceof String s) return Boolean.parseBoolean(s.trim());
        return null;
    }

    private static String str(Object o, String def) {
        return o instanceof String s && s.matches("#[0-9a-fA-F]{6}") ? s : def;
    }
}