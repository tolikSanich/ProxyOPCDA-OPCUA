package com.opcproxy.tags.chain;

import com.opcproxy.core.Variant;

/**
 * Аналог org.openscada.da.server.common.chain.BooleanBinder.
 *
 * Хранит одно boolean-значение. Используется для флагов:
 *   LevelAlarmChainItem.HIGH_ACTIVE = "org.openscada.da.level.high.active"
 *   SumAlarmChainItem → alarm.active
 *
 * Семантика bind:
 *   bind(null)            → value = null (не трогаем default)
 *   bind(Variant.NULL)    → value = false  (Variant.NULL.asBoolean() = false)
 *   bind(Variant.TRUE)    → value = true
 *   bind(Variant.valueOf("true"))  → value = true
 *   bind(Variant.valueOf(1))       → value = true
 *
 * getSafeValue(default) — «безопасное» чтение: null → default.
 */
public class BooleanBinder implements AttributeBinder {

    private Boolean value = null;

    @Override
    public void bind(final Variant value) {
        if (value == null) {
            this.value = null;
        } else {
            this.value = value.asBoolean();
        }
    }

    /** Текущее значение или null, если bind ещё не было / bind(null). */
    public Boolean getValue() {
        return value;
    }

    /** Безопасное чтение: null → defaultValue. */
    public boolean getSafeValue(final boolean defaultValue) {
        final Boolean v = value;
        return v == null ? defaultValue : v;
    }

    @Override
    public Variant getAttributeValue() {
        // Variant.valueOf(null) → Variant.NULL — безопасно для addAttributes
        return Variant.valueOf(getValue());
    }
}