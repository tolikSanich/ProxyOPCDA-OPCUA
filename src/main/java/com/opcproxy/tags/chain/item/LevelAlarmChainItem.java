package com.opcproxy.tags.chain.item;

import com.opcproxy.core.Variant;
import com.opcproxy.tags.TagAttributesConfig;
import com.opcproxy.tags.chain.BaseChainItemCommon;
import com.opcproxy.tags.chain.BooleanBinder;
import com.opcproxy.tags.chain.HiveServiceRegistry;
import com.opcproxy.tags.chain.VariantBinder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Chain-item «уставки уровня» с гистерезисом и выдержками времени (п.3 мини-ТЗ).
 *
 * <p>Верхние (HH/HIGH): активация {@code value >= preset} непрерывно activeDelay;
 * снятие {@code value <= preset - deadband} непрерывно clearDelay.
 * Нижние (LL/LOW): зеркально. Вышел из условия до истечения таймера — таймер сброс.
 *
 * <p><b>Потеря качества ≠ возврат в норму:</b> при {@code value == null}
 * (Bad/обрыв) активное состояние УДЕРЖИВАЕТСЯ, незавершённые выдержки сбрасываются.
 *
 * <p>Взаимоисключение/приоритет резолвятся конфигом ({@code enabledLevels()});
 * отключённый уровень не публикует атрибут и сбрасывает своё состояние.
 */
public class LevelAlarmChainItem extends BaseChainItemCommon {
    private static final Logger log = LoggerFactory.getLogger(LevelAlarmChainItem.class);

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

    private final VariantBinder highLevel     = new VariantBinder(Variant.NULL);
    private final VariantBinder lowLevel      = new VariantBinder(Variant.NULL);
    private final VariantBinder highHighLevel = new VariantBinder(Variant.NULL);
    private final VariantBinder lowLowLevel   = new VariantBinder(Variant.NULL);
    private final BooleanBinder highActive     = new BooleanBinder();
    private final BooleanBinder highHighActive = new BooleanBinder();
    private final BooleanBinder lowActive      = new BooleanBinder();
    private final BooleanBinder lowLowActive   = new BooleanBinder();

    /** Конфиг с tuning/EU; null → легаси-поведение (без гистерезиса). */
    private final TagAttributesConfig cfg;

    private static final class LevelState {
        boolean active;
        Long trueSince;   // nano: условие активации непрерывно истинно с
        Long falseSince;  // nano: условие снятия непрерывно истинно с
        void resetTimers() { trueSince = null; falseSince = null; }
    }
    private final Map<String, LevelState> states = new ConcurrentHashMap<>();

    /** Легаси-конструктор (без конфига): простое сравнение, как раньше. */
    public LevelAlarmChainItem(final HiveServiceRegistry serviceRegistry) {
        this(serviceRegistry, null);
    }

