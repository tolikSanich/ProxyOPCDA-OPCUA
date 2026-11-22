package com.opcproxy.history;

import com.opcproxy.config.HistoryProperties;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.repository.TagRepository;
import com.opcproxy.tags.TagRegistry;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * P0-Historian: периодический sampling значений historized‑тегов из TagRegistry.
 * Пишет при изменении значения/качества + heartbeat (раз в 60 с), чтобы тренд
 * не «замолкал». Полностью развязан с формой событий реестра (pull‑модель).
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class HistoryRecorder {
    private final HistoryMetrics metrics;
    private final HistoryPartitionManager partitionManager;
    private final HistoryProperties props;
    private final TagRepository tagRepository;
    private final TagRegistry tagRegistry;
    private final JdbcTemplate jdbc;
    private volatile Boolean simColumnPresent;
    private volatile Set<Long> historized = Set.of();
    private final Map<Long, String> lastSignature = new ConcurrentHashMap<>();
    private final Map<Long, Long> lastStoredAt = new ConcurrentHashMap<>();
    private final List<Object[]> buffer = Collections.synchronizedList(new ArrayList<>());

    @EventListener(ApplicationReadyEvent.class)
    public void init() { refreshHistorizedSet(); }

    /** Обновляем набор historized‑тегов при изменении конфигурации. */
    @Scheduled(fixedDelayString = "${app.history.sample-ms:1000}")
    public void sample() {
        if (!props.isEnabled()) return;
        refreshHistorizedSet();
        Instant now = Instant.now();
        for (Long id : historized) {
            tagRegistry.getTagValue(id).ifPresent(tv -> {
                Object val = tv.getValue();

                String quality = tv.getQuality() != null ? tv.getQuality() : "Bad";
                boolean sim = tv.snapshot() != null && tv.snapshot().simulated();
                String sig = (val == null ? "null" : val.toString()) + "|" + quality + "|" + sim;
                String prev = lastSignature.get(id);
                long lastAt = lastStoredAt.getOrDefault(id, 0L);
                boolean changed = !sig.equals(prev);
                boolean heartbeat = now.toEpochMilli() - lastAt >= 60_000;
                if (changed || heartbeat) {
                    Double num = null; String txt = null;
                    if (val instanceof Number n) num = n.doubleValue();
                    else if (val instanceof Boolean b) num = b ? 1.0 : 0.0;
                    else if (val != null) txt = val.toString();
                    buffer.add(new Object[]{id,
                            Timestamp.from(tv.getTimestamp() != null
                                    ? tv.getTimestamp()
                                    : java.time.Instant.now()),
                            num, txt, quality, sim});
                    lastSignature.put(id, sig);
                    lastStoredAt.put(id, now.toEpochMilli());
                }
            });
        }
        flush();
    }
    /** H-3: размер буфера для метрики history.recorder.buffer. */
    public int bufferedRows() {
        return buffer.size();
    }
    private void refreshHistorizedSet() {
        try {
            Set<Long> s = new HashSet<>();
            for (Tag t : tagRepository.findAll())
                if (Boolean.TRUE.equals(t.getHistorize())) s.add(t.getId());
            historized = s;
        } catch (Exception e) {
            log.debug("history refresh set: {}", e.getMessage());
        }
    }



    private boolean simColumn() {
        Boolean p = simColumnPresent;
        if (p == null) {
            try {
                simColumnPresent = p = !jdbc.queryForList(
                        "SELECT 1 FROM information_schema.columns "
                                + "WHERE table_name='tag_history' AND column_name='sim'",
                        Integer.class).isEmpty();
            } catch (Exception e) {
                simColumnPresent = p = Boolean.FALSE;
            }
        }
        return p;
    }

    private void flush() {
        if (buffer.isEmpty()) return;
        List<Object[]> batch;
        synchronized (buffer) {
            batch = new ArrayList<>(buffer);
            buffer.clear();
        }
        boolean withSim = simColumn();
        String sql = withSim
                ? "INSERT INTO tag_history(tag_id, ts, num, txt, quality, sim) VALUES (?,?,?,?,?,?)"
                : "INSERT INTO tag_history(tag_id, ts, num, txt, quality) VALUES (?,?,?,?,?)";
        List<Object[]> args = batch;
        if (!withSim) {
            args = new ArrayList<>(batch.size());
            for (Object[] r : batch) args.add(new Object[]{r[0], r[1], r[2], r[3], r[4]});
        }
        long t0 = System.nanoTime();
        try {
            jdbc.batchUpdate(sql, args);
            metrics.recordWrite(args.size(), System.nanoTime() - t0, true);
        } catch (Exception e) {
            metrics.recordWrite(args.size(), System.nanoTime() - t0, false);
            log.warn("history flush failed ({} rows): {}", args.size(), e.getMessage());
        }
    }


    /** Retention: раз в час удаляем старше retentionDays. */
    /** Retention: при партиционировании удаляет HistoryPartitionManager через DROP PARTITION. */
    @Scheduled(fixedDelay = 3_600_000, initialDelay = 120_000)
    public void retention() {
        if (!props.isEnabled() || props.getRetentionDays() <= 0) return;
        if (partitionManager.isPartitioned()) {
            log.debug("history retention: таблица партиционирована — удаление через DROP PARTITION");
            return;
        }
        try {
            int n = jdbc.update("DELETE FROM tag_history WHERE ts < now() - (? || ' days')::interval",
                    String.valueOf(props.getRetentionDays()));
            metrics.retentionDeleted(n);
            if (n > 0) log.info("history retention: удалено {} строк старше {} дн.", n, props.getRetentionDays());
        } catch (Exception e) {
            log.warn("history retention: {}", e.getMessage());
        }
    }


    @PreDestroy
    public void shutdown() { flush(); }
}