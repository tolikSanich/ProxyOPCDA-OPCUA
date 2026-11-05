// src/main/java/com/opcproxy/tags/TagRegistry.java
package com.opcproxy.tags;

import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.enums.DataType;
import com.opcproxy.persistence.enums.SourceType;
import com.opcproxy.persistence.repository.TagRepository;
import lombok.Data;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class TagRegistry {
    private static final Logger log = LoggerFactory.getLogger(TagRegistry.class);
    /** Суффикс для виртуальных _status тегов. */
    public static final String STATUS_SUFFIX = "_status";

    private final ApplicationEventPublisher eventPublisher;
    private final TagRepository tagRepository;

    private final Map<Long, TagValue> tagValues = new ConcurrentHashMap<>();
    /** Имя -> значение; включает виртуальные _status теги. */
    private final Map<String, TagValue> tagValuesByName = new ConcurrentHashMap<>();

    // Кэш конфигурации тегов (инвалидируется при TagConfigChangedEvent)
    private final Map<Long, Tag> tagConfigCache = new ConcurrentHashMap<>();

    public TagRegistry(ApplicationEventPublisher eventPublisher, TagRepository tagRepository) {
        this.eventPublisher = eventPublisher;
        this.tagRepository = tagRepository;
    }

    private volatile boolean initialized = false;

    @EventListener(ApplicationReadyEvent.class)
    public void init() {
        if (initialized) return;
        initialized = true;
        log.info("Initializing Tag Registry");
        tagRepository.findAllEnabled().forEach(this::registerTag);
        log.info("Tag Registry initialized with {} tags (+ {} _status virtual)",
                tagValues.size(), tagValues.size());
    }

    // ====================================================================
    // Обновление значения тега (реального + виртуального _status)
    // ====================================================================
// TagRegistry.java — updateTagValue()
    public void updateTagValue(Long tagId, Object value, String quality, Instant timestamp) {
        TagValue tagValue = tagValues.get(tagId);
        if (tagValue == null) return;

        Object effectiveValue = value;
        String effectiveQuality = quality;

        if (isBadOrUncertain(quality)) {
            Tag tagConfig = tagConfigCache.get(tagId);
            if (tagConfig == null) {
                tagConfig = tagRepository.findById(tagId).orElse(null);
                if (tagConfig != null) tagConfigCache.put(tagId, tagConfig);
            }
            if (tagConfig != null
                    && tagConfig.getSourceType() == SourceType.DA          // ← DA-only
                    && Boolean.TRUE.equals(tagConfig.getUseDefaultValue())) {
                effectiveValue = parseDefaultValue(tagConfig.getDefaultValue(), tagConfig.getDataType());
                effectiveQuality = applyQualityMode(tagConfig.getDefaultQualityMode(), quality);
                log.debug("Tag '{}': applied default value {} (quality {} -> {})",
                        tagConfig.getName(), effectiveValue, quality, effectiveQuality);
            }
        }

        // === ИСПРАВЛЕНО: используем effective* ===
        boolean changed = !Objects.equals(tagValue.getValue(), effectiveValue)
                || !Objects.equals(tagValue.getQuality(), effectiveQuality);

        tagValue.setValue(effectiveValue);
        tagValue.setQuality(effectiveQuality);
        tagValue.setTimestamp(timestamp);

        if (changed) {
            // Публикуем событие с ФАКТИЧЕСКИМИ значениями (после подмены)
            eventPublisher.publishEvent(new TagValueUpdatedEvent(
                    this, tagId, effectiveValue, effectiveQuality, timestamp));
            updateStatusTag(tagId, tagValue, timestamp);
        }
    }

    private boolean isBadOrUncertain(String quality) {
        return quality != null && (quality.startsWith("Bad") || quality.startsWith("Uncertain"));
    }

    private String applyQualityMode(com.opcproxy.persistence.enums.DefaultQualityMode mode, String original) {
        return switch (mode) {
            case FORCE_GOOD -> "Good";
            case UNCERTAIN_SUBSTITUTED -> "Uncertain_Substituted";
            case KEEP_ORIGINAL -> original;
        };
    }

    private Object parseDefaultValue(String raw, DataType type) {

        if (raw == null || raw.isBlank()) return null;
        try {
            return switch (type) {
                case BOOLEAN -> Boolean.parseBoolean(raw);
                case INT16, UINT16, INT32, UINT32 -> Integer.parseInt(raw);
                case FLOAT -> Float.parseFloat(raw);
                case DOUBLE -> Double.parseDouble(raw);
                case STRING -> raw;
                default -> raw;
            };
        } catch (Exception e) {
            log.warn("Failed to parse default value '{}' for type {}: {}", raw, type, e.getMessage());
            return null;
        }
    }



    @TransactionalEventListener(
            phase = TransactionPhase.AFTER_COMMIT,
            fallbackExecution = true)
    public void onTagConfigChanged(com.opcproxy.opcda.async.TagConfigChangedEvent e) {
        if (e.tagId() != null) tagConfigCache.remove(e.tagId());
        else tagConfigCache.clear();
    }
    /**
     * Обновление виртуального _status тега.
     * Значение = boolean (true если Good, false иначе).
     * Качество всегда Good (сам _status всегда доступен).
     */
    private void updateStatusTag(Long parentId, TagValue parent, Instant timestamp) {
        String statusName = parent.getName() + STATUS_SUFFIX;
        TagValue statusValue = tagValuesByName.get(statusName);
        if (statusValue == null) return;

        boolean isGood = parent.getQuality() != null
                && parent.getQuality().startsWith("Good");
        boolean changed = !Objects.equals(statusValue.getValue(), isGood);
        statusValue.setValue(isGood);
        statusValue.setQuality("Good");
        statusValue.setTimestamp(timestamp);

        if (changed) {
            eventPublisher.publishEvent(new TagValueUpdatedEvent(
                    this, parentId, isGood, "Good", timestamp, statusName));
        }
    }

    // ====================================================================
    // Регистрация тега (реальный + виртуальный _status)
    // ====================================================================
    public void registerTag(Tag tag) {
        TagValue old = tagValues.get(tag.getId());

        TagValue fresh = new TagValue(tag.getName());
        TagValue oldStatus = null;
        if (old != null) {
            fresh.setValue(old.getValue());
            fresh.setQuality(old.getQuality());
            fresh.setTimestamp(old.getTimestamp());
            tagValuesByName.remove(old.getName(), old);
            oldStatus = tagValuesByName.remove(old.getName() + STATUS_SUFFIX);
        }
        tagValues.put(tag.getId(), fresh);
        tagValuesByName.put(fresh.getName(), fresh);

        String statusName = fresh.getName() + STATUS_SUFFIX;
        TagValue statusValue = new TagValue(statusName);
        if (oldStatus != null) {
            statusValue.setValue(oldStatus.getValue());
            statusValue.setQuality(oldStatus.getQuality());
            statusValue.setTimestamp(oldStatus.getTimestamp());
        } else {
            statusValue.setValue(false);
            statusValue.setQuality("Good");
            statusValue.setTimestamp(Instant.now());
        }
        tagValuesByName.put(statusName, statusValue);
    }

    public void unregisterTag(Long tagId) {
        TagValue removed = tagValues.remove(tagId);
        if (removed != null) {
            tagValuesByName.remove(removed.getName(), removed);
            // === НОВОЕ: удаляем виртуальный _status ===
            tagValuesByName.remove(removed.getName() + STATUS_SUFFIX);
            log.debug("Unregistered tag: {} (+ {})", tagId, removed.getName() + STATUS_SUFFIX);
        }
    }

    // ====================================================================
    // Геттеры
    // ====================================================================
    public Optional<TagValue> getTagValue(Long tagId) {
        return Optional.ofNullable(tagValues.get(tagId));
    }

    /** Поиск по имени (включая виртуальные _status). */
    public Optional<TagValue> getTagValueByName(String tagName) {
        return Optional.ofNullable(tagValuesByName.get(tagName));
    }

    public Map<Long, TagValue> getAllTagValues() {
        return Map.copyOf(tagValues);
    }

    /** Все имена (реальные + виртуальные _status) — для AddressSpaceBuilder. */
    public java.util.Set<String> getAllTagNames() {
        return java.util.Set.copyOf(tagValuesByName.keySet());
    }

    /** Является ли имя виртуальным _status тегом. */
    public static boolean isStatusTag(String name) {
        return name != null && name.endsWith(STATUS_SUFFIX);
    }

    /** Имя родительского тега из имени _status. */
    public static String parentNameOf(String statusName) {
        if (!isStatusTag(statusName)) return statusName;
        return statusName.substring(0, statusName.length() - STATUS_SUFFIX.length());
    }

    @Data
    public static class TagValue {
        private final String name;
        private volatile Object value;
        private volatile String quality = "Bad";
        private volatile Instant timestamp = Instant.now();

        public TagValue(String name) { this.name = name; }
    }
}