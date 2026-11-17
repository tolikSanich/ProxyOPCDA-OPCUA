package com.opcproxy.tags.chain.item;

import com.opcproxy.core.Variant;
import com.opcproxy.tags.chain.BaseChainItemCommon;

import java.util.Map;

/**
 * Chain-item, проставляющий атрибут {@code "timestamp"} при изменении значения
 * (порт {@code org.openscada.da.server.common.chain.item.AutoTimestampChainItem}).
 *
 * <p>Семантика:
 * <ul>
 *   <li>значение не изменилось → {@code timestamp} не трогаем;</li>
 *   <li>значение изменилось и {@code timestamp} ещё нет в attributes
 *       → ставим {@code Variant.valueOf(System.currentTimeMillis())};</li>
 *   <li>значение изменилось, но {@code timestamp} уже есть (например, пришёл от OPC DA)
 *       → не перезаписываем (приоритет источника).</li>
 * </ul>
 *
 * <p>Возвращает {@code null} (значение не меняет) — только атрибуты.
 */
public class AutoTimestampChainItem extends BaseChainItemCommon {

    private Variant lastValue = Variant.NULL;

    public AutoTimestampChainItem() {
        super(null);              // persistence не нужна
    }

    @Override
    public Variant process(final Variant value, final Map<String, Variant> attributes) {
        if (value == null) {
            // нет изменения значения — только атрибуты
            return null;
        }
        if (!lastValue.equals(value)) {
            if (!attributes.containsKey("timestamp")) {
                attributes.put("timestamp", Variant.valueOf(System.currentTimeMillis()));
            }
            lastValue = value;
        }
        return null;
    }
}