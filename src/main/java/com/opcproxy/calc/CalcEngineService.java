package com.opcproxy.calc;

import com.opcproxy.core.Quality;
import com.opcproxy.core.SubscriptionState;
import  com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.enums.DataType;
import com.opcproxy.persistence.enums.SourceType;
import com.opcproxy.persistence.repository.TagRepository;
import com.opcproxy.tags.TagRegistry;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class CalcEngineService {
    private static final long CACHE_TTL_MS = 5_000;
    /** Паттерн для вызовов функций качества */

    private volatile List<Tag> calcCache = List.of();
    private volatile long cacheAt = 0;
    private final TagRepository tagRepository;
    private final TagRegistry tagRegistry;
    private final SpelCalcEngine engine;
    private final CalcDependencyValidator validator;
    private final AtomicBoolean running = new AtomicBoolean(true);

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        log.info("CalcEngine: ApplicationReadyEvent fired");
        Thread.ofVirtual().name("calc-engine").start(this::loop);
        log.info("CalcEngine started (virtual thread)");
    }

    @org.springframework.transaction.event.TransactionalEventListener(
            phase = org.springframework.transaction.event.TransactionPhase.AFTER_COMMIT,
            fallbackExecution = true)
    public void onTagConfigChanged(com.opcproxy.opcda.async.TagConfigChangedEvent e) {
        cacheAt = 0;
    }

    private List<Tag> calcTags() {
        long now = System.currentTimeMillis();
        if (cacheAt == 0 || now - cacheAt > CACHE_TTL_MS) {
            calcCache = tagRepository.findActiveCalc(SourceType.CALC);
            cacheAt = now;
        }
        return calcCache;
    }

    @PreDestroy
    public void stop() {
        running.set(false);
    }

    private void loop() {
        long lastLog = 0;
        while (running.get()) {
            long nextDue = Long.MAX_VALUE;
            try {
                List<Tag> calcTags = calcTags();

                // ДИАГНОСТИКА:
                if (System.currentTimeMillis() - lastLog > 5000) {
                    lastLog = System.currentTimeMillis();
                    log.info("CalcEngine: found {} active CALC tag(s)", calcTags.size());
                }

                lastCalc.keySet().retainAll(
                        calcTags.stream().map(Tag::getId).collect(Collectors.toSet()));

                for (Tag tag : calcTags) {
                    long period = tag.getRefreshPeriodMs() != null ? tag.getRefreshPeriodMs() : 1000L;
                    if (isDue(tag, period, System.currentTimeMillis())) {
                        recalculate(tag);
                        markCalculated(tag.getId(), System.currentTimeMillis());
                    }
                    long due = lastCalcOrDefault(tag.getId()) + period;
                    nextDue = Math.min(nextDue, due);
                }
            } catch (Exception e) {
                log.warn("CalcEngine cycle error: {}", e.getMessage(), e); // ДОБАВИТЬ e для stacktrace
            }
            long sleep = Math.clamp(nextDue - System.currentTimeMillis(), 10, 200);
            try {
                Thread.sleep(sleep);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        log.info("CalcEngine stopped");
    }

    private final Map<Long, Long> lastCalc = new java.util.concurrent.ConcurrentHashMap<>();

    private boolean isDue(Tag tag, long period, long now) {
        return now >= lastCalcOrDefault(tag.getId()) + period;
    }

    private long lastCalcOrDefault(Long id) {
        return lastCalc.getOrDefault(id, 0L);
    }

    private void markCalculated(Long id, long ts) {
        lastCalc.put(id, ts);
    }

    private void recalculate(Tag tag) {
        try {
            Map<String, Object> inputValues = buildCalcContext(tag);
            Map<String, String> aliasToTag  = buildAliasToTagMap(tag);
            DependencyQuality worst = evaluateWorstQuality(tag);
            switch (worst) {
                case UNAVAILABLE -> {
                    tagRegistry.updateTagValue(tag.getId(), null,
                            "Bad_DependencyUnavailable", Instant.now());
                    return;
                }
                case BAD -> {
                    tagRegistry.updateTagValue(tag.getId(), null,
                            "Bad_DependencyBad", Instant.now());
                    return;
                }
                default -> { /* GOOD или UNCERTAIN — продолжаем */ }
            }
            Object raw = engine.evaluate(tag.getId(), tag.getExpression(),
                    inputValues, aliasToTag);
            Object result = coerce(raw, tag.getDataType());
            if (result == null) {
                tagRegistry.updateTagValue(tag.getId(), null, "Bad_TypeMismatch", Instant.now());
                return;
            }
            String quality = worst == DependencyQuality.UNCERTAIN
                    ? "Uncertain_DependencyUncertain" : "Good";
            tagRegistry.updateTagValue(tag.getId(), result, quality, Instant.now());
            log.info("CalcEngine: calculated '{}' = {} (quality: {})", tag.getName(), result, quality);
        } catch (IllegalArgumentException e) {
            log.debug("Calc '{}' config error: {}", tag.getName(), e.getMessage());
            tagRegistry.updateTagValue(tag.getId(), null, "Bad_Configuration", Instant.now());
        } catch (Exception e) {
            log.warn("Calc '{}' failed: {} ({})",
                    tag.getName(), e.getMessage(), e.getClass().getSimpleName(), e);
            tagRegistry.updateTagValue(tag.getId(), null, "Bad_CalculationError", Instant.now());
        }
    }
    /** A -> "Tank1_Level"; литералы и невалидные ссылки пропускаются. */
    private Map<String, String> buildAliasToTagMap(Tag tag) {
        Map<String, String> vars = CalcVariables.parse(tag.getCalcVariables());
        Map<String, String> out = new HashMap<>();
        for (Map.Entry<String, String> e : vars.entrySet()) {
            String tagName = CalcVariables.tagNameOf(e.getValue());
            if (tagName != null && !tagName.isBlank()) out.put(e.getKey(), tagName);
        }
        return out;
    }


    /** Формирует контекст SpEL: переменные A..Z + legacy-ссылки #TagName + теги из функций качества. */
    private Map<String, Object> buildCalcContext(Tag tag) {
        Map<String, Object> ctx = new HashMap<>();
        Map<String, String> vars = CalcVariables.parse(tag.getCalcVariables());
        Set<String> varKeys = vars.keySet();

        // 1. Переменные A..Z из calcVariables
        for (Map.Entry<String, String> e : vars.entrySet()) {
            String raw = e.getValue();
            String tagName = CalcVariables.tagNameOf(raw);
            // P6: если без '#', но имя совпадает с тегом — это ссылка на тег
            if (tagName == null && raw != null) {
                String trimmed = raw.trim();
                if (!trimmed.isEmpty()
                        && !trimmed.startsWith("'") && !trimmed.startsWith("\"")
                        && tagRegistry.getTagValueByName(trimmed).isPresent()) {
                    tagName = trimmed;
                }
            }
            if (tagName != null) {
                var tv = tagRegistry.getTagValueByName(tagName).orElse(null);
                ctx.put(e.getKey(), tv != null ? tv.getValue() : null);
            } else {
                ctx.put(e.getKey(), parseLiteral(raw));
            }
        }

        // 2. Прямые ссылки #TagName (кроме переменных и функций)
        for (String ref : validator.extractRefs(tag.getExpression())) {
            if (varKeys.contains(ref) || CalcVariables.isFunction(ref)) continue;
            var tv = tagRegistry.getTagValueByName(ref).orElse(null);
            ctx.put(ref, tv != null ? tv.getValue() : null);
        }

        return ctx;
    }

    /**
     * P-C: оценка худшего качества среди value-зависимостей (без аргументов
     * функций качества — см. {@code valueDependenciesOf}).
     *
     * <p>Явно разделяет «нет данных» и «данные плохие»:
     * <ul>
     *   <li>{@link SubscriptionState#DISCONNECTED} / {@link SubscriptionState#NOT_REGISTERED}
     *       → {@link DependencyQuality#UNAVAILABLE};</li>
     *   <li>{@code Bad_NotFound}, {@code Bad_CommunicationFailure}, {@code Bad_DataLost},
     *       {@code Bad_DependencyUnavailable} → {@link DependencyQuality#UNAVAILABLE};</li>
     *   <li>{@code Bad_DependencyBad} → {@link DependencyQuality#BAD} (проброс вверх);</li>
     *   <li>{@code Bad_Disabled}, {@code Bad_Configuration}, {@code Bad_CalculationError},
     *       {@code Bad_TypeMismatch} → {@link DependencyQuality#BAD} (канал есть, данные недействительны);</li>
     *   <li>{@code Uncertain*} → {@link DependencyQuality#UNCERTAIN} (если нет более серьёзных);</li>
     *   <li>{@code Good*} → не ухудшает.</li>
     * </ul>
     *
     * <p><b>public</b> — для unit-тестов (package-визибилити был бы достаточен,
     * но тесты лежат в другом пакете).
     */
    public DependencyQuality evaluateWorstQuality(Tag tag) {
        DependencyQuality worst = DependencyQuality.GOOD;

        for (String tagName : validator.valueDependenciesOf(tag)) {
            var tv = tagRegistry.getTagValueByName(tagName).orElse(null);
            if (tv == null) return DependencyQuality.UNAVAILABLE;

            var snap = tv.snapshot();

            // 1. Транспортное состояние — приоритетнее строки качества.
            if (snap.subscriptionState() == SubscriptionState.DISCONNECTED
                    || snap.subscriptionState() == SubscriptionState.NOT_REGISTERED) {
                return DependencyQuality.UNAVAILABLE;
            }

            // 2. Подкоды «нет данных» (P-C: даже при ERROR sub → UNAVAILABLE).
            Quality q = snap.qualityLevel();
            if (q == Quality.BAD_NOT_CONNECTED
                    || q == Quality.BAD_NOT_FOUND
                    || q == Quality.BAD_COMMUNICATION_FAILURE
                    || q == Quality.BAD_DATA_LOST
                    || q == Quality.BAD_DEPENDENCY_UNAVAILABLE) {
                return DependencyQuality.UNAVAILABLE;
            }

            // 3. BAD (данные есть, но недействительны).
            if (q.isBad()) {
                if (worst == DependencyQuality.GOOD) worst = DependencyQuality.BAD;
                continue;
            }

            // 4. UNCERTAIN — только если пока нет BAD/UNAVAILABLE.
            if (q.isUncertain()) {
                if (worst == DependencyQuality.GOOD) worst = DependencyQuality.UNCERTAIN;
            }
            // GOOD — не ухудшает.
        }
        return worst;
    }


    private Object parseLiteral(String s) {
        if (s == null || s.isBlank()) return null;
        String v = s.trim();
        if ("true".equalsIgnoreCase(v)) return Boolean.TRUE;
        if ("false".equalsIgnoreCase(v)) return Boolean.FALSE;
        if (v.length() >= 2 && ((v.startsWith("'") && v.endsWith("'"))
                || (v.startsWith("\"") && v.endsWith("\"")))) {
            return v.substring(1, v.length() - 1);
        }
        try {
            if (v.contains(".") || v.contains("e") || v.contains("E")) return Double.parseDouble(v);
            return Long.parseLong(v);
        } catch (NumberFormatException e) {
            return v;
        }
    }

    private Object coerce(Object raw, DataType type) {
        if (raw == null) return null;
        try {
            return switch (type) {
                case BOOLEAN -> raw instanceof Boolean b ? b : Boolean.parseBoolean(raw.toString());
                case DOUBLE -> ((Number) raw).doubleValue();
                case FLOAT -> ((Number) raw).floatValue();
                case INT32 -> raw instanceof Number n ? n.intValue()
                        : (int) Double.parseDouble(raw.toString());
                case UINT32, INT16, UINT16 -> ((Number) raw).intValue();
                case BYTE, SBYTE -> ((Number) raw).byteValue();
                case STRING -> raw.toString();
                case DATETIME -> raw instanceof Instant i ? i : Instant.parse(raw.toString());
                default -> raw;
            };
        } catch (Exception e) {
            return null;
        }
    }
    /**
     * P-C: уровень «плохости» зависимостей CALC-тега.
     * Разделяет {@link #UNAVAILABLE} (нет канала/входа) и {@link #BAD}
     * (данные есть, но плохие) — для подкодов {@code Bad_DependencyUnavailable}
     * vs {@code Bad_DependencyBad}.
     */
    public enum DependencyQuality { GOOD, UNCERTAIN, BAD, UNAVAILABLE }
}