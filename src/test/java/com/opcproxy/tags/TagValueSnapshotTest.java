package com.opcproxy.tags;

import com.opcproxy.core.Variant;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class TagValueSnapshotTest {

    @Test
    void initial_isNullBad() {
        TagValueSnapshot s = TagValueSnapshot.initial("Tank1");
        assertEquals("Tank1", s.name());
        assertTrue(s.value().isNull());
        assertEquals("Bad", s.quality());
        assertNotNull(s.timestamp());
    }

    @Test
    void with_returnsNewInstance() {
        TagValueSnapshot a = TagValueSnapshot.initial("T1");
        Instant later = Instant.now().plusSeconds(10);
        TagValueSnapshot b = a.with(Variant.valueOf(42), "Good", later);

        assertNotSame(a, b);
        assertTrue(a.value().isNull());
        assertEquals(Variant.valueOf(42), b.value());
        assertEquals("Good", b.quality());
        assertEquals(later, b.timestamp());
        assertEquals("T1", a.name());
        assertEquals("T1", b.name());
    }

    @Test
    void null_fields_rejected() {
        Instant now = Instant.now();
        assertThrows(NullPointerException.class,
                () -> new TagValueSnapshot(null, Variant.NULL, "Good", now));
        assertThrows(NullPointerException.class,
                () -> new TagValueSnapshot("T", null, "Good", now));
        assertThrows(NullPointerException.class,
                () -> new TagValueSnapshot("T", Variant.NULL, null, now));
        assertThrows(NullPointerException.class,
                () -> new TagValueSnapshot("T", Variant.NULL, "Good", null));
    }

    @Test
    void quality_helpers() {
        Instant now = Instant.now();
        assertTrue(new TagValueSnapshot("T", Variant.NULL, "Good", now).isGood());
        assertTrue(new TagValueSnapshot("T", Variant.NULL, "Good_LocalOverride", now).isGood());
        assertTrue(new TagValueSnapshot("T", Variant.NULL, "Bad_NotConnected", now).isBad());
        assertTrue(new TagValueSnapshot("T", Variant.NULL, "Uncertain_Substituted", now).isUncertain());
        assertFalse(new TagValueSnapshot("T", Variant.NULL, "Bad", now).isGood());
    }
    // Добавить тесты к существующему файлу:
    @Test
    void initial_is_not_registered() {
        TagValueSnapshot s = TagValueSnapshot.initial("T1");
        assertEquals(com.opcproxy.core.SubscriptionState.NOT_REGISTERED, s.subscriptionState());
    }

    @Test
    void with_auto_computes_sub_from_quality() {
        TagValueSnapshot a = TagValueSnapshot.initial("T1");
        TagValueSnapshot b = a.with(com.opcproxy.core.Variant.valueOf(42), "Good", java.time.Instant.now());
        assertEquals(com.opcproxy.core.SubscriptionState.CONNECTED, b.subscriptionState());
    }

    @Test
    void with_explicit_sub_overrides_auto() {
        TagValueSnapshot a = TagValueSnapshot.initial("T1");
        TagValueSnapshot b = a.with(com.opcproxy.core.Variant.valueOf(42), "Bad_NotConnected",
                java.time.Instant.now(), com.opcproxy.core.SubscriptionState.ERROR);
        assertEquals(com.opcproxy.core.SubscriptionState.ERROR, b.subscriptionState());
    }

    @Test
    void has_usable_value_helpers() {
        java.time.Instant now = java.time.Instant.now();

        // Good + CONNECTED — usable
        assertTrue(new TagValueSnapshot("T", com.opcproxy.core.Variant.valueOf(1),
                "Good", now, com.opcproxy.core.SubscriptionState.CONNECTED)
                .hasUsableValue());

        // Bad_NotConnected + DISCONNECTED — не usable (нет данных)
        assertFalse(new TagValueSnapshot("T", com.opcproxy.core.Variant.NULL,
                "Bad_NotConnected", now, com.opcproxy.core.SubscriptionState.DISCONNECTED)
                .hasUsableValue());

        // Bad_Disabled + CONNECTED — не usable (тег выключен; показывать нечего)
        assertFalse(new TagValueSnapshot("T", com.opcproxy.core.Variant.NULL,
                "Bad_Disabled", now, com.opcproxy.core.SubscriptionState.CONNECTED)
                .hasUsableValue());
    }
}