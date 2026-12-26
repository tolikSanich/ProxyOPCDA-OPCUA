package com.opcproxy.history;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M4: CTE b несёт ВСЕ параметры, ветки UNION ALL ссылаются на него без параметров.
 * Регрессия: processedM4 передавал 11 аргументов на 5 плейсхолдеров →
 * PreparedStatementCallback при выполнении.
 */
class HistoryQueryM4SqlTest {

    @Test
    void m4_has_four_branches_and_ordinal_group_by() {
        String sql = HistoryQueryService.m4Sql();
        assertTrue(sql.contains("WITH b AS"), "CTE с нумерацией бакетов");
        assertTrue(sql.contains("DISTINCT ON (bucket)"), "first/last через DISTINCT ON");
        assertTrue(sql.contains("min(num)") && sql.contains("max(num)"));
        assertTrue(sql.contains("GROUP BY 1"), "ordinal, не повтор выражения");
        assertTrue(sql.contains("ORDER BY bucket, ts"), "чередование точек по времени");
        assertEquals(3, sql.split("UNION ALL", -1).length - 1, "4 ветки = 3 UNION ALL");
    }

    @Test
    void m4_has_five_placeholders() {
        String sql = HistoryQueryService.m4Sql();
        assertEquals(5, sql.chars().filter(c -> c == '?').count(),
                "bucket (start,sec) + WHERE (tagId,start,end); ветки параметров не несут");
    }

    @Test
    void all_placeholders_live_in_the_cte() {
        String sql = HistoryQueryService.m4Sql();
        int outerStart = sql.indexOf("SELECT bucket, num, ts FROM (");
        assertTrue(outerStart > 0, "внешняя выборка присутствует");
        String cte = sql.substring(0, outerStart);
        String outer = sql.substring(outerStart);
        assertEquals(5, cte.chars().filter(c -> c == '?').count(),
                "все параметры — в CTE");
        assertEquals(0, outer.chars().filter(c -> c == '?').count(),
                "ветки UNION ссылаются на CTE и параметров не несут");
    }
}