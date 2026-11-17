package com.opcproxy.tags.chain.item;

import com.opcproxy.core.Variant;
import com.opcproxy.tags.chain.BaseChainItemCommon;
import com.opcproxy.tags.chain.BooleanBinder;
import com.opcproxy.tags.chain.HiveServiceRegistry;
import com.opcproxy.tags.chain.VariantBinder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;

/**
 * Chain-item «уставки уровня» (порт
 * {@code org.openscada.da.server.common.chain.item.LevelAlarmChainItem}).
 *
 * <p>По значениям {@code high/low/highhigh/lowlow} уставок и флагам
 * {@code *Active} вычисляет булевы атрибуты «аларм/не аларм»:
 * <ul>
 *   <li>{@code HIGH_ALARM} = value ≥ highPreset (если highActive);</li>
 *   <li>{@code LOW_ALARM}  = value ≤ lowPreset  (если lowActive);</li>
 *   <li>{@code HIGHHIGH_ALARM}, {@code LOWLOW_ALARM} — аналогично;</li>
 *   <li>при ошибке вычисления — {@code *_ERROR} с текстом исключения.</li>
 * </ul>
 *
 * <p>Уставки и флаги можно менять через {@link #setAttributes(Map)} —
 * они хранятся в binder'ах (в памяти; persistence нет).
 *
 * <p>В конце {@link #process} вызывается {@code addAttributes(attributes)} —
 * binder-значения (пресеты и флаги) становятся видны потребителю как
 * атрибуты тега. Это позволяет клиенту понять, какие уставки активны.
 */
/**
 * ...
 * <p><b>Порядок в chain.</b> По умолчанию Scale → LevelAlarm (см.
 * {@code TagAttributesConfig.alarmOnScaledValue()}) — уставки в EU.
 * При {@code alarmOnScaledValue=false} chain идёт LevelAlarm → Scale:
 * аларм вычисляется на «сыром» значении, затем масштабируется для выхода.
 */
public class LevelAlarmChainItem extends BaseChainItemCommon {

    private static final Logger log = LoggerFactory.getLogger(LevelAlarmChainItem.class);

    // ---- ключи атрибутов (контракт с потребителями) ----

    public static final String HIGH_ACTIVE     = "org.openscada.da.level.high.active";
    public static final String HIGHHIGH_ACTIVE = "org.openscada.da.level.highhigh.active";
    public static final String LOW_ACTIVE      = "org.openscada.da.level.low.active";
    public static final String LOWLOW_ACTIVE   = "org.openscada.da.level.lowlow.active";

    public static final String HIGH_PRESET     = "org.openscada.da.level.high.preset";
    public static final String HIGHHIGH_PRESET = "org.openscada.da.level.highhigh.preset";
    public static final String LOW_PRESET      = "org.openscada.da.level.low.preset";
    public static final String LOWLOW_PRESET   = "org.openscada.da.level.lowlow.preset";

    public static final String HIGH_ALARM     = "org.openscada.da.level.high.alarm";
    public static final String HIGHHIGH_ALARM = "org.openscada.da.level.highhigh.alarm";
    public static final String LOWLOW_ALARM   = "org.openscada.da.level.lowlow.alarm";
    public static final String LOW_ALARM      = "org.openscada.da.level.low.alarm";

    public static final String HIGH_ERROR     = "org.openscada.da.level.high.error";
    public static final String HIGHHIGH_ERROR = "org.openscada.da.level.highhigh.error";
    public static final String LOW_ERROR      = "org.openscada.da.level.low.error";
    public static final String LOWLOW_ERROR   = "org.openscada.da.level.lowlow.error";

    // ---- binders ----

    private final VariantBinder highLevel     = new VariantBinder(Variant.NULL);
    private final VariantBinder lowLevel      = new VariantBinder(Variant.NULL);
    private final VariantBinder highHighLevel = new VariantBinder(Variant.NULL);
    private final VariantBinder lowLowLevel   = new VariantBinder(Variant.NULL);

