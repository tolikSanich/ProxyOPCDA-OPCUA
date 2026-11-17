package com.opcproxy.core;

import java.io.Serializable;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Calendar;
import java.util.Date;

/**
 * Аналог org.openscada.core.Variant (OpenSCADA, LGPLv3) с расширениями под наш проект.
 *
 * Назначение: единый контейнер «живого» значения тега. Приходит на смену
 * Object в TagValue / TagValueSnapshot (этап 4) и используется в CALC
 * (заменяет parseLiteral/coerce в CalcEngineService) и в chain-item'ах (этап 8).
 *
 * Кросс-типовое равенство:
 *   1 == 1.0 == 1L == "1"   (числа сравниваются как double; строки парсятся)
 *   true == 1 == "true"      (boolean через asBoolean)
 *
 * ВАЖНО: hashCode type-specific (как в оригинале). НЕ используйте Variant
 * как ключ HashMap/HashSet в кросс-типовых наборах. Для сортировки —
 * VariantComparator / compareTo (кросс-типовой).
 *
 * Даты: Date / Calendar / Instant конвертируются в Long (epoch ms).
 * Для получения обратно — asInstant() / asInstant(default).
 */
public final class Variant implements Serializable, Comparable<Variant> {

    private static final long serialVersionUID = 1L;

    public static final Variant NULL  = new Variant((Serializable) null);
    public static final Variant TRUE  = new Variant(Boolean.TRUE);
    public static final Variant FALSE = new Variant(Boolean.FALSE);

    private static final int PRE_SIZE = 256;
    private static final Variant[] PRE_INT  = new Variant[PRE_SIZE];
    private static final Variant[] PRE_LONG = new Variant[PRE_SIZE];

    static {
        for (int i = 0; i < PRE_SIZE; i++) {
            PRE_INT[i]  = new Variant(i);
            PRE_LONG[i] = new Variant((long) i);
        }
    }

    private static final VariantComparator COMPARATOR = new VariantComparator();

    private final Serializable value;

    private Variant(final Serializable value) {
        this.value = value;
    }

    // =================== Фабрики ===================

    public static Variant valueOf(final long v) {
        if (v >= 0 && v < PRE_SIZE) {
            return PRE_LONG[(int) v];
        }
        return new Variant(v);
    }

    public static Variant valueOf(final int v) {
        if (v >= 0 && v < PRE_SIZE) {
            return PRE_INT[v];
        }
        return new Variant(v);
    }

    public static Variant valueOf(final double v) {
        return new Variant(v);
    }

    public static Variant valueOf(final boolean v) {
        return v ? TRUE : FALSE;
    }

    public static Variant valueOf(final Instant v) {
        return v == null ? NULL : new Variant(v.toEpochMilli());
    }

    public static Variant valueOf(final Date v) {
        return v == null ? NULL : new Variant(v.getTime());
    }

    public static Variant valueOf(final Calendar v) {
        return v == null ? NULL : new Variant(v.getTimeInMillis());
    }

    public static Variant valueOf(final Object v) {
        if (v == null) {
            return NULL;
        }
        if (v instanceof Variant) {
            return (Variant) v;
        }
        return new Variant(resolveValue(v));
    }

    private static Serializable resolveValue(final Object v) {
        if (v == null)                    return null;
        if (v instanceof Boolean)         return (Boolean) v;
        if (v instanceof Long)            return (Long) v;
        if (v instanceof Integer)         return (Integer) v;
        if (v instanceof String)          return (String) v;
        if (v instanceof Double)          return (Double) v;
        if (v instanceof Float)           return ((Float) v).doubleValue();
        if (v instanceof BigDecimal)      return ((BigDecimal) v).doubleValue();
        if (v instanceof Byte || v instanceof Short) return ((Number) v).intValue();
        if (v instanceof Character)       return v.toString();
        if (v instanceof Date)            return ((Date) v).getTime();
        if (v instanceof Calendar)        return ((Calendar) v).getTimeInMillis();
        if (v instanceof Instant)         return ((Instant) v).toEpochMilli();
        if (v instanceof Number)          return ((Number) v).longValue();
        return v.toString();
    }

    // =================== Проверки типа ===================

    public boolean isNull()    { return value == null; }
    public boolean isBoolean() { return value instanceof Boolean; }
    public boolean isString()  { return value instanceof String; }
    public boolean isDouble()  { return value instanceof Double; }
    public boolean isInteger() { return value instanceof Integer; }
    public boolean isLong()    { return value instanceof Long; }
    public boolean isNumber()  { return value instanceof Number; }

    public VariantType getType() {
        return VariantType.fromJavaObject(value);
    }

    public Serializable getValue() {
        return value;
    }

    // =================== Конвертации ===================

    public String asString() throws NullValueException {
        if (isNull()) {
            throw new NullValueException();
        }
        return value.toString();
    }

    public String asString(final String defaultValue) {
        return isNull() ? defaultValue : value.toString();
    }

