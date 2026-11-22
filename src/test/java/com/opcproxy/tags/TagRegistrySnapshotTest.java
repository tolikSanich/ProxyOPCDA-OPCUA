package com.opcproxy.tags;

import com.opcproxy.core.Variant;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.enums.DataType;
import com.opcproxy.persistence.enums.DefaultQualityMode;
import com.opcproxy.persistence.enums.SourceType;
import com.opcproxy.persistence.repository.TagRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * P-A: проверка TagValueSnapshot-семантики в TagRegistry.
 * Mockito — без Spring-контекста.
 *
 * <p>Контракт Q1/T-38: default-подмена применяется при сенсорных Bad/Uncertain,
 * но НЕ применяется при обрыве сервера (Bad_NotConnected / Bad_DisconnectedByUser)
 * и при Bad_Disabled — FORCE_GOOD не должен маскировать недоступность источника.
 */
class TagRegistrySnapshotTest {

    private TagRepository repo;
    private ApplicationEventPublisher publisher;
    private TagRegistry registry;

    @BeforeEach
    void setUp() {
        repo = mock(TagRepository.class);
        publisher = mock(ApplicationEventPublisher.class);
        registry = new TagRegistry(publisher, repo);
        // @Value вручную не инжектится — ставим дефолт true (совместимо с прежним).
        setField(registry, "ignoreTimestampOnlyChange", true);
    }

