package com.opcproxy.opcda;

import org.jinterop.dcom.core.*;

import java.lang.reflect.Method;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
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

    /** Распаковка JIVariant / JIUnsigned* в стандартные Java-типы (Da Client §4.3, ошибка №8). */
    public static Object unwrapVariant(Object raw) {
        switch (raw) {
            case null -> {
                return null;
            }
            case JIVariant variant -> {
                try {
                    return unwrapVariant(variant.getObject());
                } catch (Exception e) {
                    return raw;
                }
            }
            case JIUnsignedByte b -> {
                return b.getValue();
            }
            case JIUnsignedShort s -> {
                return s.getValue();
            }
            case JIUnsignedInteger i -> {
                return i.getValue();
            }
            default -> {
            }
        }
        if (raw.getClass().getName().startsWith("org.jinterop.dcom.core.JIUnsigned")) {
            try {
                Method getValue = raw.getClass().getMethod("getValue");
                return getValue.invoke(raw);
            } catch (Exception ignore) { }
        }
        // JIString j-Interop'а -> обычная Java-строка (иначе Milo не сможет закодировать Variant)
        switch (raw) {
            case JIString js -> {
                try {
                    return js.getString();
                } catch (Exception e) {
                    return js.toString();
                }
            }

            // Character -> Short (DA иногда отдаёт 16-битные как char; 'Û' = 219)
            case Character c -> {
                return (short) c.charValue();
            }

            // java.util.Date / Calendar -> OffsetDateTime (builtin DateTime в Milo)
            case java.util.Date d -> {
                return new org.eclipse.milo.opcua.stack.core.types.builtin.DateTime(d);
            }
            case Calendar cal -> {
                return new org.eclipse.milo.opcua.stack.core.types.builtin.DateTime(cal.getTime());
            }
            default -> {
            }
        }
        return raw;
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
}