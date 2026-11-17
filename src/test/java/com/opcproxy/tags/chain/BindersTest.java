package com.opcproxy.tags.chain;

import com.opcproxy.core.Variant;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BindersTest {

    // ==================== BooleanBinder ====================

    @Test
    void boolean_binder_basic() {
        final BooleanBinder b = new BooleanBinder();
        assertNull(b.getValue());
        assertEquals(false, b.getSafeValue(false));
        assertEquals(true,  b.getSafeValue(true));

        b.bind(Variant.TRUE);
        assertEquals(Boolean.TRUE, b.getValue());
        assertTrue(b.getSafeValue(false));
        assertEquals(Variant.TRUE, b.getAttributeValue());

        b.bind(Variant.FALSE);
        assertEquals(Boolean.FALSE, b.getValue());
        assertFalse(b.getSafeValue(true));
        assertEquals(Variant.FALSE, b.getAttributeValue());
    }

    @Test
    void boolean_binder_coercion() {
        final BooleanBinder b = new BooleanBinder();

        b.bind(Variant.valueOf("true"));
        assertTrue(b.getSafeValue(false));

        b.bind(Variant.valueOf(1));
        assertTrue(b.getSafeValue(false));

        b.bind(Variant.valueOf(0));
        assertFalse(b.getSafeValue(true));

        // Variant.NULL.asBoolean() = false — контракт Variant
        b.bind(Variant.NULL);
        assertEquals(Boolean.FALSE, b.getValue());
        assertEquals(Variant.FALSE, b.getAttributeValue());
    }

    @Test
    void boolean_binder_null_resets() {
        final BooleanBinder b = new BooleanBinder();
        b.bind(Variant.TRUE);
        assertEquals(Boolean.TRUE, b.getValue());

        b.bind(null);
        assertNull(b.getValue());
        assertEquals(true, b.getSafeValue(true));    // null → default
        assertEquals(Variant.NULL, b.getAttributeValue());
    }

    // ==================== StringBinder ====================

    @Test
    void string_binder_basic() {
        final StringBinder b = new StringBinder();
        assertNull(b.getValue());
        assertNull(b.getSafeValue(null));
        assertEquals("n/a", b.getSafeValue("n/a"));

        b.bind(Variant.valueOf("HIGH"));
        assertEquals("HIGH", b.getValue());
        assertEquals("HIGH", b.getSafeValue("n/a"));
        assertEquals(Variant.valueOf("HIGH"), b.getAttributeValue());
    }

    @Test
    void string_binder_variant_null_becomes_null_string() {
        final StringBinder b = new StringBinder();
        b.bind(Variant.NULL);
        assertNull(b.getValue());               // Variant.NULL.asString(null) = null
        assertEquals("default", b.getSafeValue("default"));
        assertEquals(Variant.NULL, b.getAttributeValue());
    }

    @Test
    void string_binder_coercion_from_number() {
        // Variant.asString(null) не бросает на числах — toString
        final StringBinder b = new StringBinder();
        b.bind(Variant.valueOf(42));
        assertEquals("42", b.getValue());
    }

    // ==================== VariantBinder ====================

    @Test
    void variant_binder_without_default() {
        final VariantBinder b = new VariantBinder();
        // Пустой default — getValue() возвращает Variant.NULL (не null)
        assertEquals(Variant.NULL, b.getValue());
        assertEquals(Variant.NULL, b.getAttributeValue());

        b.bind(Variant.valueOf(150));
        assertEquals(Variant.valueOf(150), b.getValue());
        assertEquals(Variant.valueOf(150), b.getAttributeValue());

        // getSafeValue: значение есть → оно; иначе safeDefault
        assertEquals(Variant.valueOf(150), b.getSafeValue(Variant.valueOf(999)));
    }

    @Test
    void variant_binder_with_default() {
        final VariantBinder b = new VariantBinder(Variant.valueOf(7));
        assertEquals(Variant.valueOf(7), b.getValue());
        assertEquals(Variant.valueOf(7), b.getAttributeValue());

        b.bind(Variant.valueOf(42));
        assertEquals(Variant.valueOf(42), b.getValue());

        // bind(null) → value = null → возвращаем default
        b.bind(null);
        assertEquals(Variant.valueOf(7), b.getValue());
        assertEquals(Variant.valueOf(7), b.getAttributeValue());
    }

    @Test
    void variant_binder_variant_null_preserved() {
        // Явный bind(Variant.NULL) — это значение, а НЕ отсутствие.
        // Возвращается Variant.NULL, а НЕ default.
        final VariantBinder b = new VariantBinder(Variant.valueOf(7));
        b.bind(Variant.NULL);
        assertEquals(Variant.NULL, b.getValue());
        assertEquals(Variant.NULL, b.getAttributeValue());
    }

    @Test
    void variant_binder_get_safe_value_priority() {
        final VariantBinder withDefault = new VariantBinder(Variant.valueOf(7));
        // value не задан → default (7), а не safeDefault
        assertEquals(Variant.valueOf(7), withDefault.getSafeValue(Variant.valueOf(999)));

        final VariantBinder noDefault = new VariantBinder();
        // value и default не заданы → safeDefault
        assertEquals(Variant.valueOf(999), noDefault.getSafeValue(Variant.valueOf(999)));
    }

    // ==================== Полиморфизм через интерфейс ====================

    @Test
    void binder_contract_via_interface() throws Exception {
        final AttributeBinder[] binders = {
                new BooleanBinder(), new StringBinder(), new VariantBinder()
        };
        for (final AttributeBinder b : binders) {
            // getAttributeValue никогда не null — контракт AttributeBinder
            assertNotNull(b.getAttributeValue(), b.getClass().getSimpleName());
            // bind не должен падать на типичных входах
            b.bind(Variant.TRUE);
            b.bind(Variant.NULL);
            b.bind(null);
        }
    }
}