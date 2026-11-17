package com.opcproxy.opcda;

import org.jinterop.dcom.core.*;

import java.lang.reflect.Method;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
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
            // FIX: Поддержка JIArray и JICurrency, которые роняют j-Interop 2.1.8 при стандартном декодировании
            case JIArray arr -> {
                try {
                    Object nested = arr.getArrayInstance();
                    if (nested instanceof Object[] objArr) {
                        return Arrays.toString(objArr);
                    } else if (nested instanceof int[] intArr) {
                        return Arrays.toString(intArr);
                    } else if (nested instanceof double[] dblArr) {
                        return Arrays.toString(dblArr);
                    } else if (nested instanceof float[] fltArr) {
                        return Arrays.toString(fltArr);
                    } else if (nested instanceof short[] srtArr) {
                        return Arrays.toString(srtArr);
                    } else if (nested instanceof long[] lngArr) {
                        return Arrays.toString(lngArr);
                    } else if (nested instanceof boolean[] boolArr) {
                        return Arrays.toString(boolArr);
                    }
                    return String.valueOf(nested);
                } catch (Exception e) {
                    return null;
                }
            }
            case JICurrency cur -> {
                try {
                    // JICurrency — это 64-битное целое (scale 10000). Приводим к Double.
                    return Double.parseDouble(cur.toString());
                } catch (Exception e) {
                    return null;
                }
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
                return convertToMiloDateTime(d);
            }
            case Calendar cal -> {
                return convertToMiloDateTime(cal);
            }
            default -> {
                // FIX: Перехватываем SCODE (коды ошибок OPC, возвращаемые сервером вместо значения).
                // MatrikonOPC возвращает их для тегов "Read Error.*".
                if (raw != null && raw.getClass().getName().contains("VariantBody$SCODE")) {
                    try {
                        java.lang.reflect.Method m = raw.getClass().getMethod("getScode");
                        int scode = (int) m.invoke(raw);
                        return String.format("Error: 0x%08X", scode);
                    } catch (Exception e) {
                        return "Error: SCODE";
                    }
                }
            }
        }
        return raw;
    }

    /**
     * Конвертация java.util.Date из OPC DA в Milo DateTime.
     * FIX: OPC DA (Matrikon) возвращает "Time" как 1899-12-30 (OLE Automation epoch).
     * Milo (OPC UA) использует Unix epoch (1970-01-01).
     * Если дата < 1970, сдвигаем её на 1970-01-01, сохраняя только время.
     */
    /**
     * Безопасная конвертация Calendar из OPC DA в Milo DateTime.
     */
    private static org.eclipse.milo.opcua.stack.core.types.builtin.DateTime convertToMiloDateTime(java.util.Calendar cal) {
        if (cal == null) return null;
        long timeMs = cal.getTimeInMillis();
        // FIX: Если дата ушла в минус (OLE Epoch 1899 или FILETIME Epoch 1601),
        // берём только компонент времени и применяем его к 1970-01-01.
        if (timeMs < 0) {
            int hours = cal.get(java.util.Calendar.HOUR_OF_DAY);
            int minutes = cal.get(java.util.Calendar.MINUTE);
            int seconds = cal.get(java.util.Calendar.SECOND);
            int millis = cal.get(java.util.Calendar.MILLISECOND);
            return new org.eclipse.milo.opcua.stack.core.types.builtin.DateTime(
                    (hours * 3600L + minutes * 60L + seconds) * 1000L + millis);
        }
        return new org.eclipse.milo.opcua.stack.core.types.builtin.DateTime(timeMs);
    }
    /**
     * Конвертация Date из OPC DA в Milo DateTime.
     */
    private static org.eclipse.milo.opcua.stack.core.types.builtin.DateTime convertToMiloDateTime(java.util.Date date) {
        if (date == null) return null;
        if (date.getTime() < 0) {
            java.util.Calendar cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"));
            cal.setTime(date);
            return convertToMiloDateTime(cal);
        }
        return new org.eclipse.milo.opcua.stack.core.types.builtin.DateTime(date.getTime());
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