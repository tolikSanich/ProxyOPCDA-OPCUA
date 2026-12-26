package com.opcproxy.csv;

/**
 * Экранирование ячейки CSV с разделителем ';' (принят во всех выгрузках шлюза).
 *
 * <p>Без этого текстовое значение тега с ';' или переводом строки сдвигает
 * колонки, а кавычка ломает разбор. Правило RFC 4180: поле берётся в кавычки
 * при наличии разделителя, кавычки или перевода строки; внутренние кавычки
 * удваиваются.
 */
public final class CsvCell {

    private CsvCell() {
    }

    /** null и пустая строка → пустая ячейка без кавычек. */
    public static String escape(String v) {
        if (v == null || v.isEmpty()) {
            return "";
        }
        boolean quote = v.indexOf(';') >= 0 || v.indexOf('"') >= 0
                || v.indexOf('\n') >= 0 || v.indexOf('\r') >= 0;
        String escaped = v.replace("\"", "\"\"");
        return quote ? "\"" + escaped + "\"" : escaped;
    }
}