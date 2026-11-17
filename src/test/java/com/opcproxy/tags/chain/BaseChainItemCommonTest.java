package com.opcproxy.tags.chain;

import com.opcproxy.core.Variant;
import com.opcproxy.core.WriteAttributeResult;
import com.opcproxy.core.WriteAttributeResults;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class BaseChainItemCommonTest {

    /** Минимальный chain-item для проверки addBinder/getAttributeValue. */
    private static class DummyChainItem extends BaseChainItemCommon {
        DummyChainItem() { super(null); }

        @Override
        public Variant process(Variant value, Map<String, Variant> attributes) {
            addAttributes(attributes);
            return null;
        }
    }

    @Test
    void binders_reflect_bound_values() {
        DummyChainItem item = new DummyChainItem();
        VariantBinder b = new VariantBinder();
        item.addBinder("highEU", b);

        Map<String, Variant> attrs = new HashMap<>();
        item.process(Variant.NULL, attrs);

        assertTrue(attrs.containsKey("highEU"));
        assertEquals(Variant.NULL, attrs.get("highEU"));

        b.bind(Variant.valueOf(150));
        attrs.clear();
        item.process(Variant.NULL, attrs);
        assertEquals(Variant.valueOf(150), attrs.get("highEU"));
    }

    @Test
    void setAttributes_returns_results() {
        DummyChainItem item = new DummyChainItem();
        VariantBinder b = new VariantBinder();
        item.addBinder("highEU", b);
        item.setReservedAttributes("readOnly");

        Map<String, Variant> attrs = new HashMap<>();
        attrs.put("highEU", Variant.valueOf(42));
        attrs.put("readOnly", Variant.TRUE);
        attrs.put("unknown", Variant.valueOf(99));

        WriteAttributeResults results = item.setAttributes(attrs);

        assertEquals(WriteAttributeResult.OK, results.get("highEU"));
        assertTrue(results.get("readOnly").isError());
        assertFalse(results.containsKey("unknown"));   // не наш — не трогаем
        assertEquals(Variant.valueOf(42), b.getValue());
    }

    @Test
    void isPersistent_always_false() {
        assertFalse(new DummyChainItem().isPersistent());
    }

    @Test
    void null_reserved_attributes_handled() {
        DummyChainItem item = new DummyChainItem();
        item.setAttributes(null);
        assertTrue(item.setAttributes(null).isEmpty());
    }
}