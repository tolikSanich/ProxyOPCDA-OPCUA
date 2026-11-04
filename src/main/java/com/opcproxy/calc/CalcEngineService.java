package com.opcproxy.calc;

import com.opcproxy.persistence.entity.Tag;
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
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class CalcEngineService {
    private static final long CACHE_TTL_MS = 5_000;
    /** Паттерн для вызовов функций качества */
    private static final Pattern QUALITY_FUNC_CALL = Pattern.compile(
            "#(?:quality|isGood|isBad|isUncertain|timestamp)\\s*\\(\\s*['\"]([^'\"]+)['\"]\\s*\\)");

    private volatile List<Tag> calcCache = List.of();
    private volatile long cacheAt = 0;
    private final TagRepository tagRepository;
    private final TagRegistry tagRegistry;
    private final SpelCalcEngine engine;
    private final CalcDependencyValidator validator;
    private final AtomicBoolean running = new AtomicBoolean(true);

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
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
        while (running.get()) {
            long nextDue = Long.MAX_VALUE;
            try {
                List<Tag> calcTags = calcTags();
                lastCalc.keySet().retainAll(
                        calcTags.stream().map(Tag::getId).collect(Collectors.toSet()));
                long now = System.currentTimeMillis();
                for (Tag tag : calcTags) {
                    long period = tag.getRefreshPeriodMs() != null ? tag.getRefreshPeriodMs() : 1000L;
                    if (isDue(tag, period, now)) {
                        recalculate(tag);
                        markCalculated(tag.getId(), now);
                    }
                    long due = lastCalcOrDefault(tag.getId()) + period;
                    nextDue = Math.min(nextDue, due);
                }
            } catch (Exception e) {
                log.warn("CalcEngine cycle error: {}", e.getMessage());
            }
            long sleep = Math.min(200, Math.max(10, nextDue - System.currentTimeMillis()));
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
            Map<String, String> aliasToTag  = buildAliasToTagMap(tag);   // ← NEW
            int worst = evaluateWorstQuality(tag);
            if (worst == 2) {
                tagRegistry.updateTagValue(tag.getId(), null, "Bad_DependencyBad", Instant.now());
                return;
            }
            Object raw = engine.evaluate(tag.getId(), tag.getExpression(),
                    inputValues, aliasToTag);        // ← NEW
            Object result = coerce(raw, tag.getDataType());
            if (result == null) {
                tagRegistry.updateTagValue(tag.getId(), null, "Bad_TypeMismatch", Instant.now());
                return;
            }
            String quality = worst == 1 ? "Uncertain_DependencyUncertain" : "Good";
            tagRegistry.updateTagValue(tag.getId(), result, quality, Instant.now());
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

    /** Иерархия качества: 0=Good, 1=Uncertain, 2=Bad. */
    private int evaluateWorstQuality(Tag tag) {
        int worst = 0;
        for (String tagName : validator.dependenciesOf(tag)) {
            var tv = tagRegistry.getTagValueByName(tagName).orElse(null);
            String q = tv != null ? tv.getQuality() : null;
            if (tv == null || tv.getValue() == null || q == null || q.startsWith("Bad")) {
                return 2;
            }
            if (q.startsWith("Uncertain")) worst = 1;
        }
        return worst;
    }


    /**
     * Извлекает имена тегов из вызовов функций качества.
     * Пример: #quality('Tank1_Level') -> ["Tank1_Level"]
     */
    private List<String> extractFunctionTagRefs(String expression) {
        if (expression == null) return List.of();
        List<String> refs = new ArrayList<>();
        Matcher m = QUALITY_FUNC_CALL.matcher(expression);
        while (m.find()) {
            String tagName = m.group(1);
            if (tagName != null && !tagName.isBlank()) {
                refs.add(tagName);
            }
        }
        return refs.stream().distinct().toList();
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
}