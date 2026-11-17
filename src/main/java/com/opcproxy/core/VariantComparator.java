package com.opcproxy.core;


import java.io.Serializable;
import java.util.Comparator;

/**
 * Аналог org.openscada.core.VariantComparator.
 *
 * Null-safe. Null и Variant.NULL эквивалентны и меньше любого значения.
 * Строки сначала пытаются сравниться как числа, иначе — лексикографически.
 * Всё остальное — через asDouble.
 */
public class VariantComparator implements Comparator<Variant>, Serializable {
    private static final long serialVersionUID = 1L;

    @Override
    public int compare(final Variant o1, final Variant o2) {
        if (o1 == o2) {
            return 0;
        }
        final boolean n1 = (o1 == null || o1.isNull());
        final boolean n2 = (o2 == null || o2.isNull());
        if (n1 && n2) {
            return 0;
        }
        if (n1) {
            return -1;
        }
        if (n2) {
            return 1;
        }

        // Строки: числовое сравнение, если обе парсятся как число; иначе — лексикографически
        if (o1.isString() || o2.isString()) {
            try {
                o1.asDouble();
                o2.asDouble();
            } catch (final Exception e) {
                return o1.asString("").compareTo(o2.asString(""));
            }
        }

        return Double.compare(o1.asDouble(0.0), o2.asDouble(0.0));
    }
}