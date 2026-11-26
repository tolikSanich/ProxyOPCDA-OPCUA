package com.opcproxy.opcda;

import com.opcproxy.persistence.enums.DataType;

import java.util.Calendar;
import java.util.Date;

/**
 * Канонический маппинг типов OPC DA → DataType шлюза.
 *
 * <p>Источник истины — VARTYPE из OPC DA Custom Interface Specification
 * (VT_*). Определение типа по классу живого значения — только fallback:
 * он даёт ошибки на серверах, где значение приходит уже развёрнутым
 * (Matrikon: Boolean как DOUBLE, Time как число millis, UInt8 как String).
 *
 * <p>В {@code DataType} нет 64-битного целого, поэтому VT_I8 / VT_UI8
 * отображаются в DOUBLE — это осознанное расширение, а не потеря типа.
 * Массивы (VT_ARRAY) не поддерживаются подпиской и возвращают null.
 */
public final class DaTypeMapper {

    // VARTYPE (OPC DA / COM)
    public static final int VT_EMPTY = 0;
    public static final int VT_NULL = 1;
    public static final int VT_I2 = 2;
    public static final int VT_I4 = 3;
    public static final int VT_R4 = 4;
    public static final int VT_R8 = 5;
    public static final int VT_CY = 6;
    public static final int VT_DATE = 7;
    public static final int VT_BSTR = 8;
    public static final int VT_DISPATCH = 9;
    public static final int VT_ERROR = 10;
    public static final int VT_BOOL = 11;
    public static final int VT_VARIANT = 12;
    public static final int VT_UNKNOWN = 13;
    public static final int VT_DECIMAL = 14;
    public static final int VT_I1 = 16;
    public static final int VT_UI1 = 17;
    public static final int VT_UI2 = 18;
    public static final int VT_UI4 = 19;
    public static final int VT_I8 = 20;
    public static final int VT_UI8 = 21;
    public static final int VT_INT = 22;
    public static final int VT_UINT = 23;

    public static final int VT_ARRAY = 0x2000;
    public static final int VT_BYREF = 0x4000;
    public static final int VT_TYPEMASK = 0x0FFF;

    private DaTypeMapper() {}

    /**
     * VT_* → DataType. null = тип не поддерживается / не определён
     * (массив, dispatch, error, empty). Вызывающий обязан НЕ подставлять
     * STRING вместо null — именно это ломало типы на стенде.
     */
    public static DataType fromVariantType(int rawVt) {
        if ((rawVt & VT_ARRAY) != 0) return null;   // массивы подпиской не берём
        int vt = rawVt & VT_TYPEMASK;
        return switch (vt) {
            case VT_BOOL -> DataType.BOOLEAN;
            case VT_BSTR -> DataType.STRING;
            case VT_DATE -> DataType.DATETIME;
            case VT_I1 -> DataType.SBYTE;
            case VT_UI1 -> DataType.BYTE;
            case VT_I2 -> DataType.INT16;
            case VT_UI2 -> DataType.UINT16;
            case VT_I4, VT_INT -> DataType.INT32;
            case VT_UI4, VT_UINT -> DataType.UINT32;
            case VT_R4 -> DataType.FLOAT;
            case VT_R8, VT_CY, VT_DECIMAL, VT_I8, VT_UI8 -> DataType.DOUBLE;
            default -> null;
        };
    }

    /**
     * Fallback: класс уже развёрнутого значения → DataType.
     * Использовать ТОЛЬКО когда CanonicalDataType недоступен.
     */
    public static DataType fromLiveValue(Object v) {
        if (v == null) return null;
        if (v instanceof Boolean) return DataType.BOOLEAN;
        if (v instanceof Byte) return DataType.BYTE;
        if (v instanceof Short) return DataType.INT16;
        if (v instanceof Integer) return DataType.INT32;
        if (v instanceof Long) return DataType.DOUBLE;      // 64-бит в enum нет
        if (v instanceof Float) return DataType.FLOAT;
        if (v instanceof Double) return DataType.DOUBLE;
        if (v instanceof java.math.BigDecimal || v instanceof java.math.BigInteger) return DataType.DOUBLE;
        if (v instanceof String) return DataType.STRING;
        if (v instanceof Date || v instanceof Calendar
                || v instanceof java.time.Instant
                || v instanceof java.time.LocalDateTime
                || v instanceof org.eclipse.milo.opcua.stack.core.types.builtin.DateTime) {
            return DataType.DATETIME;
        }
        if (v.getClass().isArray()) return null;
        return null;
    }

    /**
     * Совместимость объявленного типа с фактическим живым значением.
     * Числовые расширения (BYTE→INT32, FLOAT→DOUBLE) считаются нормой;
     * DATETIME допускает число millis — его нормализует DaValueNormalizer.
     */
    public static boolean compatible(DataType declared, Object live) {
        if (declared == null || live == null) return true;   // нечего сравнивать
        DataType actual = fromLiveValue(live);
        if (actual == null) return true;                      // массив/неизвестно — не судим
        if (declared == actual) return true;

        if (numeric(declared) && numeric(actual)) return true;

        if (declared == DataType.DATETIME) {
            // Long/Double millis, ISO-строка — нормализуется в Instant
            return live instanceof Number || live instanceof String || actual == DataType.DATETIME;
        }
        if (declared == DataType.BOOLEAN && numeric(actual)) return true; // 0/-1 от legacy-серверов
        return false;
    }

    public static boolean numeric(DataType t) {
        if (t == null) return false;
        return switch (t) {
            case BYTE, SBYTE, INT16, UINT16, INT32, UINT32, FLOAT, DOUBLE -> true;
            default -> false;
        };
    }
}