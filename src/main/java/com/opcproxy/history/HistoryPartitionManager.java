package com.opcproxy.history;

import com.opcproxy.config.HistoryProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * H-3: месячные партиции tag_history (RANGE по ts, границы в UTC).
 *
 * <p>Работает только если таблица реально партиционирована (relkind='p');
 * иначе молча ничего не делает — не партиционированный режим остаётся рабочим,
 * retention выполняется DELETE'ом в HistoryRecorder.
 *
 * <p>Партиции создаются заранее (precreateMonths), чтобы данные не попадали
 * в DEFAULT-партицию: при наличии строк в DEFAULT за тот же месяц PostgreSQL
 * не даст создать месячную партицию.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class HistoryPartitionManager {

    static final String PREFIX = "tag_history_y";
    private static final Pattern NAME = Pattern.compile("^tag_history_y(\\d{4})m(\\d{2})$");
    private static final String DEFAULT_PARTITION = "tag_history_default";

    private final JdbcTemplate jdbc;
    private final HistoryProperties historyProps;
    private final HistoryPartitionProperties props;
    private final HistoryMetrics metrics;

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        maintain();
    }

    @Scheduled(cron = "${app.history.partition.cron:0 15 3 * * *}")
    public void scheduled() {
        maintain();
    }

    /** Признак партиционированной таблицы (для retention-джоба рекордера). */
    public boolean isPartitioned() {
        try {
            List<String> k = jdbc.queryForList(
                    "SELECT relkind::text FROM pg_class WHERE oid = to_regclass('public.tag_history')",
                    String.class);
            return !k.isEmpty() && "p".equals(k.get(0));
        } catch (Exception e) {
            return false;
        }
    }

    public synchronized void maintain() {
        if (!props.isEnabled()) return;
        if (!isPartitioned()) {
            log.debug("tag_history не партиционирована — обслуживание партиций пропущено");
            return;
        }
        YearMonth current = YearMonth.now(ZoneOffset.UTC);
        int ahead = Math.max(0, props.getPrecreateMonths());
        for (int i = 0; i <= ahead; i++) {
            ensurePartition(current.plusMonths(i));
        }
        dropExpiredPartitions();
        if (props.isCleanupDefaultPartition()) {
            cleanupDefaultPartition();
        }
    }

    private void ensurePartition(YearMonth ym) {
        String name = partitionName(ym);
        String[] b = boundsUtc(ym);
        try {
            jdbc.execute("CREATE TABLE IF NOT EXISTS " + name
                    + " PARTITION OF tag_history FOR VALUES FROM ('" + b[0] + "') TO ('" + b[1] + "')");
            metrics.partitionCreated();
            log.debug("history partition ready: {} [{}, {})", name, b[0], b[1]);
        } catch (Exception e) {
            // типичный случай: в DEFAULT-партиции уже есть строки за этот месяц
            log.warn("Не удалось создать партицию {} [{} .. {}): {}. "
                            + "Перенесите/удалите строки этого месяца из {} и повторите.",
                    name, b[0], b[1], e.getMessage(), DEFAULT_PARTITION);
        }
    }

    private void dropExpiredPartitions() {
        int days = historyProps.getRetentionDays();
        if (days <= 0) return;
        Instant cutoff = Instant.now().minus(days, ChronoUnit.DAYS);

        List<String> children;
        try {
            children = jdbc.queryForList(
                    "SELECT c.relname FROM pg_inherits i JOIN pg_class c ON c.oid = i.inhrelid "
                            + "WHERE i.inhparent = to_regclass('public.tag_history')", String.class);
        } catch (Exception e) {
            log.warn("history partitions list: {}", e.getMessage());
            return;
        }
        for (String child : children) {
            Optional<YearMonth> ym = parseName(child);
            if (ym.isEmpty()) continue;                 // DEFAULT и посторонние имена не трогаем
            if (!olderThan(ym.get(), cutoff)) continue;
            try {
                jdbc.execute("DROP TABLE IF EXISTS " + child);
                metrics.partitionDropped();
                log.info("history retention: партиция {} удалена (старше {} дн.)", child, days);
            } catch (Exception e) {
                log.warn("history drop partition {}: {}", child, e.getMessage());
            }
        }
    }

    private void cleanupDefaultPartition() {
        int days = historyProps.getRetentionDays();
        if (days <= 0) return;
        try {
            List<String> exists = jdbc.queryForList(
                    "SELECT relname FROM pg_class WHERE oid = to_regclass('public." + DEFAULT_PARTITION + "')",
                    String.class);
            if (exists.isEmpty()) return;
            Instant cutoff = Instant.now().minus(days, ChronoUnit.DAYS);
            int n = jdbc.update("DELETE FROM " + DEFAULT_PARTITION + " WHERE ts < ?", Timestamp.from(cutoff));
            metrics.retentionDeleted(n);
            if (n > 0) log.info("history retention: {} строк удалено из {}", n, DEFAULT_PARTITION);
        } catch (Exception e) {
            log.debug("history default partition cleanup: {}", e.getMessage());
        }
    }

    // ---------------- чистые функции (юнит-тестируемые) ----------------

    static String partitionName(YearMonth ym) {
        return PREFIX + String.format("%04dm%02d", ym.getYear(), ym.getMonthValue());
    }

    /** Границы [from, to) в UTC, ISO-8601 с Z. */
    static String[] boundsUtc(YearMonth ym) {
        Instant from = ym.atDay(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant to = ym.plusMonths(1).atDay(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        return new String[]{from.toString(), to.toString()};
    }

    static Optional<YearMonth> parseName(String name) {
        if (name == null) return Optional.empty();
        Matcher m = NAME.matcher(name);
        if (!m.matches()) return Optional.empty();
        try {
            return Optional.of(YearMonth.of(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2))));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /** true, если партиция целиком старше cutoff. */
    static boolean olderThan(YearMonth ym, Instant cutoff) {
        Instant end = ym.plusMonths(1).atDay(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        return end.isBefore(cutoff);
    }
}