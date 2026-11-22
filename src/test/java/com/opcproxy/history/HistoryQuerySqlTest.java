package com.opcproxy.history;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** H-1/H-2a: защита от регресса к OFFSET и от неверного keyset-предиката. */
class HistoryQuerySqlTest {

    @Test
    void first_page_asc_has_no_keyset_predicate() {
        String sql = HistoryQueryService.pageSql(false, false, true);
        assertTrue(sql.contains("ORDER BY ts ASC, id ASC"));
        assertTrue(sql.endsWith("LIMIT ?"));
        assertFalse(sql.contains("OFFSET"));
        assertFalse(sql.contains("id >"));
    }

    @Test
    void keyset_asc_uses_strict_gt_with_id_tiebreak() {
        String sql = HistoryQueryService.pageSql(false, true, true);
        assertTrue(sql.contains("(ts > ? OR (ts = ? AND id > ?))"));
        assertTrue(sql.contains("ORDER BY ts ASC, id ASC"));
        assertFalse(sql.contains("OFFSET"));
    }

    @Test
    void keyset_desc_uses_strict_lt_with_id_tiebreak() {
        String sql = HistoryQueryService.pageSql(true, true, true);
        assertTrue(sql.contains("(ts < ? OR (ts = ? AND id < ?))"));
        assertTrue(sql.contains("ORDER BY ts DESC, id DESC"));
        assertFalse(sql.contains("OFFSET"));
    }

    @Test
    void no_limit_variant_has_no_limit_clause() {
        assertFalse(HistoryQueryService.pageSql(false, true, false).contains("LIMIT"));
    }

    @Test
    void aggregate_functions_mapped_to_sql() {
        assertEquals("min", HistoryQueryService.aggregateFn("Minimum"));
        assertEquals("max", HistoryQueryService.aggregateFn("Maximum"));
        assertEquals("count", HistoryQueryService.aggregateFn("Count"));
        assertEquals("avg", HistoryQueryService.aggregateFn("Average"));
        assertEquals("avg", HistoryQueryService.aggregateFn(null));
    }
}