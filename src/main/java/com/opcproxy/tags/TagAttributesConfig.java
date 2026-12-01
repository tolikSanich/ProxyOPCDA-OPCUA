package com.opcproxy.tags;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Конфигурация chain-attributes тега + цвета алармов + мастер-переключатель.
 *
 * <p>Пункт 3 мини-ТЗ: четыре уровня HH/HIGH/LOW/LL. Взаимоисключение внутри
 * пары (HH↔H, LL↔L) и приоритет HH над H / LL над L резолвятся здесь
 * ({@link #enabledLevels()}) и в UI. EURange ({@code euHigh/euLow}) — только
 * подсказка для PERCENT_OF_EU_RANGE и предзаполнения полей; сам по себе
 * НЕ включает технологические аварии.
 *
 * <p>Per-level настройки (deadband/задержки/цвет) живут во вложенном
 * {@code tuning}-объекте JSON — старые плоские ключи (highPreset/highActive/…)
 * сохранены для совместимости с AlarmEventRecorder/графиками.
 */
public record TagAttributesConfig(
        Double highPreset,       Boolean highActive,
        Double lowPreset,        Boolean lowActive,
        Double highHighPreset,   Boolean highHighActive,
        Double lowLowPreset,     Boolean lowLowActive,
        Double scaleFactor,
        Boolean alarmOnScaledValue,
        String highColor,
        String lowColor,
        String normalColor,
        Boolean alarmEnabled,
        Double euHigh,
        Double euLow,
        Map<String, LevelTuning> tuning
) {
    public static final String DEFAULT_HIGHHIGH_COLOR = "#e53935"; // красный
    public static final String DEFAULT_HIGH_COLOR     = "#fdd835"; // жёлтый
    public static final String DEFAULT_LOWLOW_COLOR   = "#0d47a1"; // синий
    public static final String DEFAULT_LOW_COLOR      = "#29b6f6"; // голубой
    public static final String DEFAULT_NORMAL_COLOR   = "#43a047";

    public static final String LEVEL_HH = "HH";
    public static final String LEVEL_H  = "HIGH";
    public static final String LEVEL_L  = "LOW";
    public static final String LEVEL_LL = "LL";
    public static final List<String> LEVELS = List.of(LEVEL_HH, LEVEL_H, LEVEL_L, LEVEL_LL);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static final TagAttributesConfig EMPTY = new TagAttributesConfig(
            null, null, null, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null);

    /** Per-level настройки п.3.1/п.3.4. */
    public record LevelTuning(
            Boolean deadbandEnabled,
            Double deadband,
            String deadbandMode,      // ABSOLUTE | PERCENT_OF_EU_RANGE
            Boolean delaysEnabled,
            Integer activeDelayMs,
            Integer clearDelayMs,
            String color
    ) {
        public static final LevelTuning DEFAULT =
                new LevelTuning(false, null, "ABSOLUTE", false, 0, 0, null);

        public boolean deadbandOn() {
            return Boolean.TRUE.equals(deadbandEnabled) && deadband != null && deadband > 0;
        }
        public boolean delaysOn() { return Boolean.TRUE.equals(delaysEnabled); }
        public int activeDelay() {
            return delaysOn() && activeDelayMs != null ? Math.max(0, activeDelayMs) : 0;
        }
        public int clearDelay() {
            return delaysOn() && clearDelayMs != null ? Math.max(0, clearDelayMs) : 0;
        }
        public String mode() {
            return "PERCENT_OF_EU_RANGE".equals(deadbandMode) ? "PERCENT_OF_EU_RANGE" : "ABSOLUTE";
        }
    }

    /** Совместимость: старые 10-аргументные вызовы. */
    public TagAttributesConfig(Double highPreset, Boolean highActive,
                               Double lowPreset, Boolean lowActive,
                               Double highHighPreset, Boolean highHighActive,
                               Double lowLowPreset, Boolean lowLowActive,
                               Double scaleFactor, Boolean alarmOnScaledValue) {
        this(highPreset, highActive, lowPreset, lowActive,
                highHighPreset, highHighActive, lowLowPreset, lowLowActive,
                scaleFactor, alarmOnScaledValue, null, null, null, null, null, null, null);
    }

    /** Совместимость: 13-аргументные вызовы (с цветами, без мастер-галочки). */
    public TagAttributesConfig(Double highPreset, Boolean highActive,
                               Double lowPreset, Boolean lowActive,
                               Double highHighPreset, Boolean highHighActive,
                               Double lowLowPreset, Boolean lowLowActive,
                               Double scaleFactor, Boolean alarmOnScaledValue,
                               String highColor, String lowColor, String normalColor) {
        this(highPreset, highActive, lowPreset, lowActive,
                highHighPreset, highHighActive, lowLowPreset, lowLowActive,
                scaleFactor, alarmOnScaledValue, highColor, lowColor, normalColor, null,
                null, null, null);
    }

    /** Совместимость: 14-аргументные вызовы (с мастер-галочкой). */
    public TagAttributesConfig(Double highPreset, Boolean highActive,
                               Double lowPreset, Boolean lowActive,
                               Double highHighPreset, Boolean highHighActive,
                               Double lowLowPreset, Boolean lowLowActive,
                               Double scaleFactor, Boolean alarmOnScaledValue,
                               String highColor, String lowColor, String normalColor,
                               Boolean alarmEnabled) {
        this(highPreset, highActive, lowPreset, lowActive,
                highHighPreset, highHighActive, lowLowPreset, lowLowActive,
                scaleFactor, alarmOnScaledValue, highColor, lowColor, normalColor, alarmEnabled,
                null, null, null);
    }

    public TagAttributesConfig withTuning(Map<String, LevelTuning> t) {
        return new TagAttributesConfig(highPreset, highActive, lowPreset, lowActive,
                highHighPreset, highHighActive, lowLowPreset, lowLowActive,
                scaleFactor, alarmOnScaledValue, highColor, lowColor, normalColor, alarmEnabled,
                euHigh, euLow, t);
    }

    public TagAttributesConfig withEuRange(Double h, Double l) {
        return new TagAttributesConfig(highPreset, highActive, lowPreset, lowActive,
                highHighPreset, highHighActive, lowLowPreset, lowLowActive,
                scaleFactor, alarmOnScaledValue, highColor, lowColor, normalColor, alarmEnabled,
                h, l, tuning);
    }

    public static TagAttributesConfig parse(String json) {
        if (json == null || json.isBlank()) return EMPTY;
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> raw = MAPPER.readValue(json, Map.class);
            Map<String, LevelTuning> tun = null;
            if (raw.get("tuning") instanceof Map<?, ?> tm) {
                tun = new LinkedHashMap<>();
                for (String lvl : LEVELS) {
                    if (tm.get(lvl) instanceof Map<?, ?> lm) {
                        Map<String, Object> m = cast(lm);
                        tun.put(lvl, new LevelTuning(
                                getBoolean(m, "deadbandEnabled"),
                                getDouble(m, "deadband"),
                                getStringRaw(m, "deadbandMode"),
                                getBoolean(m, "delaysEnabled"),
                                getInteger(m, "activeDelayMs"),
                                getInteger(m, "clearDelayMs"),
                                getString(m, "color")));
                    }
                }
                if (tun.isEmpty()) tun = null;
            }
            return new TagAttributesConfig(
                    getDouble(raw, "highPreset"),     getBoolean(raw, "highActive"),
                    getDouble(raw, "lowPreset"),      getBoolean(raw, "lowActive"),
                    getDouble(raw, "highHighPreset"), getBoolean(raw, "highHighActive"),
                    getDouble(raw, "lowLowPreset"),   getBoolean(raw, "lowLowActive"),
                    getDouble(raw, "scaleFactor"),
                    getBoolean(raw, "alarmOnScaledValue"),
                    getString(raw, "highColor"),
                    getString(raw, "lowColor"),
                    getString(raw, "normalColor"),
                    getBoolean(raw, "alarmEnabled"),
                    getDouble(raw, "euHigh"),
                    getDouble(raw, "euLow"),
                    tun);
        } catch (Exception e) {
            return EMPTY;
        }
    }

    public String toJson() {
        if (isEmpty()) return null;
        try {
            Map<String, Object> m = new HashMap<>();
            putIfNotNull(m, "highPreset", highPreset);
            putIfNotNull(m, "highActive", highActive);
            putIfNotNull(m, "lowPreset", lowPreset);
            putIfNotNull(m, "lowActive", lowActive);
            putIfNotNull(m, "highHighPreset", highHighPreset);
            putIfNotNull(m, "highHighActive", highHighActive);
            putIfNotNull(m, "lowLowPreset", lowLowPreset);
            putIfNotNull(m, "lowLowActive", lowLowActive);
            putIfNotNull(m, "scaleFactor", scaleFactor);
            putIfNotNull(m, "alarmOnScaledValue", alarmOnScaledValue);
            putIfNotNull(m, "highColor", highColor);
            putIfNotNull(m, "lowColor", lowColor);
            putIfNotNull(m, "normalColor", normalColor);
            putIfNotNull(m, "alarmEnabled", alarmEnabled);
            putIfNotNull(m, "euHigh", euHigh);
            putIfNotNull(m, "euLow", euLow);
            if (tuning != null && !tuning.isEmpty()) {
                Map<String, Object> tm = new LinkedHashMap<>();
                tuning.forEach((k, v) -> {
                    if (v == null) return;
                    Map<String, Object> lm = new LinkedHashMap<>();
                    putIfNotNull(lm, "deadbandEnabled", v.deadbandEnabled());
                    putIfNotNull(lm, "deadband", v.deadband());
                    putIfNotNull(lm, "deadbandMode", v.deadbandMode());
                    putIfNotNull(lm, "delaysEnabled", v.delaysEnabled());
                    putIfNotNull(lm, "activeDelayMs", v.activeDelayMs());
                    putIfNotNull(lm, "clearDelayMs", v.clearDelayMs());
                    putIfNotNull(lm, "color", v.color());
                    tm.put(k, lm);
                });
                m.put("tuning", tm);
            }
            return MAPPER.writeValueAsString(m);
        } catch (Exception e) {
            return null;
        }
    }

    public boolean isEmpty() {
        return highPreset == null && highActive == null
                && lowPreset == null && lowActive == null
                && highHighPreset == null && highHighActive == null
                && lowLowPreset == null && lowLowActive == null
                && scaleFactor == null && alarmOnScaledValue == null
                && highColor == null && lowColor == null && normalColor == null
                && alarmEnabled == null && euHigh == null && euLow == null
                && (tuning == null || tuning.isEmpty());
    }

    public boolean hasLevelAlarm() {
        return highPreset != null || highActive != null
                || lowPreset != null || lowActive != null
                || highHighPreset != null || highHighActive != null
                || lowLowPreset != null || lowLowActive != null;
    }

    /** Мастер-галочка: null (легаси) → включено, если есть уставки. */
    public boolean effectiveAlarmEnabled() {
        return alarmEnabled != null ? alarmEnabled : hasLevelAlarm();
    }

    public boolean hasScale() { return scaleFactor != null; }
    public boolean hasBothAlarmAndScale() { return hasLevelAlarm() && hasScale(); }
    public boolean effectiveAlarmOnScaledValue() {
        return alarmOnScaledValue == null || alarmOnScaledValue;
    }

    /** Сырой флаг «уровень включён» (без резолва приоритета). */
    public boolean levelActiveRaw(String level) {
        return switch (level) {
            case LEVEL_HH -> Boolean.TRUE.equals(highHighActive);
            case LEVEL_H  -> Boolean.TRUE.equals(highActive);
            case LEVEL_LL -> Boolean.TRUE.equals(lowLowActive);
            case LEVEL_L  -> Boolean.TRUE.equals(lowActive);
            default -> false;
        };
    }

    public Double presetOf(String level) {
        return switch (level) {
            case LEVEL_HH -> highHighPreset;
            case LEVEL_H  -> highPreset;
            case LEVEL_LL -> lowLowPreset;
            case LEVEL_L  -> lowPreset;
            default -> null;
        };
    }

    /**
     * Все включённые уровни (мастер-галочка + raw-флаг уровня).
     * HH и H, LL и L могут быть включены ОДНОВРЕМЕННО — каждый считается
     * независимо. Приоритет (HH>H, LL>L) применяется на стороне индикации
     * (MasterDetailView.alarmBellColor), а не здесь.
     */
    public Set<String> enabledLevels() {
        Set<String> out = new LinkedHashSet<>();
        if (!effectiveAlarmEnabled()) return out;
        for (String lvl : LEVELS) {
            if (levelActiveRaw(lvl)) out.add(lvl);
        }
        return out;
    }

    public LevelTuning tuningOf(String level) {
        if (tuning == null) return LevelTuning.DEFAULT;
        LevelTuning t = tuning.get(level);
        return t != null ? t : LevelTuning.DEFAULT;
    }

    /** EURange как подсказка (для PERCENT_OF_EU_RANGE); null если не задан. */
    public Double euRange() {
        return euHigh != null && euLow != null ? euHigh - euLow : null;
    }

    public String effectiveLevelColor(String level) {
        LevelTuning t = tuningOf(level);
        if (t.color() != null && t.color().matches("#[0-9a-fA-F]{6}")) {
            return t.color().toLowerCase();
        }
        return switch (level) {
            case LEVEL_HH -> DEFAULT_HIGHHIGH_COLOR;
            case LEVEL_H  -> DEFAULT_HIGH_COLOR;
            case LEVEL_LL -> DEFAULT_LOWLOW_COLOR;
            default -> DEFAULT_LOW_COLOR;
        };
    }

    public String effectiveHighHighColor() { return effectiveLevelColor(LEVEL_HH); }
    public String effectiveHighColor()     { return effectiveLevelColor(LEVEL_H); }
    public String effectiveLowLowColor()   { return effectiveLevelColor(LEVEL_LL); }
    public String effectiveLowColor()      { return effectiveLevelColor(LEVEL_L); }
    public String effectiveNormalColor()   { return normalColor != null ? normalColor : DEFAULT_NORMAL_COLOR; }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Map<?, ?> m) { return (Map<String, Object>) m; }

    private static Double getDouble(Map<String, Object> m, String k) {
        Object v = m.get(k);
        if (v instanceof Number n) return n.doubleValue();
        if (v instanceof String s) try { return Double.parseDouble(s); } catch (Exception ignore) {}
        return null;
    }
    private static Integer getInteger(Map<String, Object> m, String k) {
        Object v = m.get(k);
        if (v instanceof Number n) return n.intValue();
        if (v instanceof String s) try { return Integer.parseInt(s.trim()); } catch (Exception ignore) {}
        return null;
    }
    private static Boolean getBoolean(Map<String, Object> m, String k) {
        Object v = m.get(k);
        if (v instanceof Boolean b) return b;
        if (v instanceof String s) return Boolean.parseBoolean(s);
        return null;
    }
    private static String getString(Map<String, Object> m, String k) {
        Object v = m.get(k);
        if (v instanceof String s && s.matches("#[0-9a-fA-F]{6}")) return s.toLowerCase();
        return null;
    }
    private static String getStringRaw(Map<String, Object> m, String k) {
        Object v = m.get(k);
        return v instanceof String s && !s.isBlank() ? s : null;
    }
    private static void putIfNotNull(Map<String, Object> m, String k, Object v) {
        if (v != null) m.put(k, v);
    }
}