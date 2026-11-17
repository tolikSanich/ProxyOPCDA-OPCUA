package com.opcproxy.tags;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TagAttributesConfigTest {

    @Test
    void parse_null_or_blank_returns_empty() {
        assertTrue(TagAttributesConfig.parse(null).isEmpty());
        assertTrue(TagAttributesConfig.parse("").isEmpty());
        assertTrue(TagAttributesConfig.parse("   ").isEmpty());
    }

    @Test
    void parse_full_config() {
        var c = TagAttributesConfig.parse(
                "{\"highPreset\":100,\"highActive\":true,\"lowPreset\":0,\"lowActive\":true,\"scaleFactor\":2.5}");
        assertEquals(100.0, c.highPreset());
        assertEquals(Boolean.TRUE, c.highActive());
        assertEquals(0.0, c.lowPreset());
        assertEquals(Boolean.TRUE, c.lowActive());
        assertEquals(2.5, c.scaleFactor());
        assertTrue(c.hasLevelAlarm());
        assertTrue(c.hasScale());
    }

    @Test
    void parse_broken_json_returns_empty() {
        assertTrue(TagAttributesConfig.parse("{broken").isEmpty());
        assertTrue(TagAttributesConfig.parse("not-json").isEmpty());
    }

    @Test
    void to_json_roundtrip() {
        var orig = new TagAttributesConfig(100.0,
                true, 0.0, true,
                null, null,
                null, null,
                2.5, Boolean.FALSE);
        String json = orig.toJson();
        var parsed = TagAttributesConfig.parse(json);
        assertEquals(orig.highPreset(), parsed.highPreset());
        assertEquals(orig.highActive(), parsed.highActive());
        assertEquals(orig.scaleFactor(), parsed.scaleFactor());
    }

    @Test
    void empty_to_json_is_null() {
        assertNull(TagAttributesConfig.EMPTY.toJson());
    }
    @Test
    void alarm_on_scaled_value_roundtrip() {
        var c = new TagAttributesConfig(
                100.0, true, 0.0, true, null, null, null, null, 2.5, Boolean.FALSE);
        var parsed = TagAttributesConfig.parse(c.toJson());
        assertEquals(Boolean.FALSE, parsed.alarmOnScaledValue());
        assertFalse(parsed.effectiveAlarmOnScaledValue());

        // Дефолт (null) → true
        var dflt = TagAttributesConfig.parse("{\"highPreset\":100,\"scaleFactor\":2.5}");
        assertNull(dflt.alarmOnScaledValue());
        assertTrue(dflt.effectiveAlarmOnScaledValue());
    }
}