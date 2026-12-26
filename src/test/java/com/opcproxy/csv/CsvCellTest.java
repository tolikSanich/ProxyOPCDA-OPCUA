package com.opcproxy.csv;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CsvCellTest {

    @Test
    void null_and_empty_are_bare() {
        assertEquals("", CsvCell.escape(null));
        assertEquals("", CsvCell.escape(""));
    }

    @Test
    void plain_value_unchanged() {
        assertEquals("OPC Test", CsvCell.escape("OPC Test"));
        assertEquals("42.5", CsvCell.escape("42.5"));
        assertEquals("Кириллица", CsvCell.escape("Кириллица"));
    }

    @Test
    void semicolon_forces_quotes() {
        assertEquals("\"a;b\"", CsvCell.escape("a;b"));
    }

    @Test
    void quotes_are_doubled_and_wrapped() {
        assertEquals("\"say \"\"hi\"\"\"", CsvCell.escape("say \"hi\""));
    }

    @Test
    void newline_forces_quotes() {
        assertEquals("\"line1\nline2\"", CsvCell.escape("line1\nline2"));
        assertEquals("\"a\rb\"", CsvCell.escape("a\rb"));
    }

    @Test
    void combined_semicolon_and_quote() {
        assertEquals("\"a;\"\"b\"\"\"", CsvCell.escape("a;\"b\""));
    }
}