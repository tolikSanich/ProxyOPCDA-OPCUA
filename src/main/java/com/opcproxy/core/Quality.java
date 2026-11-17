package com.opcproxy.core;

import java.util.HashMap;
import java.util.Map;

/**
 * Качество значения тега (патч P-D, ТЗ §5.3).
 *
 * <p>Заменяет разбросанные {@code quality.startsWith("Good")} / {@code startsWith("Bad")}
 * по потребителям (UI, REST, MQTT, UA, CALC) единым enum. Риск опечаток
 * в подкодах устранён: {@code Bad_NotConected} больше не пройдёт как Bad*.
 *
 * <p><b>Совместимость.</b> {@link #of(String)} для неизвестного подкода возвращает
 * {@link #UNKNOWN} (уровень {@link Level#BAD}) — «safe default»: неизвестное
 * качество трактуется как плохое. Это **bugfix** относительно старого
 * {@code startsWith}-поведения: например, {@code DashboardService.getTagStats}
 * раньше не учитывал {@code Unknown} ни в Good, ни в Bad — теперь учитывает в Bad.
 *
 * <p><b>MQTT-совместимость.</b> {@link #baseLabel()} возвращает ровно
 * {@code "Good" / "Uncertain" / "Bad"} — идентично {@code OpcDaValues.baseQuality}
 * (который остаётся для обратной совместимости).
 *
 * @see com.opcproxy.tags.TagValueSnapshot#qualityLevel()
 * @see com.opcproxy.core.SubscriptionState
 */
public enum Quality {

    // ============== GOOD ==============

    GOOD(Level.GOOD, "Good"),
    GOOD_LOCAL_OVERRIDE(Level.GOOD, "Good_LocalOverride"),

    // ============== UNCERTAIN ==============

    UNCERTAIN(Level.UNCERTAIN, "Uncertain"),
    UNCERTAIN_LAST_USABLE_VALUE(Level.UNCERTAIN, "Uncertain_LastUsableValue"),
    UNCERTAIN_SENSOR_CAL(Level.UNCERTAIN, "Uncertain_SensorCal"),
    UNCERTAIN_EGU_EXCEEDED(Level.UNCERTAIN, "Uncertain_EGUExceeded"),
    UNCERTAIN_SUBNORMAL(Level.UNCERTAIN, "Uncertain_Subnormal"),
    UNCERTAIN_SUBSTITUTED(Level.UNCERTAIN, "Uncertain_Substituted"),
    UNCERTAIN_DEPENDENCY_UNCERTAIN(Level.UNCERTAIN, "Uncertain_DependencyUncertain"),

    // ============== BAD (OPC DA 2.05a подкоды) ==============

    BAD(Level.BAD, "Bad"),
    BAD_CONFIG_ERROR(Level.BAD, "Bad_ConfigError"),
    BAD_NOT_CONNECTED(Level.BAD, "Bad_NotConnected"),
    BAD_DEVICE_FAILURE(Level.BAD, "Bad_DeviceFailure"),
    BAD_SENSOR_FAILURE(Level.BAD, "Bad_SensorFailure"),
    BAD_LAST_KNOWN(Level.BAD, "Bad_LastKnown"),
    BAD_COMM_FAILURE(Level.BAD, "Bad_CommFailure"),
    BAD_OUT_OF_SERVICE(Level.BAD, "Bad_OutOfService"),
    BAD_WAITING_FOR_INITIAL_DATA(Level.BAD, "Bad_WaitingForInitialData"),

    // ============== BAD (gateway-специфичные) ==============

    BAD_DISABLED(Level.BAD, "Bad_Disabled"),
    BAD_NOT_FOUND(Level.BAD, "Bad_NotFound"),
    BAD_CONFIGURATION(Level.BAD, "Bad_Configuration"),
    BAD_DEPENDENCY_BAD(Level.BAD, "Bad_DependencyBad"),
    BAD_DEPENDENCY_UNAVAILABLE(Level.BAD, "Bad_DependencyUnavailable"),
    BAD_CALCULATION_ERROR(Level.BAD, "Bad_CalculationError"),
    BAD_TYPE_MISMATCH(Level.BAD, "Bad_TypeMismatch"),
    BAD_COMMUNICATION_FAILURE(Level.BAD, "Bad_CommunicationFailure"),
    BAD_DATA_LOST(Level.BAD, "Bad_DataLost"),

    // ============== UNKNOWN ==============

    /** Неизвестное качество. Уровень — {@link Level#BAD} (safe default). */
    UNKNOWN(Level.BAD, "Unknown");

    // ============== Level ==============

    /**
     * Уровень качества — для агрегации/цвета/UA StatusCode.
     * {@code UNKNOWN} качества имеют {@link #BAD} — «неизвестно = плохо».
     */
    public enum Level {
        GOOD("Good"),
        UNCERTAIN("Uncertain"),
        BAD("Bad");

        private final String label;

        Level(String label) {
            this.label = label;
        }

        /** Строковый label для MQTT/REST back-compat: "Good"/"Uncertain"/"Bad". */
        public String label() {
            return label;
        }
    }

    // ============== Поля ==============

    private final Level level;
    private final String code;

    private static final Map<String, Quality> BY_CODE;

    static {
        Map<String, Quality> m = new HashMap<>(values().length * 2);
        for (Quality q : values()) m.put(q.code, q);
        BY_CODE = Map.copyOf(m);
    }

    Quality(Level level, String code) {
        this.level = level;
        this.code = code;
    }

    public Level level() {
        return level;
    }

    /** Строковый подкод: {@code "Good"}, {@code "Bad_NotConnected"}, ... */
    public String code() {
        return code;
    }

    // ============== Парсинг ==============

    /**
     * Из строки подкода. Точное совпадение, иначе — по префиксу
     * ({@code Bad_*} → {@link #BAD}, {@code Good_*} → {@link #GOOD},
     * {@code Uncertain_*} → {@link #UNCERTAIN}). Неизвестное/`null` → {@link #UNKNOWN}.
     *
     * <p>Fallback по префиксу сохраняет совместимость с OPC DA-серверами,
     * которые могут присылать подкоды, отсутствующие в enum.
     */
    public static Quality of(String quality) {
        if (quality == null || quality.isBlank()) return UNKNOWN;
        Quality exact = BY_CODE.get(quality);
        if (exact != null) return exact;
        if (quality.startsWith("Bad_")) return BAD;
        if (quality.startsWith("Good_")) return GOOD;
        if (quality.startsWith("Uncertain_")) return UNCERTAIN;
        return UNKNOWN;
    }

    // ============== Хелперы ==============

    public boolean isGood()      { return level == Level.GOOD; }
    public boolean isUncertain() { return level == Level.UNCERTAIN; }
    public boolean isBad()       { return level == Level.BAD; }

    public boolean isDisabled()     { return this == BAD_DISABLED; }
    public boolean isNotFound()     { return this == BAD_NOT_FOUND; }
    public boolean isNotConnected() { return this == BAD_NOT_CONNECTED; }

    /** MQTT/REST back-compat: "Good"/"Uncertain"/"Bad". */
    public String baseLabel() {
        return level.label();
    }
}