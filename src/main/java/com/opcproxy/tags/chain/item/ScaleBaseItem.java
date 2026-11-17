package com.opcproxy.tags.chain.item;

import com.opcproxy.core.Variant;
import com.opcproxy.tags.chain.BaseChainItemCommon;
import com.opcproxy.tags.chain.HiveServiceRegistry;
import com.opcproxy.tags.chain.VariantBinder;

import java.util.Map;

/**
 * Базовый chain-item «линейное масштабирование» (порт
 * {@code org.openscada.da.server.common.chain.item.ScaleBaseItem}).
 *
 * <p>Если задан {@code scaleFactor}, умножает значение на него и
 * возвращает новое значение. В атрибутах при этом:
 * <ul>
 *   <li>{@code <base>.raw}   — исходное значение (до умножения);</li>
 *   <li>{@code <base>.error} — текст ошибки, если что-то пошло не так;</li>
 *   <li>{@code <base>.factor} — текущий множитель (публикуется через addAttributes).</li>
 * </ul>
 *
 * <p>Наследники задают {@link #getBase()} — префикс ключей (например,
 * {@code "org.openscada.da.scale.input"}).
 */
public abstract class ScaleBaseItem extends BaseChainItemCommon {

    public static final String SCALE_FACTOR = ".factor";
    public static final String SCALE_RAW    = ".raw";
    public static final String SCALE_ERROR  = ".error";

    private final VariantBinder scaleFactor = new VariantBinder(Variant.NULL);

    public ScaleBaseItem(final HiveServiceRegistry serviceRegistry) {
        super(serviceRegistry);

        addBinder(getFactorName(), scaleFactor);
        setReservedAttributes(getRawName(), getErrorName());
    }

    @Override
    public Variant process(final Variant value, final Map<String, Variant> attributes) {
        Variant newValue = null;

        attributes.put(getRawName(), null);
        attributes.put(getErrorName(), null);
        try {
            final Variant factor = scaleFactor.getValue();
            if (!factor.isNull()) {
                attributes.put(getRawName(), Variant.valueOf(value));
                newValue = Variant.valueOf(value.asDouble() * factor.asDouble());
            }
        } catch (final Exception e) {
            attributes.put(getErrorName(), Variant.valueOf(e.getMessage()));
        }

        addAttributes(attributes);

        return newValue;
    }

    private String getFactorName() {
        return getBase() + SCALE_FACTOR;
    }

    private String getErrorName() {
        return getBase() + SCALE_ERROR;
    }

    private String getRawName() {
        return getBase() + SCALE_RAW;
    }

    /** Префикс ключей атрибутов (задаёт наследник). */
    protected abstract String getBase();
}