    private final BooleanBinder highActive     = new BooleanBinder();
    private final BooleanBinder highHighActive = new BooleanBinder();
    private final BooleanBinder lowActive      = new BooleanBinder();
    private final BooleanBinder lowLowActive   = new BooleanBinder();

    /**
     * @param serviceRegistry маркер (persistence отключена — передаём {@code null})
     */
    public LevelAlarmChainItem(final HiveServiceRegistry serviceRegistry) {
        super(serviceRegistry);

        addBinder(HIGH_PRESET, this.highLevel);
        addBinder(LOW_PRESET, this.lowLevel);
        addBinder(HIGHHIGH_PRESET, this.highHighLevel);
        addBinder(LOWLOW_PRESET, this.lowLowLevel);

        addBinder(HIGH_ACTIVE, this.highActive);
        addBinder(LOW_ACTIVE, this.lowActive);
        addBinder(HIGHHIGH_ACTIVE, this.highHighActive);
        addBinder(LOWLOW_ACTIVE, this.lowLowActive);

        setReservedAttributes(HIGH_ALARM, LOW_ALARM, HIGHHIGH_ALARM, LOWLOW_ALARM);
    }

    @Override
    public Variant process(final Variant value, final Map<String, Variant> attributes) {
        // очищаем результаты предыдущего прохода
        attributes.put(HIGH_ALARM, null);
        attributes.put(LOW_ALARM, null);
        attributes.put(HIGH_ERROR, null);
        attributes.put(LOW_ERROR, null);
        attributes.put(HIGHHIGH_ALARM, null);
        attributes.put(LOWLOW_ALARM, null);
        attributes.put(HIGHHIGH_ERROR, null);
        attributes.put(LOWLOW_ERROR, null);

        // HIGH
        try {
            if (!highLevel.getValue().isNull() && !value.isNull()
                    && highActive.getSafeValue(false)) {
                attributes.put(HIGH_ALARM, Variant.valueOf(
                        value.asDouble() >= highLevel.getValue().asDouble()));
            }
        } catch (final Throwable e) {
            log.info("Failed to evaluate high level alarm", e);
            attributes.put(HIGH_ERROR, Variant.valueOf(e.getMessage()));
        }

        // LOW
        try {
            if (!lowLevel.getValue().isNull() && !value.isNull()
                    && lowActive.getSafeValue(false)) {
                attributes.put(LOW_ALARM, Variant.valueOf(
                        value.asDouble() <= lowLevel.getValue().asDouble()));
            }
        } catch (final Throwable e) {
            log.info("Failed to evaluate low level alarm", e);
            attributes.put(LOW_ERROR, Variant.valueOf(e.getMessage()));
        }

        // HIGHHIGH
        try {
            if (!highHighLevel.getValue().isNull() && !value.isNull()
                    && highHighActive.getSafeValue(false)) {
                attributes.put(HIGHHIGH_ALARM, Variant.valueOf(
                        value.asDouble() >= highHighLevel.getValue().asDouble()));
            }
        } catch (final Throwable e) {
            log.info("Failed to evaluate high high level alarm", e);
            attributes.put(HIGHHIGH_ERROR, Variant.valueOf(e.getMessage()));
        }

        // LOWLOW
        try {
            if (!lowLowLevel.getValue().isNull() && !value.isNull()
                    && lowLowActive.getSafeValue(false)) {
                attributes.put(LOWLOW_ALARM, Variant.valueOf(
                        value.asDouble() <= lowLowLevel.getValue().asDouble()));
            }
        } catch (final Throwable e) {
            log.info("Failed to evaluate low low level alarm", e);
            attributes.put(LOWLOW_ERROR, Variant.valueOf(e.getMessage()));
        }

        // публикуем binder-значения (пресеты и флаги) как атрибуты тега
        addAttributes(attributes);

        return null;   // значение не меняем
    }
}