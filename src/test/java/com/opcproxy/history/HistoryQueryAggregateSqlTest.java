package com.opcproxy.history;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Регрессия 42803: бакет-выражение должно встречаться в SQL ровно один раз
 * (в SELECT), а группировка — по ordinal «GROUP BY 1». Повтор выражения в
 * GROUP BY с новыми плейсхолдерами PostgreSQL не сопоставляет со SELECT.
 */
class HistoryQueryAggregateSqlTest {

    @Test
    void bucket_expression_appears_once_and_group_by_ordinal() {
        String sql = HistoryQueryService.aggregateBucketSql("Minimum");
        String expr = "floor(extract(epoch from (ts - ?::timestamptz)) / ?)";
        int first = sql.indexOf(expr);
        assertTrue(first >= 0, "выражение бакета присутствует");
        assertEquals(first, sql.lastIndexOf(expr),
                "выражение бакета должно встречаться ровно один раз (в SELECT)");
        assertTrue(sql.contains("GROUP BY 1"), "группировка по ordinal");
        assertFalse(sql.contains("GROUP BY " + expr), "без повтора выражения в GROUP BY");
        assertTrue(sql.contains("ORDER BY bucket"));
        assertTrue(sql.contains("min(num)"));
    }

    @Test
    void five_placeholders_in_order() {
        String sql = HistoryQueryService.aggregateBucketSql("Maximum");
        assertEquals(5, sql.chars().filter(c -> c == '?').count(),
                "2 в SELECT-бакете + 3 в WHERE; GROUP BY 1 параметров не несёт");
    }

    @Test
    void aggregate_functions_map() {
        assertTrue(HistoryQueryService.aggregateBucketSql("Minimum").contains("min(num)"));
        assertTrue(HistoryQueryService.aggregateBucketSql("Maximum").contains("max(num)"));
        assertTrue(HistoryQueryService.aggregateBucketSql("Count").contains("count(num)"));
        assertTrue(HistoryQueryService.aggregateBucketSql("Average").contains("avg(num)"));
        assertTrue(HistoryQueryService.aggregateBucketSql(null).contains("avg(num)"));
    }
}