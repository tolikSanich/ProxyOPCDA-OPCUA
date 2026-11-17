package com.opcproxy.tags.chain;

import com.opcproxy.core.Variant;

/**
 * Аналог org.openscada.da.server.common.chain.StringBinder.
 *
 * Хранит одну строку. Используется, например, для:
 *   SumAlarmChainItem → alarm.items (CSV-список активных алармов)
 *   ManualOverrideChainItem → org.openscada.da.manual.reason
 *
 * Семантика bind:
 *   bind(null)            → value = null
 *   bind(Variant.NULL)    → value = null (Variant.NULL.asString(null) = null)
 *   bind(Variant.valueOf("HIGH")) → value = "HIGH"
 *
 * getSafeValue(default) — null → default.
 */
public class StringBinder implements AttributeBinder {

    private String value = null;

    @Override
    public void bind(final Variant value) {
        if (value == null) {
            this.value = null;
        } else {
            this.value = value.asString(null);
        }
    }

    /** Текущее значение или null. */
    public String getValue() {
        return value;
    }

    /** Безопасное чтение: null → defaultValue. */
    public String getSafeValue(final String defaultValue) {
        final String v = value;
        return v == null ? defaultValue : v;
    }

    @Override
    public Variant getAttributeValue() {
        // Variant.valueOf(null) → Variant.NULL
        return Variant.valueOf(getValue());
    }
}