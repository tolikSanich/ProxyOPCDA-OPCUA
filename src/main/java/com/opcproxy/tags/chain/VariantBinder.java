package com.opcproxy.tags.chain;

import com.opcproxy.core.Variant;

/**
 * Аналог org.openscada.da.server.common.chain.VariantBinder.
 *
 * Универсальный binder — хранит любой Variant. Используется для:
 *   LevelAlarmChainItem.HIGH_PRESET / LOW_PRESET / HIGHHIGH_PRESET / LOWLOW_PRESET
 *   ScaleBaseItem.factor
 *   ManualOverrideChainItem.value / .reason / .user
 *
 * Семантика bind:
 *   bind(null)             → value = null → getValue() вернёт default
 *   bind(Variant.NULL)     → value = Variant.NULL → getValue() вернёт Variant.NULL
 *   bind(Variant.valueOf(150)) → value = 150
 *
 * ВАЖНО: getAttributeValue() никогда не возвращает null —
 *   если ни value, ни default не заданы, вернётся Variant.NULL.
 *   Это требование интерфейса AttributeBinder (addAttributes не должен
 *   писать null в Map, иначе ключ будет удалён).
 */
public class VariantBinder implements AttributeBinder {

    private final Variant defaultValue;

    private Variant value = null;

    public VariantBinder() {
        this(null);
    }

    public VariantBinder(final Variant defaultValue) {
        this.defaultValue = defaultValue;
    }

    @Override
    public void bind(final Variant value) {
        this.value = value;
    }

    /**
     * Текущее значение. Если bind ещё не было / bind(null) — возвращает default.
     * Если default == null → Variant.NULL.
     */
    public Variant getValue() {
        if (this.value != null) {
            return this.value;
        }
        return this.defaultValue != null ? this.defaultValue : Variant.NULL;
    }

    /** Безопасное чтение: значение или defaultValue (в виде Variant). */
    public Variant getSafeValue(final Variant safeDefault) {
        if (this.value != null) {
            return this.value;
        }
        return this.defaultValue != null ? this.defaultValue : safeDefault;
    }

    @Override
    public Variant getAttributeValue() {
        return getValue();   // никогда не null
    }
}