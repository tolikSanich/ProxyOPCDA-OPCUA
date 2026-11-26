package com.opcproxy.opcda;

import org.jinterop.dcom.core.*;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Calendar;
import java.util.concurrent.atomic.AtomicInteger;

/** Конвертеры значений и качества OPC DA. Используются поллером и подписками. */
public final class OpcDaValues {
    // ------------------------------------------------------------------
    // Автоисправление кодировки строковых значений DA (Этап-ревизия)
    // ------------------------------------------------------------------
    /** Счётчик применённых исправлений — лог без шума (только первые 5). */
    private static final AtomicInteger FIXED_LOGGED =
            new AtomicInteger();

    private static final java.nio.charset.Charset CP1251 =
            java.nio.charset.Charset.forName("windows-1251");
    private OpcDaValues() { }


    /** Распаковка JIVariant / JIUnsigned* / JICurrency / JIArray в стандартные Java-типы. */
    public static Object unwrapVariant(Object raw) {
        if (raw == null) return null;

        // JIVariant → содержимое. При ошибке значение НЕИЗВЕСТНО: возвращать сам
        // JIVariant нельзя — он не в UA_SAFE и утечёт в реестр как "...JIVariant@hash".
        if (raw instanceof JIVariant variant) {
            try {
                return unwrapVariant(variant.getObject());
            } catch (Exception e) {
                return null;
            }
        }

        // Unsigned-обёртки: явные типы + reflect-fallback для JIUnsignedLong и др.
        if (raw instanceof JIUnsignedByte b) return b.getValue();
        if (raw instanceof JIUnsignedShort s) return s.getValue();
        if (raw instanceof JIUnsignedInteger i) return i.getValue();
        if (raw.getClass().getName().startsWith("org.jinterop.dcom.core.JIUnsigned")) {
            Object n = invokeNoArg(raw, "getValue");
            if (n != null) return n;
        }

        // VT_CY / VT_DECIMAL: патченный маршаллер обычно уже отдаёт BigDecimal.
        // Прямой JICurrency разбираем по числовому аксессору, а не по toString().
        if (raw instanceof java.math.BigDecimal d) return d.doubleValue();
        if (raw instanceof java.math.BigInteger bi) return bi.doubleValue();
        if (raw instanceof JICurrency cur) {
            for (String acc : new String[]{"getBigDecimal", "getValue", "getCurrency"}) {
                Object v = invokeNoArg(cur, acc);
                if (v instanceof java.math.BigDecimal bd) return bd.doubleValue();
                if (v instanceof Number n) return n.doubleValue();
            }
            try {
                String s = cur.toString();
                if (s == null) return null;
                s = s.replaceAll("[^0-9+\\-.eE]", "");   // снять форматирование/символ валюты
                return s.isEmpty() ? null : Double.parseDouble(s);
            } catch (Exception e) {
                return null;
            }
        }

        // VT_I1: j-Interop отдаёт Character. byte переполняется на 128..255
        // ('Û'=219 → -37), поэтому Short — значение сохраняется без потери.
        if (raw instanceof Character ch) return (short) (char) ch;

        // Даты → Milo DateTime (100-нс от 1601, даты до 1970 представимы штатно)
        if (raw instanceof java.util.Date d) return convertToMiloDateTime(d);
        if (raw instanceof Calendar cal) return convertToMiloDateTime(cal);

        // JIString → обычная строка, иначе Milo не закодирует Variant
        if (raw instanceof JIString js) {
            try {
                return js.getString();
            } catch (Exception e) {
                return js.toString();
            }
        }

        // Массивы: текстовое представление (подпиской не поддерживаются,
        // ConnectionPoller их фильтрует). Все примитивные типы, включая byte/char.
        if (raw instanceof JIArray arr) {
            try {
                Object n = arr.getArrayInstance();
                if (n instanceof Object[] a) return Arrays.toString(a);
                if (n instanceof int[] a) return Arrays.toString(a);
                if (n instanceof double[] a) return Arrays.toString(a);
                if (n instanceof float[] a) return Arrays.toString(a);
                if (n instanceof short[] a) return Arrays.toString(a);
                if (n instanceof long[] a) return Arrays.toString(a);
                if (n instanceof boolean[] a) return Arrays.toString(a);
                if (n instanceof byte[] a) return Arrays.toString(a);
                if (n instanceof char[] a) return Arrays.toString(a);
                return String.valueOf(n);
            } catch (Exception e) {
                return null;
            }
        }

        // SCODE вместо значения — Matrikon отдаёт их для "Read Error.*"
        if (raw.getClass().getName().contains("VariantBody$SCODE")) {
            Object sc = invokeNoArg(raw, "getScode");
            return sc instanceof Number n
                    ? String.format("Error: 0x%08X", n.intValue())
                    : "Error: SCODE";
        }

        return raw;
    }
    /** Вызов no-arg аксессора без checked-исключений; null = недоступен. */
    private static Object invokeNoArg(Object target, String method) {
        try {
            Method m = target.getClass().getMethod(method);
            return m.invoke(target);
        } catch (Exception e) {
            return null;
        }
    }
    /**
     * Calendar из OPC DA → Milo DateTime.
     * Milo DateTime хранит 100-нс от 1601-01-01, поэтому даты до 1970
     * представимы штатно — сдвиг эпохи НЕ нужен и только портит данные.
     * FILETIME == 0 (ровно 1601-01-01T00:00:00Z) трактуем как «нет метки».
     */
    private static org.eclipse.milo.opcua.stack.core.types.builtin.DateTime
    convertToMiloDateTime(java.util.Calendar cal) {
        if (cal == null) return null;
        long ms = cal.getTimeInMillis();
        if (ms == -11644473600000L) {
            return org.eclipse.milo.opcua.stack.core.types.builtin.DateTime.NULL_VALUE;
        }
        return new org.eclipse.milo.opcua.stack.core.types.builtin.DateTime(ms);
    }

