package com.opcproxy.alarm;

import com.opcproxy.core.Variant;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.repository.TagRepository;
import com.opcproxy.tags.TagAttributesConfig;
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
 *
 * <p>Конфигурация читается через {@link TagAttributesConfig}: per-level цвета
 * (tuning.color) и схема HH/H/LL/L. Прежний разбор плоских highColor/lowColor
 * давал один цвет на пару уровней и игнорировал выбранный в диалоге цвет,
 * а TagDialog пишет эти ключи как null.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AlarmEventRecorder {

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

    /**
     * Пересборка наблюдаемых уровней. Наблюдаем ВСЕ включённые уровни
     * (enabledLevels без подавления): подавление старшим меняет атрибут на
     * false, и этот переход тоже должен попасть в журнал (▽ HIGH при ▲ HH).
     */
    private void refreshWatches() {
        long now = System.currentTimeMillis();
        if (now - watchesAt < props.getTagRefreshMs()) return;
        watchesAt = now;
        try {
            List<Watch> out = new ArrayList<>();
            for (Tag t : tags.findAll()) {
                if (t.getId() == null) continue;
                TagAttributesConfig cfg = TagAttributesConfig.parse(t.getAttributes());
                if (!cfg.effectiveAlarmEnabled()) continue;

                // Масштаб: уставки в EU, если alarmOnScaledValue не выключен явно
                double k = cfg.scaleFactor() != null ? cfg.scaleFactor() : 1.0;
                double f = cfg.effectiveAlarmOnScaledValue() || k == 0 ? 1.0 : k;

                for (String level : cfg.enabledLevels()) {
                    Double preset = cfg.presetOf(level);
                    if (preset == null) continue;
                    out.add(new Watch(t.getId(), t.getName(), level, alarmKey(level),
                            preset * f, cfg.effectiveLevelColor(level)));
                }
            }
            watches = out;
            last.keySet().retainAll(out.stream()
                    .map(w -> w.tagId() + ":" + w.level()).toList());
        } catch (Exception e) {
            log.debug("alarm watches refresh: {}", e.getMessage());
        }
    }

    /** Ключ chain-атрибута уровня (совпадает с LevelAlarmChainItem). */
    private static String alarmKey(String level) {
        return switch (level) {
            case TagAttributesConfig.LEVEL_HH -> LevelAlarmChainItem.HIGHHIGH_ALARM;
            case TagAttributesConfig.LEVEL_H  -> LevelAlarmChainItem.HIGH_ALARM;
            case TagAttributesConfig.LEVEL_LL -> LevelAlarmChainItem.LOWLOW_ALARM;
            default -> LevelAlarmChainItem.LOW_ALARM;
        };
    }

    @Scheduled(fixedDelay = 3_600_000, initialDelay = 180_000)
    public void retention() {
        if (!props.isEnabled()) return;
        int n = service.purge(props.getRetentionDays());
        if (n > 0) log.info("alarm journal: удалено {} событий старше {} дн.", n, props.getRetentionDays());
    }
}