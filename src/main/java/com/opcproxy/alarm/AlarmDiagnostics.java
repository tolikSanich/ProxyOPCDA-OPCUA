package com.opcproxy.alarm;

import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.repository.TagRepository;
import com.opcproxy.tags.TagRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/** Временная диагностика журнала алармов: показывает, где обрывается цепочка. */
@Slf4j
@Component
@RequiredArgsConstructor
public class AlarmDiagnostics {

    private final TagRepository tags;
    private final TagRegistry registry;
    private final JdbcTemplate jdbc;

    @Scheduled(initialDelay = 15_000, fixedDelay = 60_000)
    public void report() {
        try {
            List<Tag> all = tags.findAll();
            int withAttrs = 0, withActivePreset = 0, inRegistry = 0, withAlarmAttr = 0, alarmTrue = 0;

            for (Tag t : all) {
                // ФИКС: наличие в реестре считаем для ВСЕХ тегов. Раньше счётчик
                // стоял после фильтра «attributes пусто» — при attributes=0 у всех
                // тегов вывод «в реестре=0» был артефактом фильтра (реестр при этом
                // был заполнен). Вводил в заблуждение при разборе инцидентов.
                if (registry.getTagValue(t.getId()).isPresent()) {
                    inRegistry++;
                }
                String a = t.getAttributes();
                if (a == null || a.isBlank()) continue;
                withAttrs++;
                if (a.contains("\"highActive\":true") || a.contains("\"lowActive\":true")
                        || a.contains("\"highHighActive\":true") || a.contains("\"lowLowActive\":true")) {
                    withActivePreset++;
                }
                var tv = registry.getTagValue(t.getId()).orElse(null);
                if (tv == null) continue;
                inRegistry++;
                Map<String, com.opcproxy.core.Variant> attrs = tv.getAttributes();
                if (attrs == null || attrs.isEmpty()) continue;
                boolean has = attrs.keySet().stream().anyMatch(k -> k.endsWith(".alarm"));
                if (!has) continue;
                withAlarmAttr++;
                boolean any = attrs.entrySet().stream()
                        .filter(e -> e.getKey().endsWith(".alarm"))
                        .anyMatch(e -> e.getValue() != null && e.getValue().asBoolean(false));
                if (any) alarmTrue++;
            }

            Long rows = jdbc.queryForObject("SELECT count(*) FROM alarm_event", Long.class);

            log.info("ALARM-DIAG: тегов={} | attributes={} | активных уставок={} | в реестре={} "
                            + "| c .alarm-атрибутами={} | сейчас в аларме={} | строк в alarm_event={}",
                    all.size(), withAttrs, withActivePreset, inRegistry, withAlarmAttr, alarmTrue, rows);
            if (inRegistry == 0 && !all.isEmpty()) {
                log.warn("ALARM-DIAG: НИ ОДИН тег не найден в TagRegistry — реальная дыра "
                        + "(не путать с attributes): проверьте TagRegistry.init() и "
                        + "TagConfigChangedEvent после правок БД в обход TagService");
            }
            if (withAttrs == 0) {
                log.warn("ALARM-DIAG: ни у одного тега нет attributes → задайте уставки в карточке тега (вкладка Алармы)");
            } else if (withActivePreset == 0) {
                log.warn("ALARM-DIAG: attributes есть, но *Active=true нет → уставки не включены (High active / Low active)");
            } else if (withAlarmAttr == 0) {
                log.warn("ALARM-DIAG: уставки активны, но chain не выдаёт .alarm → проверьте "
                        + "TagRegistry.addAlarmIfPresent / TagAttributesConfig.effectiveAlarmEnabled()");
            } else if (alarmTrue == 0) {
                log.info("ALARM-DIAG: chain работает, алармов сейчас нет → журнал наполнится при пересечении уставки");
            } else if (rows != null && rows == 0) {
                log.warn("ALARM-DIAG: аларм активен, но строк нет → вставка падает; включите "
                        + "logging.level.com.opcproxy.alarm=DEBUG");
            }
        } catch (Exception e) {
            log.warn("ALARM-DIAG failed: {}", e.getMessage());
        }
    }
}