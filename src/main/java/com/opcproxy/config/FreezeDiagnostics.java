package com.opcproxy.config;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Диагностика зависаний UI после обрыва DCOM.
 *
 * <p>1) На старте проверяет, какой JIComServer реально загружен (target/classes
 * или стоковый jar) и есть ли в нём ReentrantLock вместо synchronized-mutex.
 * <p>2) Watchdog на ПЛАТФОРМЕННОМ потоке каждые 2 с запускает probe-виртуальный
 * поток. Если probe не получает carrier за 5 с — виртуальные потоки голодают
 * (пиннинг внутри synchronized/native) и watchdog снимает полный дамп потоков
 * в logs/freeze-<epoch>.txt. Дамп не чаще раза в минуту.
 */
@Slf4j
@Component
public class FreezeDiagnostics {

    private static final long PROBE_PERIOD_MS = 2_000;
    private static final long PROBE_TIMEOUT_MS = 5_000;
    private static final long DUMP_COOLDOWN_MS = 60_000;

    /** Платформенный поток: не зависит от carrier-ов VT и переживает их голодание. */
    private final ScheduledExecutorService watchdog =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "freeze-watchdog");
                t.setDaemon(true);
                return t;
            });

    private volatile long lastDumpAt;

    @PostConstruct
    void start() {
        checkJComServerPatch();
        watchdog.scheduleWithFixedDelay(this::probe,
                PROBE_PERIOD_MS, PROBE_PERIOD_MS, TimeUnit.MILLISECONDS);
        log.info("FreezeDiagnostics: watchdog запущен (probe {} мс, timeout {} мс); "
                + "дампы голодания VT → logs/freeze-*.txt", PROBE_PERIOD_MS, PROBE_TIMEOUT_MS);
    }

    @PreDestroy
    void stop() {
        watchdog.shutdownNow();
    }

    /** Какой JIComServer загружен и применён ли патч mutex → ReentrantLock. */
    private void checkJComServerPatch() {
        try {
            Class<?> c = Class.forName("org.jinterop.dcom.core.JIComServer");
            String source = String.valueOf(c.getProtectionDomain().getCodeSource());
            boolean hasLock = false;
            for (Field f : c.getDeclaredFields()) {
                if (ReentrantLock.class.isAssignableFrom(f.getType())) {
                    hasLock = true;
                    break;
                }
            }
            if (hasLock) {
                log.info("FreezeDiagnostics: JIComServer с ReentrantLock (патч активен), source={}", source);
            } else {
                log.warn("FreezeDiagnostics: JIComServer БЕЗ ReentrantLock (стоковый synchronized), "
                        + "source={} — DCOM-вызовы пиннят carrier. Примените патч JIComServer "
                        + "или держите spring.threads.virtual.enabled=false", source);
            }
        } catch (Throwable t) {
            log.warn("FreezeDiagnostics: проверка JIComServer недоступна: {}", t.toString());
        }
    }

    /** Probe: виртуальный поток должен стартовать почти мгновенно. */
    private void probe() {
        CountDownLatch done = new CountDownLatch(1);
        long t0 = System.nanoTime();
        try {
            Thread.ofVirtual().name("freeze-probe").start(done::countDown);
        } catch (Throwable t) {
            log.warn("FreezeDiagnostics: не удалось создать probe-VT: {}", t.toString());
            return;
        }
        boolean started;
        try {
            started = done.await(PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return;
        }
        long ms = (System.nanoTime() - t0) / 1_000_000;
        if (started) {
            if (ms > 1_000) {
                log.warn("FreezeDiagnostics: probe-VT стартовал через {} мс — carrier-ы заняты", ms);
            }
            return;
        }
        log.warn("FreezeDiagnostics: probe-VT не получил carrier за {} мс — "
                + "голодание виртуальных потоков, снимаю дамп", PROBE_TIMEOUT_MS);
        dump();
    }

    /** Полный дамп потоков с мониторами/синхронизаторами в файл. */
    private void dump() {
        long now = System.currentTimeMillis();
        if (now - lastDumpAt < DUMP_COOLDOWN_MS) {
            return;
        }
        lastDumpAt = now;
        try {
            ThreadMXBean bean = ManagementFactory.getThreadMXBean();
            ThreadInfo[] infos = bean.dumpAllThreads(true, true);
            StringBuilder sb = new StringBuilder(64 * 1024);
            sb.append("Freeze dump ").append(Instant.ofEpochMilli(now)).append('\n');
            for (ThreadInfo ti : infos) {
                sb.append(ti).append('\n');
            }
            Path dir = Path.of("logs");
            Files.createDirectories(dir);
            Path file = dir.resolve("freeze-" + now + ".txt");
            Files.writeString(file, sb.toString());
            log.warn("FreezeDiagnostics: дамп сохранён: {} ({} потоков)",
                    file.toAbsolutePath(), infos.length);
        } catch (Exception e) {
            log.error("FreezeDiagnostics: не удалось записать дамп: {}", e.toString());
        }
    }
}