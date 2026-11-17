package com.opcproxy.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class QualityTest {

    @Test
    void of_null_is_unknown() {
        assertEquals(Quality.UNKNOWN, Quality.of(null));
    }

    @Test
    void of_blank_is_unknown() {
        assertEquals(Quality.UNKNOWN, Quality.of(""));
        assertEquals(Quality.UNKNOWN, Quality.of("   "));
    }

    @Test
    void of_exact_codes() {
        assertEquals(Quality.GOOD, Quality.of("Good"));
        assertEquals(Quality.GOOD_LOCAL_OVERRIDE, Quality.of("Good_LocalOverride"));
        assertEquals(Quality.BAD_NOT_CONNECTED, Quality.of("Bad_NotConnected"));
        assertEquals(Quality.BAD_DISABLED, Quality.of("Bad_Disabled"));
        assertEquals(Quality.BAD_DEPENDENCY_UNAVAILABLE, Quality.of("Bad_DependencyUnavailable"));
        assertEquals(Quality.UNCERTAIN_SUBSTITUTED, Quality.of("Uncertain_Substituted"));
        assertEquals(Quality.UNCERTAIN_DEPENDENCY_UNCERTAIN, Quality.of("Uncertain_DependencyUncertain"));
    }

    @Test
    void of_fallback_by_prefix() {
        // Неизвестный подкод с известным префиксом — level по префиксу.
        assertEquals(Quality.BAD, Quality.of("Bad_SomeNewSubcode"));
        assertEquals(Quality.GOOD, Quality.of("Good_SomeNewSubcode"));
        assertEquals(Quality.UNCERTAIN, Quality.of("Uncertain_SomeNewSubcode"));
    }

    @Test
    void of_unknown_subcode_is_unknown() {
        assertEquals(Quality.UNKNOWN, Quality.of("Foo_Bar"));
        assertEquals(Quality.UNKNOWN, Quality.of("Blah"));
    }

    @Test
    void levels_match_old_startsWith() {
        // GOOD family
        assertTrue(Quality.GOOD.isGood());
        assertTrue(Quality.GOOD_LOCAL_OVERRIDE.isGood());
        // UNCERTAIN family
        assertTrue(Quality.UNCERTAIN.isUncertain());
        assertTrue(Quality.UNCERTAIN_SUBSTITUTED.isUncertain());
        // BAD family (включая Unknown)
        assertTrue(Quality.BAD.isBad());
        assertTrue(Quality.BAD_NOT_CONNECTED.isBad());
        assertTrue(Quality.BAD_DISABLED.isBad());
        assertTrue(Quality.UNKNOWN.isBad());           // safe default
    }

    @Test
    void specific_helpers() {
        assertTrue(Quality.BAD_DISABLED.isDisabled());
        assertFalse(Quality.BAD.isDisabled());
        assertTrue(Quality.BAD_NOT_FOUND.isNotFound());
        assertTrue(Quality.BAD_NOT_CONNECTED.isNotConnected());
    }

    @Test
    void base_label_compatible_with_opcda_values() {
        // Идентично OpcDaValues.baseQuality (ТЗ: MQTT-контракт не меняется)
        assertEquals("Good", Quality.of("Good").baseLabel());
        assertEquals("Good", Quality.of("Good_LocalOverride").baseLabel());
        assertEquals("Uncertain", Quality.of("Uncertain_Substituted").baseLabel());
        assertEquals("Bad", Quality.of("Bad_NotConnected").baseLabel());
        assertEquals("Bad", Quality.of("Bad_Disabled").baseLabel());
        assertEquals("Bad", Quality.of("Unknown").baseLabel());
        assertEquals("Bad", Quality.of(null).baseLabel());
    }

    @Test
    void codes_roundtrip() {
        for (Quality q : Quality.values()) {
            assertEquals(q, Quality.of(q.code()), "roundtrip for " + q);
        }
    }
}