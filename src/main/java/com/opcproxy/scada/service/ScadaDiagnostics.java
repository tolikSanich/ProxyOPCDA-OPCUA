package com.opcproxy.scada.service;

import com.opcproxy.scada.model.ScadaScreen;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Наблюдаемость SCADA (A10): метрики Micrometer + периодический SCADA-DIAG.
 *
 * <p>Счётчики накопительные (семантика Prometheus), gauge'ы БД обновляются
 * по расписанию, а не на каждый scrape — Prometheus не создаёт нагрузку на БД
 * (паттерн HistoryMetrics).
 *
 * <p>scada.eval.shapes / scada.delta.bytes — прямое доказательство инварианта
 * D1: при неизменных тегах прирост должен быть нулевым.
 */
@Slf4j
@Component
public class ScadaDiagnostics {

    private final ScadaScreenService screens;
    private final Timer evalTimer;
    private final Counter evalShapes;
    private final Counter deltaBytes;
    private final AtomicLong screenCount = new AtomicLong();
    private final AtomicLong shapeCount = new AtomicLong();
    private final AtomicLong brokenCount = new AtomicLong();

    public ScadaDiagnostics(MeterRegistry registry, ScadaScreenService screens) {
        this.screens = screens;
        this.evalTimer = Timer.builder("scada.eval.latency")
                .description("Латентность вычисления визуальных состояний фигур")
                .publishPercentileHistogram()
                .register(registry);
        this.evalShapes = Counter.builder("scada.eval.shapes")
                .description("Пересчитано фигур (доказательство O(изменившиеся теги))")
                .register(registry);
        this.deltaBytes = Counter.builder("scada.delta.bytes")
                .description("Объём дельт, отправленных клиенту")
                .register(registry);
        Gauge.builder("scada.screens", screenCount, AtomicLong::doubleValue)
                .description("Мнемосхем в БД").strongReference(true).register(registry);
        Gauge.builder("scada.shapes", shapeCount, AtomicLong::doubleValue)
                .description("Фигур во всех мнемосхемах").strongReference(true).register(registry);
        Gauge.builder("scada.broken.bindings", brokenCount, AtomicLong::doubleValue)
                .description("Битых привязок фигура→тег/объект").strongReference(true).register(registry);
    }

    /** Вызывается экраном на каждый отправленный пакет. */
    public void recordEval(int shapes, long nanos, int payloadBytes) {
        evalTimer.record(nanos, TimeUnit.NANOSECONDS);
        evalShapes.increment(shapes);
        deltaBytes.increment(Math.max(0, payloadBytes));
    }

    @Scheduled(initialDelay = 30_000, fixedDelay = 60_000)
    public void report() {
        try {
            List<ScadaScreen> all = screens.all();
            int shapes = 0;
            int broken = 0;
            for (ScadaScreen s : all) {
                shapes += screens.toDto(s).shapes().size();
                broken += screens.brokenBindings(s.getCode()).size();
            }
            screenCount.set(all.size());
            shapeCount.set(shapes);
            brokenCount.set(broken);
            log.info("SCADA-DIAG: экранов={} | фигур={} | битых привязок={} | "
                            + "пересчитано фигур всего={} | дельт байт={}",
                    all.size(), shapes, broken,
                    (long) evalShapes.count(), (long) deltaBytes.count());
            if (broken > 0) {
                log.warn("SCADA-DIAG: {} битых привязок — мнемосхемы показывают «нет данных». "
                        + "Отчёт: Экраны… → «Битые привязки».", broken);
            }
        } catch (Exception e) {
            log.warn("SCADA-DIAG failed: {}", e.getMessage());
        }
    }
}