package com.opcproxy.core.utils;

import com.opcproxy.core.Variant;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AttributesHelperTest {

    private Map<String, Variant> mapOf(Object... kv) {
        Map<String, Variant> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], Variant.valueOf(kv[i + 1]));
        return m;
    }

    @Test
    void merge_adds_new_keys() {
        Map<String, Variant> target = mapOf("a", 1);
        Map<String, Variant> change = mapOf("b", 2);
        Map<String, Variant> diff = new HashMap<>();
        AttributesHelper.mergeAttributes(target, change, diff);
        assertEquals(Variant.valueOf(1), target.get("a"));
        assertEquals(Variant.valueOf(2), target.get("b"));
        assertEquals(Variant.valueOf(2), diff.get("b"));
        assertFalse(diff.containsKey("a"));
    }

    @Test
    void merge_null_value_removes_key() {
        Map<String, Variant> target = mapOf("a", 1);
        Map<String, Variant> change = new HashMap<>();
        change.put("a", null);
        Map<String, Variant> diff = new HashMap<>();
        AttributesHelper.mergeAttributes(target, change, diff);
        assertFalse(target.containsKey("a"));
        assertTrue(diff.containsKey("a"));
        assertNull(diff.get("a"));
    }

    @Test
    void merge_variant_null_removes_key() {
        Map<String, Variant> target = mapOf("a", 1);
        Map<String, Variant> change = new HashMap<>();
        change.put("a", Variant.NULL);
        Map<String, Variant> diff = new HashMap<>();
        AttributesHelper.mergeAttributes(target, change, diff);
        assertFalse(target.containsKey("a"));
        assertTrue(diff.containsKey("a"));
    }

    @Test
    void merge_unchanged_value_no_diff() {
        Map<String, Variant> target = mapOf("a", 1);
        Map<String, Variant> change = mapOf("a", 1);
        Map<String, Variant> diff = new HashMap<>();
        AttributesHelper.mergeAttributes(target, change, diff);
        assertTrue(diff.isEmpty());
    }

    @Test
    void merge_initial_clears_target() {
        Map<String, Variant> target = mapOf("a", 1, "b", 2);
        Map<String, Variant> change = mapOf("c", 3);
        AttributesHelper.mergeAttributes(target, change, true);
        assertEquals(1, target.size());
        assertEquals(Variant.valueOf(3), target.get("c"));
    }

    @Test
    void set_replaces_exactly() {
        Map<String, Variant> target = mapOf("a", 1, "b", 2);
        Map<String, Variant> values = mapOf("b", 20, "c", 3);
        Map<String, Variant> diff = new HashMap<>();
        AttributesHelper.set(target, values, diff);
        assertFalse(target.containsKey("a"));
        assertEquals(Variant.valueOf(20), target.get("b"));
        assertEquals(Variant.valueOf(3), target.get("c"));
        assertTrue(diff.containsKey("a"));
        assertNull(diff.get("a"));
        assertEquals(Variant.valueOf(20), diff.get("b"));
        assertEquals(Variant.valueOf(3), diff.get("c"));
    }

    @Test
    void diff_reports_changes() {
        // Семантика оригинала: diff(source, target) — «как из source получить target».
        //  - ключ в source, нет в target        → значение = null (удалить)
        //  - ключ в target, нет в source        → значение = target[key] (добавить)
        //  - ключ в обоих с одинаковым значением → не попадает в diff
        Map<String, Variant> source = mapOf("a", 1, "b", 2);
        Map<String, Variant> target = mapOf("a", 1, "c", 3);
        Map<String, Variant> diff = AttributesHelper.diff(source, target);

        // "a" — одинаковое значение в обоих → не в diff
        assertFalse(diff.containsKey("a"));

        // "b" — есть в source, нет в target → удалить
        assertTrue(diff.containsKey("b"));
        assertNull(diff.get("b"));

        // "c" — нет в source, есть в target → добавить со значением target
        assertTrue(diff.containsKey("c"));
        assertEquals(Variant.valueOf(3), diff.get("c"));
    }
}