package com.opcproxy.tags;

import com.opcproxy.core.SubscriptionState;
import com.opcproxy.core.Variant;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.enums.DataType;
import com.opcproxy.persistence.enums.SourceType;
import com.opcproxy.persistence.repository.TagRepository;
import com.opcproxy.tags.chain.item.LevelAlarmChainItem;
import com.opcproxy.tags.chain.item.ScaleInputItem;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TagChainPipelineTest {

    private TagRepository repo;
    private ApplicationEventPublisher publisher;
    private TagRegistry registry;

    @BeforeEach
    void setUp() {
        repo = mock(TagRepository.class);
        publisher = mock(ApplicationEventPublisher.class);
        registry = new TagRegistry(publisher, repo);
        setField(registry, "ignoreTimestampOnlyChange", true);
    }

    private static void setField(Object target, String name, Object value) {
        try {
            var f = target.getClass().getDeclaredField(name);
            f.setAccessible(true);
            f.set(target, value);
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    private Tag daTag(long id, String name, String attributesJson) {
        Tag t = new Tag();
        t.setId(id);
        t.setName(name);
        t.setSourceType(SourceType.DA);
        t.setDataType(DataType.DOUBLE);
        t.setAttributes(attributesJson);
        return t;
    }

    @Test
    void no_attributes_no_chain() {
        registry.registerTag(daTag(1L, "T1", null));
        registry.updateTagValue(1L, 150.0, "Good", Instant.now());

        var snap = registry.getTagValue(1L).orElseThrow().snapshot();
        assertTrue(snap.attributes().isEmpty());
        assertEquals(150.0, ((Number) snap.value().getValue()).doubleValue());
    }

    @Test
    void level_alarm_high_fires() {
        registry.registerTag(daTag(1L, "T1",
                "{\"highPreset\":100,\"highActive\":true}"));
        registry.updateTagValue(1L, 150.0, "Good", Instant.now());

        var snap = registry.getTagValue(1L).orElseThrow().snapshot();
        assertEquals(Variant.TRUE, snap.attributes().get(LevelAlarmChainItem.HIGH_ALARM));
        // значение не меняется — 150
        assertEquals(150.0, ((Number) snap.value().getValue()).doubleValue());
    }

    @Test
    void level_alarm_high_no_alarm_below_preset() {
        registry.registerTag(daTag(1L, "T1",
                "{\"highPreset\":100,\"highActive\":true}"));
        registry.updateTagValue(1L, 50.0, "Good", Instant.now());

        var snap = registry.getTagValue(1L).orElseThrow().snapshot();
        assertEquals(Variant.FALSE, snap.attributes().get(LevelAlarmChainItem.HIGH_ALARM));
    }

    @Test
    void level_alarm_high_inactive() {
        registry.registerTag(daTag(1L, "T1",
                "{\"highPreset\":100,\"highActive\":false}"));
        registry.updateTagValue(1L, 150.0, "Good", Instant.now());

        var snap = registry.getTagValue(1L).orElseThrow().snapshot();
        assertNull(snap.attributes().get(LevelAlarmChainItem.HIGH_ALARM));
    }

    @Test
    void scale_multiplies_value() {
        registry.registerTag(daTag(1L, "T1", "{\"scaleFactor\":2.5}"));
        registry.updateTagValue(1L, 10.0, "Good", Instant.now());

        var snap = registry.getTagValue(1L).orElseThrow().snapshot();
        assertEquals(25.0, ((Number) snap.value().getValue()).doubleValue(), 1e-9);
        // raw — исходное значение
        assertEquals(Variant.valueOf(10.0),
                snap.attributes().get("org.openscada.da.scale.input.raw"));
    }

    @Test
    void level_alarm_and_scale_combined() {
        registry.registerTag(daTag(1L, "T1",
                "{\"highPreset\":30,\"highActive\":true,\"scaleFactor\":2.5}"));
        registry.updateTagValue(1L, 20.0, "Good", Instant.now());

        // 20 * 2.5 = 50 — попадает в alarm (>= 30)
        var snap = registry.getTagValue(1L).orElseThrow().snapshot();
        assertEquals(50.0, ((Number) snap.value().getValue()).doubleValue(), 1e-9);
        assertEquals(Variant.TRUE, snap.attributes().get(LevelAlarmChainItem.HIGH_ALARM));
    }

    @Test
    void event_carries_attributes_and_effective_value() {
        registry.registerTag(daTag(1L, "T1", "{\"scaleFactor\":2.0}"));
        registry.updateTagValue(1L, 10.0, "Good", Instant.now());

        verify(publisher).publishEvent(argThat(ev ->
                ev instanceof TagValueUpdatedEvent e
                        && ((Number) e.getValue()).doubleValue() == 20.0
                        && e.getAttributes().containsKey("org.openscada.da.scale.input.raw")));
    }
    // ==================== Порядок chain ====================

    @Test
    void chain_order_default_is_scale_first() {
        // Без alarmOnScaledValue — дефолт: Scale → LevelAlarm.
        // value=20, scale=2.5 → 50; preset=30 → HIGH_ALARM = (50 >= 30) = TRUE
        registry.registerTag(daTag(1L, "T1",
                "{\"highPreset\":30,\"highActive\":true,\"scaleFactor\":2.5}"));
        registry.updateTagValue(1L, 20.0, "Good", Instant.now());

        var snap = registry.getTagValue(1L).orElseThrow().snapshot();
        assertEquals(50.0, ((Number) snap.value().getValue()).doubleValue(), 1e-9);
        assertEquals(Variant.TRUE, snap.attributes().get(LevelAlarmChainItem.HIGH_ALARM));
    }

    @Test
    void chain_order_alarm_on_raw_value() {
        // alarmOnScaledValue=false → LevelAlarm → Scale.
        // Аларм на «сыром»: (20 >= 30) = FALSE; затем scale: value=50.
        registry.registerTag(daTag(1L, "T1",
                "{\"highPreset\":30,\"highActive\":true,\"scaleFactor\":2.5,"
                        + "\"alarmOnScaledValue\":false}"));
        registry.updateTagValue(1L, 20.0, "Good", Instant.now());

        var snap = registry.getTagValue(1L).orElseThrow().snapshot();
        assertEquals(50.0, ((Number) snap.value().getValue()).doubleValue(), 1e-9);
        assertEquals(Variant.FALSE, snap.attributes().get(LevelAlarmChainItem.HIGH_ALARM));
    }
}