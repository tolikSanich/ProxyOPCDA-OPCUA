package com.opcproxy.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.task.VirtualThreadTaskExecutor;

import java.util.concurrent.Executor;

/**
 * Пулы асинхронных операций (ТЗ §11.2.3).
 *
 * СОГЛАСОВАНО (Q-17): НЕ реализуем AsyncConfigurer — глобальный дефолтный пул @Async
 * (используется AuditService) остаётся стандартным для Spring Boot (на Java 21 это
 * виртуальные потоки). Специализированный пул для DCOM — только по имени бина.
 */
@Configuration
public class AsyncConfig {

    @Bean("opcdaTaskExecutor")
    public Executor opcdaTaskExecutor() {
        return new VirtualThreadTaskExecutor("opcda-async-");
    }
}