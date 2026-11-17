package com.opcproxy.tags.chain;

import com.opcproxy.core.Variant;

/**
 * Аналог org.openscada.da.server.common.chain.AttributeBinder.
 *
 * Binder «привязывает» один атрибут к конкретному полю chain-item'а:
 *   highEU → VariantBinder.getValue() = Variant(150.0)
 *   high.active → BooleanBinder.getSafeValue(false) = false
 *
 * Использование (в BaseChainItemCommon):
 *   addBinder("highEU", highBinder);
 *   // → highBinder.bind(Variant.valueOf(150)) при setAttributes
 *   // → getAttributeValue() возвращает текущее значение для сериализации
 *
 * Пакет tags.chain — потому что binders имеют смысл только в паре
 * с BaseChainItemCommon (появятся на этапе 7).
 */
public interface AttributeBinder {

    /**
     * Установить значение из Variant (обычно из setAttributes chain-item'а).
     * Может бросить исключение, если значение несовместимо с типом binder'а.
     */
    void bind(Variant value) throws Exception;

    /**
     * Текущее значение в виде Variant (для сериализации в addAttributes).
     * Никогда не null; для отсутствующего значения — Variant.NULL или default.
     */
    Variant getAttributeValue();
}