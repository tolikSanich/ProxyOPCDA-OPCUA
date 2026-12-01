package com.opcproxy.ui;

import com.opcproxy.persistence.enums.DataType;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Calendar;
import java.util.Date;

/**
 * Единое представление значения тега для UI.
 *
 * <p>DATETIME в реестре хранится как Long (epoch millis) — Variant.resolveValue
 * сводит Instant/Date/Calendar к Long. Без учёта DataType таблица печатала
 * сырое число (1795838113000 / -2209179600000). Форматтер переводит epoch в
 * локальную зону и человекочитаемый вид; остальные типы — как есть.
 */
public final class TagValueFormatter {

    private static final DateTimeFormatter TS =
            DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss.SSS")
                    .withZone(ZoneId.systemDefault());

    private TagValueFormatter() {}

    /** Значение для таблицы/панели деталей с учётом объявленного типа тега. */
    public static String format(Object value, DataType type) {
        if (value == null) return "—";
        if (type == DataType.DATETIME) {
            Instant i = toInstant(value);
            return i != null ? TS.format(i) : String.valueOf(value);
        }
        return String.valueOf(value);
    }

    /** epoch-millis / Instant / Date / Calendar / Milo DateTime / ISO → Instant. */
    public static Instant toInstant(Object raw) {
        if (raw == null) return null;
        if (raw instanceof Instant i) return i;
        if (raw instanceof Long l) return Instant.ofEpochMilli(l);
        if (raw instanceof Date d) return d.toInstant();
        if (raw instanceof Calendar c) return c.toInstant();
        if (raw instanceof DateTime dt) {
            return dt.isNull() ? null : Instant.ofEpochMilli(dt.getJavaTime());
        }
        if (raw instanceof Number n) return Instant.ofEpochMilli(n.longValue());
        if (raw instanceof String s) {
            try { return Instant.parse(s); } catch (Exception ignore) { }
            try { return Instant.ofEpochMilli(Long.parseLong(s.trim())); } catch (Exception ignore) { }
        }
        return null;
    }
}