package com.opcproxy.opcda;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Calendar;
import java.util.Date;

/**
 * Приведение «датоподобных» значений OPC DA к Instant.
 *
 * <p>Разные серверы отдают время по-разному: VT_DATE (Calendar/Date),
 * VT_FILETIME (100-нс от 1601), java-millis, OLE Automation (double суток
 * от 1899-12-30), ISO-строка. Нормализатор распознаёт масштаб по величине.
 */
public final class DaValueNormalizer {

    /** millis между 1601-01-01 и 1970-01-01. */
    private static final long EPOCH_1601_MS = -11644473600000L;
    /** millis между 1899-12-30 и 1970-01-01. */
    private static final long EPOCH_1899_MS = -2209161600000L;

    private DaValueNormalizer() {}

    public static Instant toInstant(Object raw) {
        if (raw == null) return null;

        if (raw instanceof Instant i) return i;
        if (raw instanceof Date d) return Instant.ofEpochMilli(d.getTime());
        if (raw instanceof Calendar c) return Instant.ofEpochMilli(c.getTimeInMillis());
        if (raw instanceof LocalDateTime ldt) return ldt.toInstant(ZoneOffset.UTC);
        if (raw instanceof org.eclipse.milo.opcua.stack.core.types.builtin.DateTime dt) {
            return dt.isNull() ? null : Instant.ofEpochMilli(dt.getJavaTime());
        }
        if (raw instanceof Number n) return fromNumber(n.doubleValue());
        if (raw instanceof String s) return fromString(s.trim());
        return null;
    }

    private static Instant fromNumber(double v) {
        if (!Double.isFinite(v)) return null;
        double a = Math.abs(v);

        // 100-нс интервалы от 1601 (FILETIME): типично 1.3e17
        if (a >= 1e16) {
            return Instant.ofEpochMilli(EPOCH_1601_MS + (long) (v / 10_000.0));
        }
        // микросекунды от 1970: 1.7e15
        if (a >= 1e14) {
            return Instant.ofEpochMilli((long) (v / 1_000.0));
        }
        // миллисекунды от 1970 (в т.ч. отрицательные — даты до 1970)
        if (a >= 1e11) {
            return Instant.ofEpochMilli((long) v);
        }
        // секунды от 1970
        if (a >= 1e8) {
            return Instant.ofEpochMilli((long) (v * 1_000.0));
        }
        // OLE Automation: double суток от 1899-12-30
        if (a > 0 && a < 1e6) {
            return Instant.ofEpochMilli(EPOCH_1899_MS + (long) (v * 86_400_000.0));
        }
        return null;
    }

    private static Instant fromString(String s) {
        if (s.isEmpty()) return null;
        try { return Instant.parse(s); } catch (Exception ignore) { }
        try { return LocalDateTime.parse(s).toInstant(ZoneOffset.UTC); } catch (Exception ignore) { }
        try { return fromNumber(Double.parseDouble(s)); } catch (Exception ignore) { }
        return null;
    }
}