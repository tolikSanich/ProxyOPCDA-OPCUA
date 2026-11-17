package com.opcproxy.tags;

import com.opcproxy.core.SubscriptionState;
import com.opcproxy.core.Variant;
import lombok.Getter;
import org.springframework.context.ApplicationEvent;

import java.time.Instant;
import java.util.Map;

/**
 * Событие обновления значения тега.
 *
 * <p>Поля {@code subscriptionState} (P-C) и {@code attributes} (P-E) — nullable.
 * Старые конструкторы делегируют с {@code null} — обратная совместимость
 * для {@code AddressSpaceBuilder}, {@code MqttPublisherService},
 * {@code MasterDetailView}, {@code CalcView}, {@code TagsView}.
 */
@Getter
public class TagValueUpdatedEvent extends ApplicationEvent {

    private final Long tagId;
    private final Object value;
    private final String quality;
    private final Instant sourceTimestamp;
    private final String tagName;
    private final SubscriptionState subscriptionState;
    /** P-E: вторичные атрибуты после chain; пустая карта если нет. */
    private final Map<String, Variant> attributes;

    public TagValueUpdatedEvent(Object source, Long tagId, Object value,
                                String quality, Instant sourceTimestamp) {
        this(source, tagId, value, quality, sourceTimestamp, null, null, null);
    }

    public TagValueUpdatedEvent(Object source, Long tagId, Object value,
                                String quality, Instant sourceTimestamp, String tagName) {
        this(source, tagId, value, quality, sourceTimestamp, tagName, null, null);
    }

    public TagValueUpdatedEvent(Object source, Long tagId, Object value,
                                String quality, Instant sourceTimestamp,
                                String tagName, SubscriptionState subscriptionState) {
        this(source, tagId, value, quality, sourceTimestamp, tagName, subscriptionState, null);
    }

    /** P-E: полный конструктор. */
    public TagValueUpdatedEvent(Object source, Long tagId, Object value,
                                String quality, Instant sourceTimestamp,
                                String tagName, SubscriptionState subscriptionState,
                                Map<String, Variant> attributes) {
        super(source);
        this.tagId = tagId;
        this.value = value;
        this.quality = quality;
        this.sourceTimestamp = sourceTimestamp;
        this.tagName = tagName;
        this.subscriptionState = subscriptionState;
        this.attributes = sanitizeAttributes(attributes);
    }
    private static Map<String, Variant> sanitizeAttributes(Map<String, Variant> attrs) {
        if (attrs == null || attrs.isEmpty()) return Map.of();
        Map<String, Variant> clean = new java.util.LinkedHashMap<>();
        for (Map.Entry<String, Variant> e : attrs.entrySet()) {
            if (e.getKey() != null && e.getValue() != null) {
                clean.put(e.getKey(), e.getValue());
            }
        }
        return clean.isEmpty() ? Map.of() : Map.copyOf(clean);
    }
    public Instant getEventTimestamp() {
        return sourceTimestamp;
    }
}