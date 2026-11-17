package com.opcproxy.tags.chain.item;

import com.opcproxy.core.Variant;
import com.opcproxy.core.WriteAttributeResults;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class LevelAlarmChainItemTest {

    /** Конфигурирует high=100, highActive=true. */
    private LevelAlarmChainItem withHigh(double highPreset) {
        LevelAlarmChainItem item = new LevelAlarmChainItem(null);
        Map<String, Variant> cfg = new HashMap<>();
        cfg.put(LevelAlarmChainItem.HIGH_PRESET, Variant.valueOf(highPreset));
        cfg.put(LevelAlarmChainItem.HIGH_ACTIVE, Variant.TRUE);
        WriteAttributeResults res = item.setAttributes(cfg);
        assertFalse(res.get(LevelAlarmChainItem.HIGH_PRESET).isError());
        return item;
    }

    @Test
    void high_alarm_fires_when_value_reaches_preset() {
        LevelAlarmChainItem item = withHigh(100.0);
        Map<String, Variant> attrs = new HashMap<>();

        item.process(Variant.valueOf(100.0), attrs);

        assertEquals(Variant.TRUE, attrs.get(LevelAlarmChainItem.HIGH_ALARM));
    }

    @Test
    void high_alarm_fires_when_above_preset() {
        LevelAlarmChainItem item = withHigh(100.0);
        Map<String, Variant> attrs = new HashMap<>();

        item.process(Variant.valueOf(150.0), attrs);

        assertEquals(Variant.TRUE, attrs.get(LevelAlarmChainItem.HIGH_ALARM));
    }

    @Test
    void high_alarm_no_alarm_below_preset() {
        LevelAlarmChainItem item = withHigh(100.0);
        Map<String, Variant> attrs = new HashMap<>();

        item.process(Variant.valueOf(50.0), attrs);

        assertEquals(Variant.FALSE, attrs.get(LevelAlarmChainItem.HIGH_ALARM));
    }

    @Test
    void no_alarm_when_active_flag_false() {
        LevelAlarmChainItem item = new LevelAlarmChainItem(null);
        Map<String, Variant> cfg = new HashMap<>();
        cfg.put(LevelAlarmChainItem.HIGH_PRESET, Variant.valueOf(100.0));
        cfg.put(LevelAlarmChainItem.HIGH_ACTIVE, Variant.FALSE);   // выключен
        item.setAttributes(cfg);

        Map<String, Variant> attrs = new HashMap<>();
        item.process(Variant.valueOf(150.0), attrs);

        assertNull(attrs.get(LevelAlarmChainItem.HIGH_ALARM),
                "HIGH_ALARM удалён — уставка не активна");
    }

    @Test
    void no_alarm_when_preset_is_null() {
        LevelAlarmChainItem item = new LevelAlarmChainItem(null);
        Map<String, Variant> cfg = new HashMap<>();
        cfg.put(LevelAlarmChainItem.HIGH_ACTIVE, Variant.TRUE);   // без пресета
        item.setAttributes(cfg);

        Map<String, Variant> attrs = new HashMap<>();
        item.process(Variant.valueOf(150.0), attrs);

        assertNull(attrs.get(LevelAlarmChainItem.HIGH_ALARM));
    }

    @Test
    void low_alarm_fires_when_value_below_preset() {
        LevelAlarmChainItem item = new LevelAlarmChainItem(null);
        Map<String, Variant> cfg = new HashMap<>();
        cfg.put(LevelAlarmChainItem.LOW_PRESET, Variant.valueOf(20.0));
        cfg.put(LevelAlarmChainItem.LOW_ACTIVE, Variant.TRUE);
        item.setAttributes(cfg);

        Map<String, Variant> attrs = new HashMap<>();
        item.process(Variant.valueOf(10.0), attrs);

        assertEquals(Variant.TRUE, attrs.get(LevelAlarmChainItem.LOW_ALARM));
    }

    @Test
    void null_value_no_alarm_eval() {
        LevelAlarmChainItem item = withHigh(100.0);
        Map<String, Variant> attrs = new HashMap<>();
        item.process(Variant.NULL, attrs);
        assertNull(attrs.get(LevelAlarmChainItem.HIGH_ALARM),
                "нет значения — аларм не вычисляется");
    }

    @Test
    void binders_published_as_attributes() {
        LevelAlarmChainItem item = withHigh(100.0);
        Map<String, Variant> attrs = new HashMap<>();
        item.process(Variant.valueOf(50.0), attrs);

        // addAttributes публикует все binder-значения
        assertEquals(Variant.valueOf(100.0), attrs.get(LevelAlarmChainItem.HIGH_PRESET));
        assertEquals(Variant.TRUE, attrs.get(LevelAlarmChainItem.HIGH_ACTIVE));
    }

    @Test
    void value_not_changed_by_chain_item() {
        LevelAlarmChainItem item = withHigh(100.0);
        Map<String, Variant> attrs = new HashMap<>();
        Variant result = item.process(Variant.valueOf(50.0), attrs);
        assertNull(result);
    }
}