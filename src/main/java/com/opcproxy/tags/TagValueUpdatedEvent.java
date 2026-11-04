// src/main/java/com/opcproxy/tags/TagValueUpdatedEvent.java
package com.opcproxy.tags;

import lombok.Getter;
import org.springframework.context.ApplicationEvent;
import java.time.Instant;

@Getter
public class TagValueUpdatedEvent extends ApplicationEvent {
    private final Long tagId;
    private final Object value;
    private final String quality;
    private final Instant sourceTimestamp;
    /** Имя тега (для виртуальных _status — заполнено, tagId = null). */
    private final String tagName;

    public TagValueUpdatedEvent(Object source, Long tagId, Object value,
                                String quality, Instant sourceTimestamp) {
        this(source, tagId, value, quality, sourceTimestamp, null);
    }

    public TagValueUpdatedEvent(Object source, Long tagId, Object value,
                                String quality, Instant sourceTimestamp,
                                String tagName) {
        super(source);
        this.tagId = tagId;
        this.value = value;
        this.quality = quality;
        this.sourceTimestamp = sourceTimestamp;
        this.tagName = tagName;
    }

    public Instant getEventTimestamp() {
        return sourceTimestamp;
    }
}