    public LevelAlarmChainItem(final HiveServiceRegistry serviceRegistry, TagAttributesConfig cfg) {
        super(serviceRegistry);
        this.cfg = cfg;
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
        attributes.put(HIGH_ALARM, null);
        attributes.put(LOW_ALARM, null);
        attributes.put(HIGH_ERROR, null);
        attributes.put(LOW_ERROR, null);
        attributes.put(HIGHHIGH_ALARM, null);
        attributes.put(LOWLOW_ALARM, null);
        attributes.put(HIGHHIGH_ERROR, null);
        attributes.put(LOWLOW_ERROR, null);

        if (cfg == null) {
            legacyEvaluate(value, attributes);
            addAttributes(attributes);
            return null;
        }

        Set<String> enabled = cfg.enabledLevels();
        long now = System.nanoTime();
        for (String level : TagAttributesConfig.LEVELS) {
            String alarmKey = alarmKey(level);
            LevelState st = states.computeIfAbsent(level, k -> new LevelState());
            Double preset = cfg.presetOf(level);
            if (!enabled.contains(level) || preset == null) {
                st.active = false;
                st.resetTimers();
                continue;   // атрибут остаётся null (уровень выключен)
            }
            // Потеря качества: удерживаем состояние, сбрасываем выдержки
            if (value == null || value.isNull()) {
                st.resetTimers();
                attributes.put(alarmKey, Variant.valueOf(st.active));
                continue;
            }
            double v;
            try {
                v = value.asDouble();
            } catch (Exception e) {
                attributes.put(errorKey(level), Variant.valueOf(e.getMessage()));
                st.resetTimers();
                attributes.put(alarmKey, Variant.valueOf(st.active));
                continue;
            }
            double db = deadbandOf(level);
            boolean high = level.equals(TagAttributesConfig.LEVEL_HH)
                    || level.equals(TagAttributesConfig.LEVEL_H);
            boolean actCond = high ? v >= preset : v <= preset;
            boolean clrCond = high ? v <= preset - db : v >= preset + db;
            long actNs = cfg.tuningOf(level).activeDelay() * 1_000_000L;
            long clrNs = cfg.tuningOf(level).clearDelay() * 1_000_000L;

            if (!st.active) {
                if (actCond) {
                    if (st.trueSince == null) {
                        st.trueSince = now;
                    }
                    if (now - st.trueSince >= actNs) {
                        st.active = true;
                        st.resetTimers();
                    }
                } else {
                    st.trueSince = null;
                }
            } else {
                if (clrCond) {
                    if (st.falseSince == null) {
                        st.falseSince = now;
                    }
                    if (now - st.falseSince >= clrNs) {
                        st.active = false;
                        st.resetTimers();
                    }
                } else {
                    st.falseSince = null;
                }
            }
            attributes.put(alarmKey, Variant.valueOf(st.active));
        }

        // AL-ПРИОРИТЕТ: HH подавляет H, LL подавляет L (по АКТИВНОМУ состоянию,
        // не по факту включения галочки — иначе полоса между уставками мертва).
        suppressJunior(attributes, enabled,
                TagAttributesConfig.LEVEL_HH, TagAttributesConfig.LEVEL_H, HIGH_ALARM);
        suppressJunior(attributes, enabled,
                TagAttributesConfig.LEVEL_LL, TagAttributesConfig.LEVEL_L, LOW_ALARM);

        addAttributes(attributes);
        return null;
    }
    /**
     * Приоритет с подавлением: пока старший уровень пары АКТИВЕН,
     * младший не публикуется (атрибут = false).
     *
     * <p>Внутреннее состояние младшего не сбрасывается: после снятия старшего
     * он возвращается сразу, без повторной выдержки activeDelay — провала
     * в индикации между полосами нет.
     *
     * <p>Подавление только внутри пары (HH↔H, LL↔L). Верхняя и нижняя ветви
     * независимы: при некорректно пересекающихся уставках обе могут быть активны.
     */
    private void suppressJunior(Map<String, Variant> attributes, Set<String> enabled,
                                String senior, String junior, String juniorAlarmKey) {
        if (!enabled.contains(senior) || !enabled.contains(junior)) return;
        LevelState s = states.get(senior);
        if (s != null && s.active) {
            attributes.put(juniorAlarmKey, Variant.valueOf(false));
        }
    }
    /** Deadband в единицах значения: ABSOLUTE или % от EURange (подсказка). */
    private double deadbandOf(String level) {
        TagAttributesConfig.LevelTuning t = cfg.tuningOf(level);
        if (!t.deadbandOn()) return 0;
        if ("PERCENT_OF_EU_RANGE".equals(t.mode())) {
            Double range = cfg.euRange();
            return range != null ? range * t.deadband() / 100.0 : 0;
        }
        return t.deadband();
    }

    private static String alarmKey(String level) {
        return switch (level) {
            case TagAttributesConfig.LEVEL_HH -> HIGHHIGH_ALARM;
            case TagAttributesConfig.LEVEL_H  -> HIGH_ALARM;
            case TagAttributesConfig.LEVEL_LL -> LOWLOW_ALARM;
            default -> LOW_ALARM;
        };
    }
    private static String errorKey(String level) {
        return switch (level) {
            case TagAttributesConfig.LEVEL_HH -> HIGHHIGH_ERROR;
            case TagAttributesConfig.LEVEL_H  -> HIGH_ERROR;
            case TagAttributesConfig.LEVEL_LL -> LOWLOW_ERROR;
            default -> LOW_ERROR;
        };
    }

    /** Легаси-путь (cfg == null): простое сравнение без гистерезиса. */
    private void legacyEvaluate(Variant value, Map<String, Variant> attributes) {
        try {
            if (!highLevel.getValue().isNull() && !value.isNull() && highActive.getSafeValue(false))
                attributes.put(HIGH_ALARM, Variant.valueOf(value.asDouble() >= highLevel.getValue().asDouble()));
        } catch (Throwable e) { attributes.put(HIGH_ERROR, Variant.valueOf(e.getMessage())); }
        try {
            if (!lowLevel.getValue().isNull() && !value.isNull() && lowActive.getSafeValue(false))
                attributes.put(LOW_ALARM, Variant.valueOf(value.asDouble() <= lowLevel.getValue().asDouble()));
        } catch (Throwable e) { attributes.put(LOW_ERROR, Variant.valueOf(e.getMessage())); }
        try {
            if (!highHighLevel.getValue().isNull() && !value.isNull() && highHighActive.getSafeValue(false))
                attributes.put(HIGHHIGH_ALARM, Variant.valueOf(value.asDouble() >= highHighLevel.getValue().asDouble()));
        } catch (Throwable e) { attributes.put(HIGHHIGH_ERROR, Variant.valueOf(e.getMessage())); }
        try {
            if (!lowLowLevel.getValue().isNull() && !value.isNull() && lowLowActive.getSafeValue(false))
                attributes.put(LOWLOW_ALARM, Variant.valueOf(value.asDouble() <= lowLowLevel.getValue().asDouble()));
        } catch (Throwable e) { attributes.put(LOWLOW_ERROR, Variant.valueOf(e.getMessage())); }
    }
}