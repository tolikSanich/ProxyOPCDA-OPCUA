package com.opcproxy.core;

import java.util.HashMap;
import java.util.Map;

/**
 * Аналог org.openscada.core.VariantType (OpenSCADA, LGPLv3).
 *
 * Внутренний «грубый» тип значения. НЕ заменяет Tag.dataType (11 значений) —
 * это компактный тип для хранения в памяти и кросс-типового сравнения.
 *
 * Расширения нашего порта:
 *  - java.util.Date / Calendar / java.time.Instant → INT64 (epoch ms).
 *  - Byte / Short → INT32; Float → DOUBLE (см. Variant.resolveValue).
 *  - fromJavaType/fromJavaObject НЕ бросают NPE на не-enum классы — fallback UNKNOWN.
 */
public enum VariantType {

    BOOLEAN ((byte) 'Z', Boolean.class),
    INT32   ((byte) 'I', Integer.class),
    INT64   ((byte) 'J', Long.class),
    DOUBLE  ((byte) 'D', Double.class),
    STRING  ((byte) 't', String.class),
    NULL    ((byte) 'p', null),
    UNKNOWN ((byte) 's', Object.class);

    private final byte type;
    private final Class<?> clazz;

    private static final Map<Byte, VariantType> BY_VALUE = new HashMap<>(8);
    private static final Map<Class<?>, VariantType> BY_CLASS = new HashMap<>(8);

    static {
        for (final VariantType t : values()) {
            BY_VALUE.put(t.toValue(), t);
            if (t.toJavaType() != null) {
                BY_CLASS.put(t.toJavaType(), t);
            }
        }
    }

    VariantType(final byte b, final Class<?> clazz) {
        this.type = b;
        this.clazz = clazz;
    }

    public static VariantType fromValue(final byte value) {
        return BY_VALUE.get(value);
    }

    public static VariantType fromJavaType(final Class<?> clazz) {
        if (clazz == null) {
            return NULL;
        }
        VariantType exact = BY_CLASS.get(clazz);
        if (exact != null) {
            return exact;
        }
        // Fallback для классов, которых нет в BY_CLASS
        if (Byte.class.equals(clazz) || Short.class.equals(clazz) || Integer.class.equals(clazz)) {
            return INT32;
        }
        if (Long.class.equals(clazz)) {
            return INT64;
        }
        if (Float.class.equals(clazz) || Double.class.equals(clazz)) {
            return DOUBLE;
        }
        if (Boolean.class.equals(clazz)) {
            return BOOLEAN;
        }
        if (CharSequence.class.isAssignableFrom(clazz)) {
            return STRING;
        }
        return UNKNOWN;
    }

    public static VariantType fromJavaObject(final Object object) {
        return object == null ? NULL : fromJavaType(object.getClass());
    }

    public byte toValue() {
        return type;
    }

    public Class<?> toJavaType() {
        return clazz;
    }
}