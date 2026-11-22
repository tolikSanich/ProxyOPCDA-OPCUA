package com.opcproxy.history;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.YearMonth;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/** H-3: имена/границы партиций и правило retention. */
class HistoryPartitionManagerTest {

    @Test
    void partition_name_is_zero_padded() {
        assertEquals("tag_history_y2026m01", HistoryPartitionManager.partitionName(YearMonth.of(2026, 1)));
        assertEquals("tag_history_y2026m11", HistoryPartitionManager.partitionName(YearMonth.of(2026, 11)));
    }

    @Test
    void bounds_are_utc_half_open_month() {
        String[] b = HistoryPartitionManager.boundsUtc(YearMonth.of(2026, 2));
        assertEquals("2026-02-01T00:00:00Z", b[0]);
        assertEquals("2026-03-01T00:00:00Z", b[1]);
    }

    @Test
    void december_rolls_over_to_next_year() {
        String[] b = HistoryPartitionManager.boundsUtc(YearMonth.of(2026, 12));
        assertEquals("2026-12-01T00:00:00Z", b[0]);
        assertEquals("2027-01-01T00:00:00Z", b[1]);
    }

    @Test
    void parse_name_roundtrip_and_rejects_default() {
        assertEquals(Optional.of(YearMonth.of(2026, 11)),
                HistoryPartitionManager.parseName("tag_history_y2026m11"));
        assertTrue(HistoryPartitionManager.parseName("tag_history_default").isEmpty());
        assertTrue(HistoryPartitionManager.parseName("tag_history_y2026m13").isEmpty());
        assertTrue(HistoryPartitionManager.parseName(null).isEmpty());
    }

    @Test
    void drop_only_when_whole_partition_older_than_cutoff() {
        Instant cutoff = Instant.parse("2026-11-19T00:00:00Z");
        // октябрь целиком до cutoff → удаляем
        assertTrue(HistoryPartitionManager.olderThan(YearMonth.of(2026, 10), cutoff));
        // ноябрь заканчивается 1 декабря, после cutoff → оставляем
        assertFalse(HistoryPartitionManager.olderThan(YearMonth.of(2026, 11), cutoff));
        assertFalse(HistoryPartitionManager.olderThan(YearMonth.of(2026, 12), cutoff));
    }
}