// src/main/java/com/opcproxy/mqtt/MqttMetrics.java
package com.opcproxy.mqtt;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Метрики MQTT-публикатора (ТЗ §5.6, Этап 1).
 * Экспортируются через Micrometer в Prometheus.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MqttMetrics {

    private final MeterRegistry registry;

    private Counter publishSuccessCounter;
    private Counter publishErrorCounter;
    private Counter messagesDroppedCounter;
    private Timer publishLatencyTimer;

    private final AtomicInteger bufferSize = new AtomicInteger(0);
    private final AtomicInteger bufferCapacity = new AtomicInteger(0);
    private final AtomicLong lastPublishTimestamp = new AtomicLong(0);

    @PostConstruct
    public void init() {
        publishSuccessCounter = Counter.builder("mqtt.publish.success")
                .description("Number of successful MQTT message publications")
                .register(registry);

        publishErrorCounter = Counter.builder("mqtt.publish.error")
                .description("Number of failed MQTT message publications")
                .register(registry);

        messagesDroppedCounter = Counter.builder("mqtt.messages.dropped")
                .description("Number of messages dropped due to buffer overflow")
                .register(registry);

        publishLatencyTimer = Timer.builder("mqtt.publish.latency")
                .description("Latency of MQTT batch publication")
                .register(registry);

        Gauge.builder("mqtt.buffer.size", bufferSize, AtomicInteger::get)
                .description("Current number of messages in MQTT buffers")
                .register(registry);

        Gauge.builder("mqtt.buffer.capacity", bufferCapacity, AtomicInteger::get)
                .description("Maximum capacity of MQTT buffer")
                .register(registry);

        Gauge.builder("mqtt.last.publish.timestamp", lastPublishTimestamp, AtomicLong::get)
                .description("Timestamp of last successful MQTT batch publication (epoch millis)")
                .register(registry);

        log.info("✅ MQTT метрики инициализированы");
    }

    public void recordPublishSuccess() {
        publishSuccessCounter.increment();
    }

    public void recordPublishError() {
        publishErrorCounter.increment();
    }

    public void recordMessageDropped() {
        messagesDroppedCounter.increment();
    }

    public void recordPublishLatency(long durationMs) {
        publishLatencyTimer.record(java.time.Duration.ofMillis(durationMs));
    }

    public void updateBufferSize(int size) {
        bufferSize.set(size);
    }

    public void updateBufferCapacity(int capacity) {
        bufferCapacity.set(capacity);
    }

    public void updateLastPublishTimestamp() {
        lastPublishTimestamp.set(System.currentTimeMillis());
    }
    /**
     * Получить текущую сводную статистику для REST API и UI.
     */
    public MqttStatistics getStatistics() {
        return new MqttStatistics(
                (long) publishSuccessCounter.count(),
                (long) publishErrorCounter.count(),
                (long) messagesDroppedCounter.count(),
                bufferSize.get(),
                bufferCapacity.get(),
                lastPublishTimestamp.get(),
                publishLatencyTimer.mean(java.util.concurrent.TimeUnit.MILLISECONDS)
        );
    }

    /**
     * DTO для передачи статистики MQTT.
     */
    public record MqttStatistics(
            long publishSuccessCount,
            long publishErrorCount,
            long messagesDroppedCount,
            int currentBufferSize,
            int bufferCapacity,
            long lastPublishTimestamp,
            double avgPublishLatencyMs
    ) {}
}