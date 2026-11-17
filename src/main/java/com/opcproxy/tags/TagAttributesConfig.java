package com.opcproxy.tags;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.Map;

/**
 * Конфигурация chain-attributes тега + цвета алармов + мастер-переключатель.
 *
 * <p>Ключи JSON: highPreset/highActive, lowPreset/lowActive,
 * highHighPreset/highHighActive, lowLowPreset/lowLowActive,
 * scaleFactor, alarmOnScaledValue, highColor, lowColor, normalColor,
 * alarmEnabled.
 *
 * <p><b>alarmEnabled</b> — мастер-галочка «Включить аларм»:
 * true  → колокольчик виден в таблице всегда (цвет нормы / цвет уставки);
 * false → уставки сохранены, но не вычисляются и колокольчик скрыт.
 * null (легаси-JSON без ключа) → считается включённым, если заданы уставки.
 *
 * <p>Совместимость: 10- и 13-аргументные конструкторы сохранены —
 * все существующие вызовы (AutoImportDialog, старые TagDialog) компилируются.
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
        Boolean alarmEnabled
) {
    public static final String DEFAULT_HIGH_COLOR   = "#e53935";
    public static final String DEFAULT_LOW_COLOR    = "#1e88e5";
    public static final String DEFAULT_NORMAL_COLOR = "#43a047";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static final TagAttributesConfig EMPTY = new TagAttributesConfig(
            null, null, null, null, null, null, null, null, null, null,
            null, null, null, null);

    /** Совместимость: старые 10-аргументные вызовы. */
    public TagAttributesConfig(Double highPreset, Boolean highActive,
                               Double lowPreset, Boolean lowActive,
                               Double highHighPreset, Boolean highHighActive,
                               Double lowLowPreset, Boolean lowLowActive,
                               Double scaleFactor, Boolean alarmOnScaledValue) {
        this(highPreset, highActive, lowPreset, lowActive,
                highHighPreset, highHighActive, lowLowPreset, lowLowActive,
                scaleFactor, alarmOnScaledValue, null, null, null, null);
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
                scaleFactor, alarmOnScaledValue, highColor, lowColor, normalColor, null);
    }

    public static TagAttributesConfig parse(String json) {
        if (json == null || json.isBlank()) return EMPTY;
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> raw = MAPPER.readValue(json, Map.class);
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
                    getBoolean(raw, "alarmEnabled"));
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
                && alarmEnabled == null;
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

    /** true/null = Scale → LevelAlarm (default, EU). */
    public boolean effectiveAlarmOnScaledValue() {
        return alarmOnScaledValue == null || alarmOnScaledValue;
    }

    public String effectiveHighColor()   { return highColor   != null ? highColor   : DEFAULT_HIGH_COLOR; }
    public String effectiveLowColor()    { return lowColor    != null ? lowColor    : DEFAULT_LOW_COLOR; }
    public String effectiveNormalColor() { return normalColor != null ? normalColor : DEFAULT_NORMAL_COLOR; }
    public String effectiveHighHighColor() { return effectiveHighColor(); }
    public String effectiveLowLowColor()   { return effectiveLowColor(); }

    private static Double getDouble(Map<String, Object> m, String k) {
        Object v = m.get(k);
        if (v instanceof Number n) return n.doubleValue();
        if (v instanceof String s) try { return Double.parseDouble(s); } catch (Exception ignore) {}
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

    private static void putIfNotNull(Map<String, Object> m, String k, Object v) {
        if (v != null) m.put(k, v);
    }
}