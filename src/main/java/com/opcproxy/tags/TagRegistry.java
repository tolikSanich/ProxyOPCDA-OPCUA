package com.opcproxy.tags;

import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.repository.TagRepository;
import lombok.Data;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory реестр живых значений (ТЗ 5.0 §4, ТЗ 5.1 §3.2 «TagRegistry»).
 *
 * S-2: добавлен индекс по ИМЕНИ. Раньше getTagValueByName() делал линейный скан
 * по values() — CalcEngine звал его на КАЖДУЮ ссылку КАЖДОГО CALC-тега каждый
 * цикл: на 7000 тегах это миллионы сканов в секунду (НФТ-06 «снапшоты, кеши»).
 */
@Component
public class TagRegistry {

    private static final Logger log = LoggerFactory.getLogger(TagRegistry.class);

    private final ApplicationEventPublisher eventPublisher;
    private final TagRepository tagRepository;

    private final Map<Long, TagValue> tagValues = new ConcurrentHashMap<>();
    /** S-2: имя -> значение; синхронен с tagValues в register/unregister. */
    private final Map<String, TagValue> tagValuesByName = new ConcurrentHashMap<>();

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
        log.info("Tag Registry initialized with {} tags", tagValues.size());
    }

    public void updateTagValue(Long tagId, Object value, String quality, Instant timestamp) {
        TagValue tagValue = tagValues.get(tagId);
        if (tagValue != null) {
            boolean changed = !Objects.equals(tagValue.getValue(), value)
                    || !Objects.equals(tagValue.getQuality(), quality);
            tagValue.setValue(value);
            tagValue.setQuality(quality);
            tagValue.setTimestamp(timestamp);
            if (changed) {
                eventPublisher.publishEvent(new TagValueUpdatedEvent(
                        this, tagId, value, quality, timestamp));
            }
        }
    }

    public Optional<TagValue> getTagValue(Long tagId) {
        return Optional.ofNullable(tagValues.get(tagId));
    }

    /** S-2: O(1) вместо линейного скана. */
    public Optional<TagValue> getTagValueByName(String tagName) {
        return Optional.ofNullable(tagValuesByName.get(tagName));
    }

    public Map<Long, TagValue> getAllTagValues() {
        return Map.copyOf(tagValues);
    }

    public void registerTag(Tag tag) {
        TagValue fresh = new TagValue(tag.getName());
        TagValue old = tagValues.put(tag.getId(), fresh);
        if (old != null && !old.getName().equals(fresh.getName())) {
            tagValuesByName.remove(old.getName(), old);      // тег переименован
        }
        tagValuesByName.put(fresh.getName(), fresh);
        log.debug("Registered tag: {}", tag.getName());
    }

    public void unregisterTag(Long tagId) {
        TagValue removed = tagValues.remove(tagId);
        if (removed != null) tagValuesByName.remove(removed.getName(), removed);
        log.debug("Unregistered tag: {}", tagId);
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