    private static org.eclipse.milo.opcua.stack.core.types.builtin.DateTime
    convertToMiloDateTime(java.util.Date d) {
        if (d == null) return null;
        long ms = d.getTime();
        if (ms == -11644473600000L) {
            return org.eclipse.milo.opcua.stack.core.types.builtin.DateTime.NULL_VALUE;
        }
        return new org.eclipse.milo.opcua.stack.core.types.builtin.DateTime(ms);
    }

    /**
     * Автофикс кириллического mojibake: сервер кладёт ANSI (cp1251) в BSTR =>
     * буква приходит как кодовая точка U+00C0..U+00FF. Эвристика (все 3 условия):
     *  1) в строке НЕТ символов > 0xFF (настоящий Unicode — не трогаем);
     *  2) >= 30% символов в диапазоне U+00C0..U+00FF;
     *  3) пере-кодировка ISO-8859-1 -> cp1251 даёт >= 30% кириллицы.
     * Отключение: -Dapp.opcda.string-encoding-autofix=false (системное свойство,
     * не yml-ключ — OpcDaClient не Spring-бин и yml не читает).
     */
    public static String fixCyrillicMojibake(String s) {
        if (s == null || s.length() < 2) return s;
        if (!Boolean.parseBoolean(
                System.getProperty("app.opcda.string-encoding-autofix", "true"))) {
            return s;
        }
        int suspect = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c > 0xFF) return s;                     // настоящий Unicode — не mojibake
            if (c >= 0x00C0 && c <= 0x00FF) suspect++;
        }
        if (suspect == 0 || suspect * 100 < 30 * s.length()) return s;

        String fixed = new String(
                s.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1), CP1251);
        int cyr = 0;
        for (int i = 0; i < fixed.length(); i++) {
            char c = fixed.charAt(i);
            if (c >= 0x0410 && c <= 0x044F) cyr++;      // А-я
        }
        if (cyr * 100 < 30 * fixed.length()) return s;   // фикс не дал кириллицы — откат

        int n = FIXED_LOGGED.incrementAndGet();
        if (n <= 5) {
            String a = s.length() > 40 ? s.substring(0, 40) + "…" : s;
            String b = fixed.length() > 40 ? fixed.substring(0, 40) + "…" : fixed;
            org.slf4j.LoggerFactory.getLogger(OpcDaValues.class)
                    .info("Encoding autofix #{}: '{}' -> '{}'", n, a, b);
        }
        return fixed;
    }
    /**
     * Старшие 2 бита кода качества OPC DA (спецификация DA 2.05a, биты 6–7):
     * 11 = 0xC0 -> Good; 01 = 0x40 -> Uncertain; 00 = 0x00 -> Bad; 10 = 0x80 -> reserved.
     * БАГ-РЕВИЗИЯ: раньше 0x40 ошибочно давал "Bad", а 0x80 — "Uncertain".
     */
    public static String parseOpcQuality(int q) {
        int status = q & 0xC0;
        if (status == 0xC0) return "Good";
        if (status == 0x40) return "Uncertain";
        return "Bad";   // 0x00 и зарезервированный 0x80
    }
    /**
     * Полная расшифровка качества OPC DA 2.05a с подкодами
     * (OPC Data Access Custom Interface Specification 2.05a, §quality flags).
     *
     * Возвращает строку с суффиксом-подкодом:
     *   Good | Good_LocalOverride
     *   Uncertain | Uncertain_LastUsableValue | Uncertain_SensorCal |
     *              Uncertain_EGUExceeded | Uncertain_Subnormal
     *   Bad | Bad_ConfigError | Bad_NotConnected | Bad_DeviceFailure |
     *         Bad_SensorFailure | Bad_LastKnown | Bad_CommFailure |
     *         Bad_OutOfService | Bad_WaitingForInitialData
     *
     * Семантика префикса идентична {@link #parseOpcQuality(int)} —
     * сравнения quality.startsWith("Good"/"Bad"/"Uncertain") работают
     * без изменений. Для MQTT сохраняется обратная совместимость через
     * {@link #baseQuality(String)}.
     */
    public static String parseOpcQualityDetailed(int q) {
        int base = q & 0xC0;
        int sub  = q & 0xFC;
        return switch (base) {
            case 0xC0 -> (sub == 0xD8) ? "Good_LocalOverride" : "Good";
            case 0x40 -> switch (sub) {
                case 0x44 -> "Uncertain_LastUsableValue";
                case 0x50 -> "Uncertain_SensorCal";
                case 0x54 -> "Uncertain_EGUExceeded";
                case 0x58 -> "Uncertain_Subnormal";
                default   -> "Uncertain";
            };
            default -> switch (sub) {
                case 0x04 -> "Bad_ConfigError";
                case 0x08 -> "Bad_NotConnected";
                case 0x0C -> "Bad_DeviceFailure";
                case 0x10 -> "Bad_SensorFailure";
                case 0x14 -> "Bad_LastKnown";
                case 0x18 -> "Bad_CommFailure";
                case 0x1C -> "Bad_OutOfService";
                case 0x20 -> "Bad_WaitingForInitialData";
                default   -> "Bad";
            };
        };
    }

    /**
     * Приведение детального качества к базовому (Good/Uncertain/Bad).
     * Для MQTT — сохраняет обратную совместимость формата.
     */
    public static String baseQuality(String quality) {
        if (quality == null) return "Bad";
        if (quality.startsWith("Good")) return "Good";
        if (quality.startsWith("Uncertain")) return "Uncertain";
        return "Bad";
    }
}