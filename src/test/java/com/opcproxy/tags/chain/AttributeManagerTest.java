package com.opcproxy.tags.chain;

import com.opcproxy.core.AttributeMode;
import com.opcproxy.core.DataItem;
import com.opcproxy.core.DataItemInformation;
import com.opcproxy.core.DataItemInformationBase;
import com.opcproxy.core.Variant;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AttributeManagerTest {

    /** Простейший DataItem — записывает notifyData-вызовы. */
    private static class RecordingDataItem implements DataItem {
        final List<Map<String, Variant>> notified = new ArrayList<>();
        final List<Variant> notifiedValues = new ArrayList<>();
        final Map<String, Variant> attrs = new HashMap<>();

        @Override
        public DataItemInformation getInformation() {
            return new DataItemInformationBase("dummy");
        }

        @Override
        public Map<String, Variant> getAttributes() {
            return attrs;
        }

        @Override
        public void notifyData(Variant value, Map<String, Variant> diff) {
            notifiedValues.add(value);
            notified.add(diff);
        }
    }

    @Test
    void update_notifies_on_change() {
        RecordingDataItem item = new RecordingDataItem();
        AttributeManager mgr = new AttributeManager(item);

        Map<String, Variant> updates = new HashMap<>();
        updates.put("a", Variant.valueOf(1));
        mgr.update(Variant.valueOf(42), updates);

        assertEquals(1, item.notified.size());
        assertEquals(Variant.valueOf(42), item.notifiedValues.get(0));
        assertEquals(Variant.valueOf(1), item.notified.get(0).get("a"));
        assertEquals(Variant.valueOf(1), mgr.get().get("a"));
    }

    @Test
    void update_no_notify_on_no_change() {
        RecordingDataItem item = new RecordingDataItem();
        AttributeManager mgr = new AttributeManager(item);

        Map<String, Variant> updates = new HashMap<>();
        updates.put("a", Variant.valueOf(1));
        mgr.update(Variant.valueOf(42), updates);
        int callsAfterFirst = item.notified.size();

        // Повторное обновление с тем же атрибутом, без значения — не должно нотифицировать.
        mgr.update(null, updates);
        assertEquals(callsAfterFirst, item.notified.size());
    }

    @Test
    void set_mode_removes_absent_keys() {
        RecordingDataItem item = new RecordingDataItem();
        AttributeManager mgr = new AttributeManager(item);

        Map<String, Variant> initial = new HashMap<>();
        initial.put("a", Variant.valueOf(1));
        initial.put("b", Variant.valueOf(2));
        mgr.set(Variant.NULL, initial);
        assertEquals(2, mgr.get().size());

        Map<String, Variant> replaced = new HashMap<>();
        replaced.put("b", Variant.valueOf(20));
        // SET-режим — через update(value, updates, mode); set(Variant, Map) — это SET без mode.
        mgr.update(null, replaced, AttributeMode.SET);

        assertFalse(mgr.get().containsKey("a"));
        assertEquals(Variant.valueOf(20), mgr.get().get("b"));
    }
}