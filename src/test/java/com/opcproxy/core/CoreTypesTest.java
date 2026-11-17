package com.opcproxy.core;

import org.junit.jupiter.api.Test;

import java.util.EnumSet;
import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class CoreTypesTest {

    // ---------- IODirection ----------

    @Test
    void iodirection_values() {
        assertEquals(2, IODirection.values().length);
        assertEquals(IODirection.INPUT,  IODirection.valueOf("INPUT"));
        assertEquals(IODirection.OUTPUT, IODirection.valueOf("OUTPUT"));
    }

    // ---------- DataItemInformationBase: конструкторы ----------

    @Test
    void info_default_is_input() {
        final var info = new DataItemInformationBase("Tank1");
        assertEquals("Tank1", info.getName());
        assertEquals(Set.of(IODirection.INPUT), info.getIODirection());
    }

    @Test
    void info_with_explicit_directions() {
        final var info = new DataItemInformationBase("Cmd1",
                EnumSet.of(IODirection.INPUT, IODirection.OUTPUT));
        assertEquals(2, info.getIODirection().size());
        assertTrue(info.getIODirection().containsAll(
                EnumSet.of(IODirection.INPUT, IODirection.OUTPUT)));
    }

    @Test
    void info_blank_name_rejected() {
        assertThrows(IllegalArgumentException.class, () -> new DataItemInformationBase(""));
        assertThrows(IllegalArgumentException.class, () -> new DataItemInformationBase("   "));
        assertThrows(NullPointerException.class, () -> new DataItemInformationBase((String) null));
    }

    @Test
    void info_null_or_empty_directions() {
        final var infoEmpty = new DataItemInformationBase("T", EnumSet.noneOf(IODirection.class));
        assertTrue(infoEmpty.getIODirection().isEmpty());

        final var infoNull = new DataItemInformationBase("T", (Set<IODirection>) null);
        assertTrue(infoNull.getIODirection().isEmpty());
    }

    // ---------- DataItemInformationBase: equals/hashCode ----------

    @Test
    void info_equality_by_name_only() {
        // КРИТИЧНО: iodirection НЕ участвует в equals (контракт оригинала)
        final var a = new DataItemInformationBase("Tank1", EnumSet.of(IODirection.INPUT));
        final var b = new DataItemInformationBase("Tank1", EnumSet.of(IODirection.OUTPUT));
        final var c = new DataItemInformationBase("Tank2", EnumSet.of(IODirection.INPUT));

        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());
        assertNotEquals(a, c);
        assertNotEquals(a, null);
        assertNotEquals(a, "Tank1");
    }

    @Test
    void info_usable_as_hashmap_key() {
        // lookupItem(new DataItemInformationBase(id)) должен работать
        final var map = new java.util.HashMap<DataItemInformation, String>();
        map.put(new DataItemInformationBase("Tank1", EnumSet.of(IODirection.INPUT)), "value1");
        assertEquals("value1", map.get(new DataItemInformationBase("Tank1")));
        assertNull(map.get(new DataItemInformationBase("Tank2")));
    }

    // ---------- DataItemInformationBase: unmodifiable ----------

    @Test
    void info_direction_is_immutable_copy() {
        final Set<IODirection> src = new HashSet<>(Set.of(IODirection.INPUT));
        final var info = new DataItemInformationBase("T", src);

        // Изменение исходного set не влияет на info
        src.add(IODirection.OUTPUT);
        assertEquals(Set.of(IODirection.INPUT), info.getIODirection());

        // Сам getIODirection() — unmodifiable
        assertThrows(UnsupportedOperationException.class,
                () -> info.getIODirection().add(IODirection.OUTPUT));
    }

    @Test
    void info_copy_constructor() {
        final DataItemInformation src = new DataItemInformationBase(
                "Tank1", EnumSet.of(IODirection.INPUT, IODirection.OUTPUT));
        final var copy = new DataItemInformationBase(src);

        assertEquals(src.getName(), copy.getName());
        assertEquals(src.getIODirection(), copy.getIODirection());
        assertEquals(src, copy);   // equals по имени
    }

    // ---------- AttributeMode ----------

    @Test
    void attribute_mode_values() {
        assertEquals(2, AttributeMode.values().length);
        assertEquals(AttributeMode.SET,    AttributeMode.valueOf("SET"));
        assertEquals(AttributeMode.UPDATE, AttributeMode.valueOf("UPDATE"));
    }
}