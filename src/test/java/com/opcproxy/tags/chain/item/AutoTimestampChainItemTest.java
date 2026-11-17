package com.opcproxy.tags.chain.item;

import com.opcproxy.core.Variant;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AutoTimestampChainItemTest {

    @Test
    void adds_timestamp_on_first_change() {
        AutoTimestampChainItem item = new AutoTimestampChainItem();
        Map<String, Variant> attrs = new HashMap<>();

        Variant result = item.process(Variant.valueOf(42), attrs);

        assertNull(result, "value не меняем");
        assertTrue(attrs.containsKey("timestamp"));
        assertNotNull(attrs.get("timestamp"));
    }

    @Test
    void same_value_no_new_timestamp() {
        AutoTimestampChainItem item = new AutoTimestampChainItem();
        Map<String, Variant> attrs = new HashMap<>();

        item.process(Variant.valueOf(42), attrs);
        Variant firstTs = attrs.get("timestamp");

        attrs.clear();
        item.process(Variant.valueOf(42), attrs);
        assertFalse(attrs.containsKey("timestamp"), "значение не изменилось — timestamp не ставим");
        assertNotNull(firstTs);
    }

    @Test
    void changed_value_new_timestamp() {
        AutoTimestampChainItem item = new AutoTimestampChainItem();
        Map<String, Variant> attrs = new HashMap<>();

        item.process(Variant.valueOf(42), attrs);
        Variant firstTs = attrs.get("timestamp");

        try { Thread.sleep(2); } catch (InterruptedException ignore) {}
        attrs.clear();
        item.process(Variant.valueOf(43), attrs);

        assertTrue(attrs.containsKey("timestamp"));
        assertNotEquals(firstTs, attrs.get("timestamp"));
    }

    @Test
    void existing_timestamp_not_overwritten() {
        AutoTimestampChainItem item = new AutoTimestampChainItem();
        Map<String, Variant> attrs = new HashMap<>();
        Variant sourceTs = Variant.valueOf(1_000_000L);
        attrs.put("timestamp", sourceTs);

        item.process(Variant.valueOf(42), attrs);

        assertEquals(sourceTs, attrs.get("timestamp"), "timestamp от источника приоритетнее");
    }

    @Test
    void null_value_no_effect() {
        AutoTimestampChainItem item = new AutoTimestampChainItem();
        Map<String, Variant> attrs = new HashMap<>();
        item.process(null, attrs);
        assertTrue(attrs.isEmpty());
    }
}