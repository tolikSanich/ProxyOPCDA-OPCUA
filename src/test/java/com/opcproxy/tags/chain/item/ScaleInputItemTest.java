package com.opcproxy.tags.chain.item;

import com.opcproxy.core.Variant;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ScaleInputItemTest {

    private static final String FACTOR_KEY = "org.openscada.da.scale.input.factor";
    private static final String RAW_KEY    = "org.openscada.da.scale.input.raw";
    private static final String ERROR_KEY  = "org.openscada.da.scale.input.error";

    @Test
    void no_factor_value_unchanged() {
        ScaleInputItem item = new ScaleInputItem(null);
        Map<String, Variant> attrs = new HashMap<>();

        Variant result = item.process(Variant.valueOf(10.0), attrs);

        assertNull(result, "factor не задан — значение не меняем");
        assertNull(attrs.get(RAW_KEY));
        assertNull(attrs.get(ERROR_KEY));
    }

    @Test
    void factor_multiplies_value() throws Exception {
        ScaleInputItem item = new ScaleInputItem(null);
        Map<String, Variant> cfg = new HashMap<>();
        cfg.put(FACTOR_KEY, Variant.valueOf(2.5));
        item.setAttributes(cfg);

        Map<String, Variant> attrs = new HashMap<>();
        Variant result = item.process(Variant.valueOf(10.0), attrs);

        assertNotNull(result);
        assertEquals(25.0, result.asDouble(), 1e-9);
        assertEquals(Variant.valueOf(10.0), attrs.get(RAW_KEY));
        assertNull(attrs.get(ERROR_KEY));
    }

    @Test
    void null_value_with_factor_sets_error() {
        ScaleInputItem item = new ScaleInputItem(null);
        Map<String, Variant> cfg = new HashMap<>();
        cfg.put(FACTOR_KEY, Variant.valueOf(2.0));
        item.setAttributes(cfg);

        Map<String, Variant> attrs = new HashMap<>();
        Variant result = item.process(Variant.NULL, attrs);

        assertNull(result, "нет значения — нет масштабирования");
        assertNotNull(attrs.get(ERROR_KEY), "ошибка (NullValueException) — в ERROR");
    }

    @Test
    void factor_published_as_attribute() throws Exception {
        ScaleInputItem item = new ScaleInputItem(null);
        Map<String, Variant> cfg = new HashMap<>();
        cfg.put(FACTOR_KEY, Variant.valueOf(2.5));
        item.setAttributes(cfg);

        Map<String, Variant> attrs = new HashMap<>();
        item.process(Variant.valueOf(10.0), attrs);

        assertEquals(Variant.valueOf(2.5), attrs.get(FACTOR_KEY));
    }
}