    private static void setField(Object target, String name, Object value) {
        try {
            var f = target.getClass().getDeclaredField(name);
            f.setAccessible(true);
            f.set(target, value);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private Tag daTag(long id, String name) {
        Tag t = new Tag();
        t.setId(id);
        t.setName(name);
        t.setSourceType(SourceType.DA);
        t.setDataType(DataType.DOUBLE);
        t.setUseDefaultValue(false);
        t.setSimulated(false);
        return t;
    }

    @Test
    void getters_are_consistent_after_update() {
        registry.registerTag(daTag(1L, "T1"));
        Instant ts = Instant.parse("2024-01-01T00:00:00Z");
        registry.updateTagValue(1L, 42.5, "Good", ts);

        var tv = registry.getTagValue(1L).orElseThrow();
        assertEquals(42.5, tv.getValue());
        assertEquals("Good", tv.getQuality());
        assertEquals(ts, tv.getTimestamp());
        assertEquals(Variant.valueOf(42.5), tv.snapshot().value());
    }

    @Test
    void same_value_no_event_when_ignore_true() {
        registry.registerTag(daTag(1L, "T1"));
        Instant t0 = Instant.parse("2024-01-01T00:00:00Z");
        registry.updateTagValue(1L, 42.0, "Good", t0);
        clearInvocations(publisher);

        registry.updateTagValue(1L, 42.0, "Good", t0.plusSeconds(1));
        verify(publisher, never()).publishEvent(any());
    }

    @Test
    void timestamp_only_event_when_ignore_false() {
        setField(registry, "ignoreTimestampOnlyChange", false);
        registry.registerTag(daTag(1L, "T1"));
        Instant t0 = Instant.parse("2024-01-01T00:00:00Z");
        registry.updateTagValue(1L, 42.0, "Good", t0);
        clearInvocations(publisher);

        registry.updateTagValue(1L, 42.0, "Good", t0.plusSeconds(1));
        verify(publisher, atLeastOnce()).publishEvent(any());
    }

    @Test
    void cross_type_variant_equality_suppresses_event() {
        registry.registerTag(daTag(1L, "T1"));
        Instant t0 = Instant.parse("2024-01-01T00:00:00Z");
        registry.updateTagValue(1L, 1, "Good", t0);          // Integer 1
        clearInvocations(publisher);

        // 1.0 и "1" — Variant.equals считает равными 1
        registry.updateTagValue(1L, 1.0, "Good", t0.plusSeconds(1));
        registry.updateTagValue(1L, "1", "Good", t0.plusSeconds(2));
        verify(publisher, never()).publishEvent(any());
    }

    @Test
    void quality_change_publishes_event() {
        registry.registerTag(daTag(1L, "T1"));
        Instant t0 = Instant.parse("2024-01-01T00:00:00Z");
        registry.updateTagValue(1L, 42.0, "Good", t0);
        clearInvocations(publisher);

        registry.updateTagValue(1L, 42.0, "Bad_NotConnected", t0.plusSeconds(1));
        verify(publisher, atLeastOnce()).publishEvent(any());
        assertEquals("Bad_NotConnected", registry.getTagValue(1L).orElseThrow().getQuality());
    }

    @Test
    void null_value_transitions() {
        registry.registerTag(daTag(1L, "T1"));
        Instant t0 = Instant.parse("2024-01-01T00:00:00Z");
        registry.updateTagValue(1L, null, "Good", t0);
        assertNull(registry.getTagValue(1L).orElseThrow().getValue());

        clearInvocations(publisher);
        registry.updateTagValue(1L, null, "Good", t0.plusSeconds(1));
        verify(publisher, never()).publishEvent(any());      // NULL == NULL
    }

    @Test
    void status_tag_only_for_use_default_value() {
        Tag t = daTag(1L, "T1");
        registry.registerTag(t);
        assertTrue(registry.getTagValueByName("T1_status").isEmpty());

        t.setUseDefaultValue(true);
        registry.registerTag(t);
        assertTrue(registry.getTagValueByName("T1_status").isPresent());
    }

    @Test
    void status_tag_reflects_quality() {
        Tag t = daTag(1L, "T1");
        t.setUseDefaultValue(true);
        registry.registerTag(t);
        when(repo.findById(1L)).thenReturn(Optional.of(t));

        Instant t0 = Instant.parse("2024-01-01T00:00:00Z");
        registry.updateTagValue(1L, 42.0, "Good", t0);
        var status = registry.getTagValueByName("T1_status").orElseThrow();
        assertEquals(Boolean.TRUE, status.getValue());
        assertEquals("Good", status.getQuality());

        clearInvocations(publisher);
        registry.updateTagValue(1L, null, "Bad_NotConnected", t0.plusSeconds(1));
        assertEquals(Boolean.FALSE, status.getValue());
        assertEquals("Good", status.getQuality());
    }

    /**
     * T-38: подмена применяется при СЕНСОРНОМ Bad (не обрыв сервера).
     * Было: триггер Bad_NotConnected — после Q1 он намеренно исключён,
     * поэтому改用 Bad_SensorFailure (данные плохие, канал есть).
     */
    @Test
    void default_value_applied_for_da_tag() {
        Tag t = daTag(1L, "T1");
        t.setUseDefaultValue(true);
        t.setDefaultValue("0");
        t.setDefaultQualityMode(DefaultQualityMode.FORCE_GOOD);
        registry.registerTag(t);
        when(repo.findById(1L)).thenReturn(Optional.of(t));

        Instant t0 = Instant.parse("2024-01-01T00:00:00Z");
        registry.updateTagValue(1L, null, "Bad_SensorFailure", t0);

        var tv = registry.getTagValue(1L).orElseThrow();
        assertNotNull(tv.getValue(), "Default value must be substituted for sensor-level Bad");
        assertEquals(0.0, ((Number) tv.getValue()).doubleValue());
        assertEquals("Good", tv.getQuality());
    }

    /** Q1: обрыв сервера НЕ маскируется подменой — FORCE_GOOD не делает Good. */
    @Test
    void default_value_not_applied_when_server_down() {
        Tag t = daTag(1L, "T1");
        t.setUseDefaultValue(true);
        t.setDefaultValue("0");
        t.setDefaultQualityMode(DefaultQualityMode.FORCE_GOOD);
        registry.registerTag(t);
        when(repo.findById(1L)).thenReturn(Optional.of(t));

        Instant t0 = Instant.parse("2024-01-01T00:00:00Z");
        registry.updateTagValue(1L, null, "Bad_NotConnected", t0);

        var tv = registry.getTagValue(1L).orElseThrow();
        assertNull(tv.getValue(), "Server-down must NOT be masked by default value");
        assertEquals("Bad_NotConnected", tv.getQuality());
        // _status при этом = false (кружок в UI красный)
        assertEquals(Boolean.FALSE, registry.getTagValueByName("T1_status").orElseThrow().getValue());
    }

    /** Q1: принудительное отключение пользователем тоже не маскируется. */
    @Test
    void default_value_not_applied_when_disconnected_by_user() {
        Tag t = daTag(1L, "T1");
        t.setUseDefaultValue(true);
        t.setDefaultValue("0");
        t.setDefaultQualityMode(DefaultQualityMode.FORCE_GOOD);
        registry.registerTag(t);
        when(repo.findById(1L)).thenReturn(Optional.of(t));

        Instant t0 = Instant.parse("2024-01-01T00:00:00Z");
        registry.updateTagValue(1L, null, "Bad_DisconnectedByUser", t0);

        var tv = registry.getTagValue(1L).orElseThrow();
        assertNull(tv.getValue());
        assertEquals("Bad_DisconnectedByUser", tv.getQuality());
    }

    /** Bad_Disabled (тег выключен) — подмена не применяется. */
    @Test
    void default_value_not_applied_when_disabled() {
        Tag t = daTag(1L, "T1");
        t.setUseDefaultValue(true);
        t.setDefaultValue("0");
        t.setDefaultQualityMode(DefaultQualityMode.FORCE_GOOD);
        registry.registerTag(t);
        when(repo.findById(1L)).thenReturn(Optional.of(t));

        Instant t0 = Instant.parse("2024-01-01T00:00:00Z");
        registry.updateTagValue(1L, null, "Bad_Disabled", t0);

        var tv = registry.getTagValue(1L).orElseThrow();
        assertNull(tv.getValue());
        assertEquals("Bad_Disabled", tv.getQuality());
    }

    /** KEEP_ORIGINAL: значение подменено, качество остаётся исходным. */
    @Test
    void default_value_keep_original_mode() {
        Tag t = daTag(1L, "T1");
        t.setUseDefaultValue(true);
        t.setDefaultValue("7.5");
        t.setDefaultQualityMode(DefaultQualityMode.KEEP_ORIGINAL);
        registry.registerTag(t);
        when(repo.findById(1L)).thenReturn(Optional.of(t));

        Instant t0 = Instant.parse("2024-01-01T00:00:00Z");
        registry.updateTagValue(1L, null, "Uncertain_LastUsableValue", t0);

        var tv = registry.getTagValue(1L).orElseThrow();
        assertEquals(7.5, ((Number) tv.getValue()).doubleValue());
        assertEquals("Uncertain_LastUsableValue", tv.getQuality());
    }

    @Test
    void default_value_skipped_for_calc() {
        Tag t = daTag(1L, "T1");
        t.setSourceType(SourceType.CALC);
        t.setUseDefaultValue(true);
        t.setDefaultValue("0");
        t.setDefaultQualityMode(DefaultQualityMode.FORCE_GOOD);
        registry.registerTag(t);
        when(repo.findById(1L)).thenReturn(Optional.of(t));

        Instant t0 = Instant.parse("2024-01-01T00:00:00Z");
        registry.updateTagValue(1L, null, "Bad_NotConnected", t0);

        var tv = registry.getTagValue(1L).orElseThrow();
        assertNull(tv.getValue());
        assertEquals("Bad_NotConnected", tv.getQuality());
    }
}