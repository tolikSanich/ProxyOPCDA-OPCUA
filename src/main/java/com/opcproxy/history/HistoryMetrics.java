package com.opcproxy.history;

import io.micrometer.core.instrument.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * H-3: метрики историзации.
 *
 * <p>Gauge'ы БД (history.rows / history.partitions.active) обновляются по расписанию,
 * а не на каждом scrape — Prometheus не создаёт нагрузку на БД.
 * history.rows — оценка по pg_class.reltuples (после ANALYZE), не точный count(*).
 *
 * <p>Зависимости на Recorder/Provider берутся через ObjectProvider (лениво),
 * чтобы не создавать цикл бинов и не требовать их наличия.
 */
@Slf4j
@Component
public class HistoryMetrics {

    private final MeterRegistry registry;
    private final JdbcTemplate jdbc;
    private final ObjectProvider<HistoryRecorder> recorderProvider;
    private final ObjectProvider<com.opcproxy.opcua.history.UaHistoryProvider> historyProvider;

    private final AtomicLong rowsEstimate = new AtomicLong();
    private final AtomicLong partitionCount = new AtomicLong();

    private Timer writeTimer;
    private Counter writeRows;
    private Counter writeErrors;
    private Counter retentionDeleted;
    private Counter partitionCreated;
    private Counter partitionDropped;

    public HistoryMetrics(MeterRegistry registry,
                          JdbcTemplate jdbc,
                          ObjectProvider<HistoryRecorder> recorderProvider,
                          ObjectProvider<com.opcproxy.opcua.history.UaHistoryProvider> historyProvider) {
        this.registry = registry;
        this.jdbc = jdbc;
        this.recorderProvider = recorderProvider;
        this.historyProvider = historyProvider;
    }

    @PostConstruct
    void init() {
        Gauge.builder("history.rows", rowsEstimate, AtomicLong::doubleValue)
                .description("Оценка числа строк tag_history (pg_class.reltuples)")
                .register(registry);

        Gauge.builder("history.partitions.active", partitionCount, AtomicLong::doubleValue)
                .description("Число партиций tag_history (0 = таблица не партиционирована)")
                .register(registry);

        Gauge.builder("history.recorder.buffer", () -> {
                    HistoryRecorder r = recorderProvider.getIfAvailable();
                    return r == null ? 0 : r.bufferedRows();
                })
                .description("Строк в буфере рекордера, ожидающих записи")
                .register(registry);

        Gauge.builder("history.continuation.active", () -> {
                    var p = historyProvider.getIfAvailable();
                    return p == null ? 0 : p.activeContinuationPoints();
                })
                .description("Активных OPC UA HistoryRead continuation points")
                .register(registry);

        writeTimer = Timer.builder("history.write.latency")
                .description("Латентность батч-вставки в tag_history")
                .publishPercentileHistogram()
                .register(registry);

        writeRows = Counter.builder("history.write.rows")
                .description("Успешно записано строк истории").register(registry);
        writeErrors = Counter.builder("history.write.errors")
                .description("Ошибок батч-вставки истории").register(registry);
        retentionDeleted = Counter.builder("history.retention.deleted")
                .description("Удалено строк retention-джобом (DELETE)").register(registry);
        partitionCreated = Counter.builder("history.partition.created")
                .description("Создано партиций").register(registry);
        partitionDropped = Counter.builder("history.partition.dropped")
                .description("Удалено партиций (retention)").register(registry);

        refreshDbGauges();
    }

    // ---------------- API для инструментирования ----------------

    public void recordWrite(int rowCount, long nanos, boolean ok) {
        writeTimer.record(nanos, TimeUnit.NANOSECONDS);
        if (ok) writeRows.increment(rowCount);
        else writeErrors.increment();
    }

    public Timer.Sample startQuery() {
        return Timer.start(registry);
    }

    public void stopQuery(Timer.Sample sample, String mode, boolean ok) {
        sample.stop(Timer.builder("history.query.latency")
                .description("Латентность HistoryRead по режимам")
                .tag("mode", mode)
                .tag("outcome", ok ? "ok" : "error")
                .publishPercentileHistogram()
                .register(registry));
    }

    public void retentionDeleted(long n) {
        if (n > 0) retentionDeleted.increment(n);
    }

    public void partitionCreated() { partitionCreated.increment(); }

    public void partitionDropped() { partitionDropped.increment(); }

    // ---------------- Gauge'ы БД ----------------

    @Scheduled(fixedDelayString = "${app.history.metrics.refresh-ms:30000}",
            initialDelayString = "${app.history.metrics.initial-delay-ms:15000}")
    public void refreshDbGauges() {
        try {
            List<String> kind = jdbc.queryForList(
                    "SELECT relkind::text FROM pg_class WHERE oid = to_regclass('public.tag_history')",
                    String.class);
            if (kind.isEmpty()) {
                rowsEstimate.set(0);
                partitionCount.set(0);
                return;
            }
            if ("p".equals(kind.get(0))) {
                Long sum = jdbc.queryForObject(
                        "SELECT GREATEST(0, COALESCE(SUM(GREATEST(c.reltuples, 0)), 0))::bigint "
                                + "FROM pg_inherits i JOIN pg_class c ON c.oid = i.inhrelid "
                                + "WHERE i.inhparent = to_regclass('public.tag_history')", Long.class);
                Integer cnt = jdbc.queryForObject(
                        "SELECT count(*) FROM pg_inherits "
                                + "WHERE inhparent = to_regclass('public.tag_history')", Integer.class);
                rowsEstimate.set(sum == null ? 0 : sum);
                partitionCount.set(cnt == null ? 0 : cnt);
            } else {
                Long rel = jdbc.queryForObject(
                        "SELECT GREATEST(reltuples, 0)::bigint FROM pg_class "
                                + "WHERE oid = to_regclass('public.tag_history')", Long.class);
                rowsEstimate.set(rel == null ? 0 : rel);
                partitionCount.set(0);
            }
        } catch (Exception e) {
            log.debug("history metrics refresh: {}", e.getMessage());
        }
    }
}