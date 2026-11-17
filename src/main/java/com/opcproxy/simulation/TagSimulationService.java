package com.opcproxy.simulation;

import com.opcproxy.opcda.async.TagConfigChangedEvent;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.enums.DataType;
import com.opcproxy.persistence.repository.TagRepository;
import com.opcproxy.tags.TagRegistry;
import com.opcproxy.tags.TagUpdateSource;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.*;

/**
 * P0-22: генератор значений для тегов с simulated=true.
 *
 * <p>Мини-ТЗ п.4: BOOLEAN поддерживает два режима:
 * <ul>
 *   <li>CONSTANT — значение из ComboBox true/false;</li>
 *   <li>RANDOM — честная «монетка» (50/50) каждые periodMs.</li>
 * </ul>
 * RAMP для Boolean (легаси-конфиг) деградирует в попеременное переключение.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TagSimulationService {

    private static final int MIN_PERIOD_MS = 100;

    private final TagRepository tagRepository;
    private final TagRegistry tagRegistry;

    private final Map<Long, ScheduledFuture<?>> tasks = new ConcurrentHashMap<>();
    private final Map<Long, Double> rampState = new ConcurrentHashMap<>();
    private ScheduledExecutorService scheduler;

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (scheduler != null) return;
        scheduler = Executors.newScheduledThreadPool(2, r ->
                Thread.ofVirtual().name("tag-sim-", 0).unstarted(r));
        try {
            tagRepository.findAll().stream()
                    .filter(t -> Boolean.TRUE.equals(t.getSimulated()))
                    .forEach(this::schedule);
            log.info("✅ TagSimulationService started: {} simulated tag(s)", tasks.size());
        } catch (Exception e) {
            log.error("TagSimulationService.start() failed (симуляция выключена до рестарта): {}",
                    e.getMessage());
        }
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onConfigChanged(TagConfigChangedEvent e) {
        if (scheduler == null) return;
        if (e.tagId() != null) {
            cancel(e.tagId());
            tagRepository.findById(e.tagId())
                    .filter(t -> Boolean.TRUE.equals(t.getSimulated()))
                    .ifPresent(this::schedule);
        } else {
            cancelAll();
            tagRepository.findAll().stream()
                    .filter(t -> Boolean.TRUE.equals(t.getSimulated()))
                    .forEach(this::schedule);
        }
    }

    private void schedule(Tag tag) {
        if (tag.getId() == null) return;
        SimulationConfig cfg = SimulationConfig.parse(tag.getSimulationConfig());
        long period = Math.max(MIN_PERIOD_MS, cfg.periodMs() != null ? cfg.periodMs() : 1000L);
        String quality = tag.getSimulationQualityMode() == SimulationQualityMode.GOOD_MARKER
                ? "Good" : "Uncertain_Substituted";
        DataType dt = tag.getDataType();
        try {
            ScheduledFuture<?> f = scheduler.scheduleAtFixedRate(
                    () -> tick(tag.getId(), cfg, dt, quality), 0, period, TimeUnit.MILLISECONDS);
            tasks.put(tag.getId(), f);
            log.debug("Simulation scheduled: tag='{}' mode={} period={}ms type={}",
                    tag.getName(), cfg.mode(), period, dt);
        } catch (Exception ex) {
            log.warn("Simulation schedule failed for '{}': {}", tag.getName(), ex.getMessage());
        }
    }

    private void tick(Long tagId, SimulationConfig cfg, DataType dt, String quality) {
        try {
            boolean bool = dt == DataType.BOOLEAN;
            Object raw = switch (cfg.mode()) {
                case CONSTANT -> parseLiteral(cfg.value());
                case RANDOM -> {
                    if (bool) yield ThreadLocalRandom.current().nextBoolean();
                    double min = cfg.min() != null ? cfg.min() : 0.0;
                    double max = cfg.max() != null ? cfg.max() : 100.0;
                    yield min + ThreadLocalRandom.current().nextDouble() * (max - min);
                }
                case RAMP -> {
                    double min = cfg.min() != null ? cfg.min() : 0.0;
                    double max = cfg.max() != null ? cfg.max() : 100.0;
                    if (bool) {
                        // Легаси RAMP для Boolean → попеременное переключение
                        double cur = rampState.getOrDefault(tagId, 0.0);
                        double next = cur >= 1.0 ? 0.0 : 1.0;
                        rampState.put(tagId, next);
                        yield next >= 1.0;
                    }
                    double cur = rampState.getOrDefault(tagId, min);
                    double step = (max - min) / 20.0;
                    double next = cur + step;
                    if (next > max) next = min;
                    rampState.put(tagId, next);
                    yield next;
                }
            };
            Object value = castToType(raw, dt);
            tagRegistry.updateTagValue(tagId, value, quality, Instant.now(), TagUpdateSource.SIMULATION);
        } catch (Throwable t) {
            log.debug("Simulation tick({}) failed: {}", tagId, t.getMessage());
        }
    }

    /** Приведение к типу тега: Boolean/Number/String → целевой DataType. */
    private Object castToType(Object raw, DataType type) {
        if (raw == null || type == null) return raw;
        if (type == DataType.STRING) return String.valueOf(raw);

        double d;
        if (raw instanceof Boolean b) {
            if (type == DataType.BOOLEAN) return b;
            d = b ? 1.0 : 0.0;
        } else if (raw instanceof Number n) {
            d = n.doubleValue();
        } else if (raw instanceof String s) {
            if (type == DataType.BOOLEAN) return Boolean.parseBoolean(s.trim());
            try { d = Double.parseDouble(s.trim()); }
            catch (NumberFormatException e) { return s; }
        } else {
            return raw;
        }

        return switch (type) {
            case BOOLEAN -> d != 0;
            case INT16, UINT16, INT32, UINT32 -> (int) d;
            case BYTE, SBYTE -> (byte) d;
            case FLOAT -> (float) d;
            case DOUBLE -> d;
            default -> d;
        };
    }

    private Object parseLiteral(String s) {
        if (s == null || s.isBlank()) return null;
        String v = s.trim();
        if ("true".equalsIgnoreCase(v)) return Boolean.TRUE;
        if ("false".equalsIgnoreCase(v)) return Boolean.FALSE;
        try {
            if (v.contains(".") || v.contains("e") || v.contains("E")) return Double.parseDouble(v);
            return Long.parseLong(v);
        } catch (NumberFormatException e) { return v; }
    }

    private void cancel(Long tagId) {
        ScheduledFuture<?> f = tasks.remove(tagId);
        if (f != null) f.cancel(false);
        rampState.remove(tagId);
    }

    private void cancelAll() {
        tasks.values().forEach(f -> f.cancel(false));
        tasks.clear();
        rampState.clear();
    }

    @PreDestroy
    public void shutdown() {
        cancelAll();
        if (scheduler != null) { scheduler.shutdownNow(); scheduler = null; }
        log.info("TagSimulationService stopped");
    }
}