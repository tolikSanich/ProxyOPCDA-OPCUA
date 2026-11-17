package com.opcproxy.core;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class VariantSmokeTest {

    @Test
    void null_handling() throws Exception {
        assertTrue(Variant.NULL.isNull());
        assertFalse(Variant.valueOf(0).isNull());
        assertThrows(NullValueException.class, () -> Variant.NULL.asDouble());
        assertNull(Variant.NULL.asDouble(null));
    }

    @Test
    void cross_type_equality() {
        assertEquals(Variant.valueOf(1), Variant.valueOf(1.0));
        assertEquals(Variant.valueOf(1), Variant.valueOf(1L));
        assertEquals(Variant.valueOf(1), Variant.valueOf("1"));
        assertEquals(Variant.valueOf(1.5f), Variant.valueOf(1.5));
        assertEquals(Variant.TRUE, Variant.valueOf(1));
        assertEquals(Variant.FALSE, Variant.valueOf(0));
        assertNotEquals(Variant.valueOf(1), Variant.valueOf(2));
        assertNotEquals(Variant.TRUE, Variant.valueOf("no"));
    }

    @Test
    void conversions() throws Exception {
        assertEquals(3.14, Variant.valueOf("3.14").asDouble(), 1e-9);
        assertEquals(42, Variant.valueOf(42.9).asInteger());
        assertTrue(Variant.valueOf("yes").asBoolean() == false); // не число и не "true"
        assertTrue(Variant.valueOf("true").asBoolean());
        assertTrue(Variant.valueOf(1).asBoolean());
        assertFalse(Variant.valueOf(0).asBoolean());
    }

    @Test
    void datetime_as_instant() throws Exception {
        final Instant ts = Instant.ofEpochMilli(1_700_000_000_000L);
        assertEquals(ts, Variant.valueOf(ts).asInstant());
        assertEquals(ts, Variant.valueOf(java.util.Date.from(ts)).asInstant());
        assertEquals(VariantType.INT64, Variant.valueOf(ts).getType());
    }

    @Test
    void comparator_and_sort() {
        final java.util.List<Variant> list = new java.util.ArrayList<>(java.util.List.of(
                Variant.valueOf(3), Variant.valueOf(1), Variant.NULL,
                Variant.valueOf(2.5), Variant.valueOf("0.5")));
        java.util.Collections.sort(list);
        assertEquals(Variant.NULL, list.get(0));
        assertEquals(Variant.valueOf("0.5"), list.get(1));
        assertEquals(Variant.valueOf(1),    list.get(2));
        assertEquals(Variant.valueOf(2.5),  list.get(3));
        assertEquals(Variant.valueOf(3),    list.get(4));
    }

    @Test
    void byte_short_float_are_numeric() throws Exception {
        assertEquals(10, Variant.valueOf((byte) 10).asInteger());
        assertEquals(300, Variant.valueOf((short) 300).asInteger());
        assertEquals(1.5, Variant.valueOf(1.5f).asDouble(), 1e-9);
        assertEquals(VariantType.INT32, Variant.valueOf((byte) 10).getType());
        assertEquals(VariantType.DOUBLE, Variant.valueOf(1.5f).getType());
    }
}