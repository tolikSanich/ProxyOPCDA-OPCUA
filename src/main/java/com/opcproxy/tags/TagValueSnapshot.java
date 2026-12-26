package com.opcproxy.tags;

import com.opcproxy.core.Quality;
import com.opcproxy.core.SubscriptionState;
import com.opcproxy.core.Variant;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable snapshot (P-A + P-C + P-D + P-E + P0-22).
 * <p>P0-22: {@code simulated=true} → {@code value/quality} — из симулятора;
 * {@code underlyingValue/underlyingQuality} — реальные с DA-сервера.
 */
public record TagValueSnapshot(
        String name,
        Variant value,
        String quality,
        Instant timestamp,
        SubscriptionState subscriptionState,
        Map<String, Variant> attributes,
        boolean simulated,
        Variant underlyingValue,
        String underlyingQuality
) {
    public TagValueSnapshot {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(value, "value");
        Objects.requireNonNull(quality, "quality");
        Objects.requireNonNull(timestamp, "timestamp");
        Objects.requireNonNull(subscriptionState, "subscriptionState");
        attributes = sanitizeAttributes(attributes);
        if (underlyingValue == null) underlyingValue = Variant.NULL;
        if (underlyingQuality == null) underlyingQuality = "Bad";
    }

    private static Map<String, Variant> sanitizeAttributes(Map<String, Variant> attrs) {
        if (attrs == null || attrs.isEmpty()) return Map.of();
        Map<String, Variant> clean = new LinkedHashMap<>();
        for (Map.Entry<String, Variant> e : attrs.entrySet()) {
            if (e.getKey() != null && e.getValue() != null) clean.put(e.getKey(), e.getValue());
        }
        return clean.isEmpty() ? Map.of() : Map.copyOf(clean);
    }

    // -------- Совместимость --------

    public TagValueSnapshot(String name, Variant value, String quality, Instant timestamp) {
        this(name, value, quality, timestamp, SubscriptionState.NOT_REGISTERED, Map.of(),
                false, Variant.NULL, "Bad");
    }

    public TagValueSnapshot(String name, Variant value, String quality, Instant timestamp,
                            SubscriptionState sub) {
        this(name, value, quality, timestamp, sub, Map.of(), false, Variant.NULL, "Bad");
    }

    public TagValueSnapshot(String name, Variant value, String quality, Instant timestamp,
                            SubscriptionState sub, Map<String, Variant> attributes) {
        this(name, value, quality, timestamp, sub, attributes, false, Variant.NULL, "Bad");
    }

    public static TagValueSnapshot initial(String name) {
        return new TagValueSnapshot(name, Variant.NULL, "Bad", Instant.now(),
                SubscriptionState.NOT_REGISTERED, Map.of(), false, Variant.NULL, "Bad");
    }

    // -------- with* --------

    public TagValueSnapshot with(Variant newValue, String newQuality, Instant newTs) {
        return new TagValueSnapshot(name, newValue, newQuality, newTs,
                SubscriptionState.fromQuality(newQuality), attributes,
                simulated, underlyingValue, underlyingQuality);
    }

    public TagValueSnapshot with(Variant newValue, String newQuality, Instant newTs,
                                 SubscriptionState newSub) {
        return new TagValueSnapshot(name, newValue, newQuality, newTs, newSub, attributes,
                simulated, underlyingValue, underlyingQuality);
    }

    public TagValueSnapshot with(Variant newValue, String newQuality, Instant newTs,
                                 SubscriptionState newSub, Map<String, Variant> newAttrs) {
        return new TagValueSnapshot(name, newValue, newQuality, newTs, newSub, newAttrs,
                simulated, underlyingValue, underlyingQuality);
    }

    /** P0-22: снапшот с новой underlying-частью. */
    public TagValueSnapshot withUnderlying(Variant newUnderlying, String newUnderlyingQuality) {
        return new TagValueSnapshot(name, value, quality, timestamp, subscriptionState, attributes,
                simulated, newUnderlying, newUnderlyingQuality);
    }

    /** P0-22: переключить флаг simulated. */
    public TagValueSnapshot withSimulated(boolean sim) {
        return new TagValueSnapshot(name, value, quality, timestamp, subscriptionState, attributes,
                sim, underlyingValue, underlyingQuality);
    }

    // -------- хелперы --------

    public Quality qualityLevel() { return Quality.of(quality); }
    /**
     * Единый предикат «тег считается Good в статистике узла».
     *
     * <p>Транспорт должен быть активен И качество Good. FORCE_GOOD маскирует
     * качество для UA/MQTT/UI, но не для статистики: Bad_DeviceFailure +
     * FORCE_GOOD → subscriptionState=ERROR → Bad (TG-02).
     *
     * <p>Единственная точка правды для AssetStatsService и HierarchyStatsVerifier:
     * расхождение правил делало лог-эталон непригодным для сверки.
     */
    public static boolean statsGood(SubscriptionState sub, String quality) {
        return sub == SubscriptionState.CONNECTED && Quality.of(quality).isGood();
    }

    /** То же для снимка. */
    public boolean statsGood() {
        return statsGood(subscriptionState, quality);
    }

    public boolean isGood()      { return qualityLevel().isGood(); }
    public boolean isBad()       { return qualityLevel().isBad(); }
    public boolean isUncertain() { return qualityLevel().isUncertain(); }

    public boolean hasUsableValue() {
        return subscriptionState != SubscriptionState.NOT_REGISTERED && !isBad();
    }
}