    public double asDouble() throws NullValueException, NotConvertableException {
        if (isNull()) {
            throw new NullValueException();
        }
        try {
            if (value instanceof Boolean) return (Boolean) value ? 1.0 : 0.0;
            if (value instanceof Number)  return ((Number) value).doubleValue();
            if (value instanceof String)  return Double.parseDouble((String) value);
        } catch (final NumberFormatException e) {
            throw new NotConvertableException(value);
        }
        throw new NotConvertableException(value);
    }

    public Double asDouble(final Double defaultValue) {
        try {
            return asDouble();
        } catch (final NullValueException | NotConvertableException e) {
            return defaultValue;
        }
    }

    public int asInteger() throws NullValueException, NotConvertableException {
        if (isNull()) {
            throw new NullValueException();
        }
        try {
            if (value instanceof Boolean) return (Boolean) value ? 1 : 0;
            if (value instanceof Number)  return ((Number) value).intValue();
            if (value instanceof String)  return Integer.parseInt((String) value);
        } catch (final NumberFormatException e) {
            throw new NotConvertableException(value);
        }
        throw new NotConvertableException(value);
    }

    public Integer asInteger(final Integer defaultValue) {
        try {
            return asInteger();
        } catch (final NullValueException | NotConvertableException e) {
            return defaultValue;
        }
    }

    public long asLong() throws NullValueException, NotConvertableException {
        if (isNull()) {
            throw new NullValueException();
        }
        try {
            if (value instanceof Boolean) return (Boolean) value ? 1L : 0L;
            if (value instanceof Number)  return ((Number) value).longValue();
            if (value instanceof String)  return Long.parseLong((String) value);
        } catch (final NumberFormatException e) {
            throw new NotConvertableException(value);
        }
        throw new NotConvertableException(value);
    }

    public Long asLong(final Long defaultValue) {
        try {
            return asLong();
        } catch (final NullValueException | NotConvertableException e) {
            return defaultValue;
        }
    }

    public boolean asBoolean() {
        if (value == null)            return false;
        if (value instanceof Boolean) return (Boolean) value;
        if (value instanceof Number)  return ((Number) value).doubleValue() != 0;
        if (value instanceof String) {
            final String s = (String) value;
            if (s.isEmpty()) return false;
            try { return Long.parseLong(s) != 0; } catch (final NumberFormatException ignore) {}
            try { return Double.parseDouble(s) != 0; } catch (final NumberFormatException ignore) {}
            return Boolean.parseBoolean(s);
        }
        return false;
    }

    public Boolean asBoolean(final Boolean defaultValue) {
        return isNull() ? defaultValue : asBoolean();
    }

    /** Дата/время: DATETIME-значения хранятся как Long (epoch ms). */
    public Instant asInstant() throws NullValueException, NotConvertableException {
        return Instant.ofEpochMilli(asLong());
    }

    public Instant asInstant(final Instant defaultValue) {
        try {
            return asInstant();
        } catch (final NullValueException | NotConvertableException e) {
            return defaultValue;
        }
    }

    public Serializable as(final VariantType type, final Serializable defaultValue) {
        if (type == null || type == VariantType.UNKNOWN) {
            return getValue();
        }
        return switch (type) {
            case BOOLEAN -> asBoolean((Boolean) defaultValue);
            case DOUBLE  -> asDouble((Double) defaultValue);
            case INT32   -> asInteger((Integer) defaultValue);
            case INT64   -> asLong((Long) defaultValue);
            case STRING  -> asString((String) defaultValue);
            case NULL    -> null;
            case UNKNOWN -> getValue();
        };
    }

    // =================== Сравнение ===================

    @Override
    public int compareTo(final Variant o) {
        return COMPARATOR.compare(this, o);
    }

    @Override
    public boolean equals(final Object obj) {
        if (obj == this) {
            return true;
        }
        if (!(obj instanceof Variant)) {
            return false;
        }
        final Variant o = (Variant) obj;
        if (value == null || o.value == null) {
            return value == o.value;
        }
        if (isString() || o.isString()) {
            return compareAsStrings(o);
        }
        if (isBoolean() || o.isBoolean()) {
            return asBoolean() == o.asBoolean();
        }
        if (isNumber() && o.isNumber()) {
            return Double.compare(asDouble(0.0), o.asDouble(0.0)) == 0;
        }
        return value.equals(o.value);
    }

    private boolean compareAsStrings(final Variant o) {
        if (isString() && o.isString()) {
            return value.equals(o.value);
        }
        try {
            return asDouble() == o.asDouble();
        } catch (final NullValueException | NotConvertableException e) {
            return asString("").equals(o.asString(""));
        }
    }

    /**
     * ВНИМАНИЕ: type-specific (как в оригинале OpenSCADA). Кросс-типовой
     * equals (1 == 1.0 == "1") и type-specific hashCode несовместимы —
     * не используйте Variant как ключ HashMap/HashSet в кросс-типовых наборах.
     */
    @Override
    public int hashCode() {
        return value == null ? 0 : value.hashCode();
    }

    // =================== Представление ===================

    public String toLabel() {
        return toLabel("");
    }

    public String toLabel(final String defaultValue) {
        return value == null ? defaultValue : value.toString();
    }

    @Override
    public String toString() {
        return getType() + "#" + toLabel();
    }
}