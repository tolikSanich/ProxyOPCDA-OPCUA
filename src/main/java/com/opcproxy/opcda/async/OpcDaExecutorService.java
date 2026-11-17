package com.opcproxy.opcda.async;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Единый пул виртуальных потоков для блокирующих DCOM-операций (ТЗ §11.2.1).
 *
 * Отличия от эскиза ТЗ:
 *  - ОДИН общий ScheduledExecutorService для таймаутов (ТЗ создавал новый на каждую
 *    операцию — утечка потоков при частых вызовах);
 *  - таймаут ЛОГИЧЕСКИЙ: completeExceptionally развязывает вызывающего, но сама задача
 *    в VT завершается физическим rpc.socketTimeout (JInteropConfig, 15 c) — поток не
 *    прерывается принудительно, т.к. DCOM-сокет нельзя безопасно прервать;
 *  - «простой слот» (согласовано): одна эксклюзивная операция на подключение.
 *    connect/reconnect/test — эксклюзивны (вторая получает отказ сразу).
 *    disconnect — фоновый, без слота (обязан выполняться всегда).
 */
@Slf4j
@Component
public class OpcDaExecutorService {

    /** Пул виртуальных потоков — блокировка на DCOM-вызове бесплатна. */
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    /** Общий шедулер таймаутов (один на все операции, виртуальный поток). */
    private final ScheduledExecutorService timeoutScheduler =
            Executors.newSingleThreadScheduledExecutor(r ->
                    Thread.ofVirtual().name("opcda-timeouts").unstarted(r));

    /** Активная эксклюзивная операция: connectionId -> имя операции. */
    private final Map<Long, String> activeOps = new ConcurrentHashMap<>();

    /** Логический таймаут connect/test/reconnect (ТЗ §11.9). 20 c > rpc.socketTimeout(15 c),
     *  чтобы медленный ProgID-режим (SMB-чтение реестра) не давал ложных таймаутов. */
    @Value("${app.opcda.operation-timeout-ms:20000}")
    private long operationTimeoutMs;

    /**
     * Эксклюзивная операция с таймаутом. Если операция для подключения уже идёт —
     * немедленный отказ (UI не блокируется и не плодит параллельные connect'ы).
     */
    public <T> CompletableFuture<T> submitExclusive(Long connectionId, String opName, Supplier<T> task) {
        String prev = activeOps.putIfAbsent(connectionId, opName);
        if (prev != null) {
            log.warn("[async:{}] rejected: '{}' уже выполняется для connection {}",
                    opName, prev, connectionId);
            return CompletableFuture.failedFuture(new IllegalStateException(
                    "Операция '" + prev + "' уже выполняется для подключения"));
        }
        return submitInternal(connectionId, opName, task, true);
    }
    /** Фоновая операция без слота и без таймаута (disconnect, старт поллера, browse, discovery). */
    public <T> CompletableFuture<T> submitBackground(Long connectionId, String opName, Supplier<T> task) {
        return submitInternal(connectionId, opName, task, false);
    }
    /** Фоновая операция без слота и без таймаута (disconnect, старт поллера). */
    private <T> CompletableFuture<T> submitInternal(Long connectionId, String opName,
                                                    Supplier<T> task, boolean exclusive) {
        AtomicReference<CompletableFuture<T>> self = new AtomicReference<>();
        CompletableFuture<T> future = new CompletableFuture<>();
        self.set(future);

        if (exclusive) {
            ScheduledFuture<?> timeout = timeoutScheduler.schedule(() ->
                            self.get().completeExceptionally(new TimeoutException(
                                    "Операция '" + opName + "' превысила " + operationTimeoutMs + " мс")),
                    operationTimeoutMs, TimeUnit.MILLISECONDS);
            future.whenComplete((r, t) -> timeout.cancel(false));
        }

        executor.execute(() -> {
            long start = System.currentTimeMillis();
            log.debug("[async:{}] started for connection {}", opName, connectionId);
            try {
                self.get().complete(task.get());
            } catch (Throwable e) {
                self.get().completeExceptionally(e);
            } finally {
                // P0-10: слот освобождаем ТОЛЬКО в finally самой задачи (физическое
                // завершение). При логическом таймауте DCOM-connect продолжает
                // выполняться — параллельный connect/reconnect стартовать нельзя.
                if (exclusive) {
                    activeOps.remove(connectionId);
                }
                log.debug("[async:{}] physical time {} ms", opName, System.currentTimeMillis() - start);
            }
        });
        return future;
    }


    /** Текущая операция подключения (для диагностики/UI-индикатора). */
    public String getActiveOp(Long connectionId) {
        return activeOps.get(connectionId);
    }

    @PreDestroy
    public void shutdown() {
        timeoutScheduler.shutdownNow();
        executor.shutdownNow();
    }
}