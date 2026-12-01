package com.opcproxy.ui.live;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoField;
import java.time.temporal.TemporalAccessor;

/**
 * Безопасное чтение времени тега из реестра.
 *
 * <p>Почему это отдельный класс: {@code TagRegistry.TagValue.getTimestamp()}
 * возвращает {@link TemporalAccessor}, а чем именно он наполнен — зависит от
 * того, откуда пришло значение (OPC DA отдаёт {@link Instant}, имитация и
 * расчёты — {@link LocalDateTime}, исторический добор — OffsetDateTime).
 * Прямое присваивание в {@code LocalDateTime} или
 * {@code LocalDateTime.from(accessor)} на {@code Instant} бросает
 * {@code DateTimeException: Unable to obtain LocalDateTime from
 * TemporalAccessor} — и падает не «одна колонка», а весь конструктор экрана,
 * потому что первый пересчёт состояний выполняется синхронно при создании вью.
 *
 * <p>Отсюда правила: принимаем {@code Object}, приводим по цепочке типов,
 * любое несогласованное значение → null, наружу — готовая строка. Методы не
 * бросают исключений вообще.
 */
public final class Timestamps {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("dd.MM HH:mm:ss");

    private Timestamps() {
    }

    /** Любое значение времени -> LocalDateTime в системной зоне; null если не распознано. */
    public static LocalDateTime toLocal(Object raw) {
        if (raw == null) {
            return null;
        }
        try {
            if (raw instanceof LocalDateTime ldt) {
                return ldt;
            }
            if (raw instanceof Instant instant) {
                return LocalDateTime.ofInstant(instant, ZoneId.systemDefault());
            }
            if (raw instanceof ZonedDateTime zdt) {
                return zdt.withZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime();
            }
            if (raw instanceof OffsetDateTime odt) {
                return odt.atZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime();
            }
            if (raw instanceof java.sql.Timestamp ts) {
                return ts.toLocalDateTime();
            }
            if (raw instanceof java.util.Date date) {
                return LocalDateTime.ofInstant(date.toInstant(), ZoneId.systemDefault());
            }
            if (raw instanceof LocalDate ld) {
                return ld.atStartOfDay();
            }
            if (raw instanceof LocalTime lt) {
                return LocalDate.now().atTime(lt);
            }
            if (raw instanceof TemporalAccessor ta) {
                // Есть мгновенная составляющая — читаем её, иначе дату.
                if (ta.isSupported(ChronoField.INSTANT_SECONDS)) {
                    return LocalDateTime.ofInstant(Instant.from(ta), ZoneId.systemDefault());
                }
                if (ta.isSupported(ChronoField.EPOCH_DAY)) {
                    return LocalDate.from(ta).atStartOfDay();
                }
                return null;
            }
        } catch (Exception ignore) {
            return null;
        }
        return null;
    }

    /** Готовая подпись для ячейки: сегодня — «чч:мм:сс», иначе с датой. */
    public static String text(Object raw) {
        LocalDateTime ldt = toLocal(raw);
        if (ldt == null) {
            return "—";
        }
        return LocalDate.now().equals(ldt.toLocalDate())
                ? TIME.format(ldt) : DATE_TIME.format(ldt);
    }

    /** Наносекунды эпохи для сравнения «обновилось ли» (0, если времени нет). */
    public static long ordinal(Object raw) {
        LocalDateTime ldt = toLocal(raw);
        return ldt == null ? 0L : ldt.toLocalDate().toEpochDay() * 86_400_000_000L
                + ldt.toLocalTime().toNanoOfDay();
    }

    /** Только «чч:мм:сс» — для всплывающих подсказок. */
    public static String clock(Object raw) {
        LocalDateTime ldt = toLocal(raw);
        return ldt == null ? "—" : TIME.format(ldt);
    }
}
