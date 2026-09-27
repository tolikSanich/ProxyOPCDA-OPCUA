package com.opcproxy.mqtt;

import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.enums.SourceType;
import com.opcproxy.persistence.repository.TagRepository;
import com.opcproxy.tags.TagRegistry;
import com.opcproxy.tags.TagValueUpdatedEvent;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.paho.client.mqttv3.*;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;

/**
 * MQTT-публикатор значений тегов (ТЗ §5.5, §5.6).
 *
 * Особенности реализации Этапа 1:
 * - Batch-публикация: события складываются в batchBuffer, отправляются пачками по расписанию.
 * - Deadband-фильтрация для числовых значений.
 * - Буферизация (outbox) при обрыве связи с авто-восстановлением.
 * - Интеграция с Micrometer через MqttMetrics.
 * - Периодический снапшот настроек тегов (config-refresh-ms).
 */
@Slf4j
@Service
public class MqttPublisherService implements MqttCallbackExtended {

    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ISO_INSTANT;

    private final MqttProperties props;
    private final TagRepository tagRepository;
    private final MqttMetrics metrics;

    private record BufferedMessage(String topic, byte[] payload, int qos, boolean retained) {}

    /** Буфер для batch-публикации (сообщения ждут отправки по расписанию). */
    private final ArrayBlockingQueue<BufferedMessage> batchBuffer = new ArrayBlockingQueue<>(5000);

    /** Outbox для повторной отправки после реконнекта (при обрыве связи). */
    private final ArrayBlockingQueue<BufferedMessage> outbox;

    /** Снапшот настроек публикации: tagId -> TagConf. */
    private record TagConf(String name, boolean publish, Double deadband, boolean enabled, String mqttTopicOverride) {}
    private final Map<Long, TagConf> tagConfigs = new ConcurrentHashMap<>();

    /** Последнее опубликованное числовое значение (для deadband). */
    private final Map<Long, Double> lastPublishedNumeric = new ConcurrentHashMap<>();

    private volatile boolean running = true;
    private MqttClient client;

    public MqttPublisherService(MqttProperties props, TagRepository tagRepository,
                                TagRegistry tagRegistry, MqttMetrics metrics) {
        this.props = props;
        this.tagRepository = tagRepository;
        this.metrics = metrics;
        this.outbox = new ArrayBlockingQueue<>(props.getBufferCapacity());
    }

    @PreDestroy
    public void shutdown() {
        running = false;
        if (client != null && client.isConnected()) {
            try {
                client.disconnect();
                client.close();
                log.info("MQTT client disconnected on shutdown");
            } catch (MqttException e) {
                log.warn("Error disconnecting MQTT on shutdown: {}", e.getMessage());
            }
        }
    }

    // ------------------------------------------------------------------
    // Жизненный цикл
    // ------------------------------------------------------------------
    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (!props.isEnabled()) {
            log.info("MQTT publisher disabled (mqtt.enabled=false)");
            return;
        }

        metrics.updateBufferCapacity(props.getBufferCapacity());

        try {
            client = new MqttClient(props.getBroker(), props.getClientId(), new MemoryPersistence());
            client.setCallback(this);

            MqttConnectOptions opts = new MqttConnectOptions();
            opts.setAutomaticReconnect(true);
            opts.setCleanSession(true);
            opts.setConnectionTimeout(10);
            opts.setKeepAliveInterval(60);

            if (props.getUsername() != null && !props.getUsername().isBlank()) {
                opts.setUserName(props.getUsername());
                opts.setPassword(props.getPassword() != null
                        ? props.getPassword().toCharArray() : new char[0]);
            }

            client.connect(opts);
            log.info("MQTT publisher connected to {} as '{}', base topic '{}'",
                    props.getBroker(), props.getClientId(), props.getBaseTopic());
        } catch (Exception e) {
            log.warn("MQTT broker {} unavailable ({}), automatic reconnect will retry",
                    props.getBroker(), e.getMessage());
        }

        refreshTagConfigs();
    }

    // ------------------------------------------------------------------
    // Событие: тег изменился (ТЗ §5.5, §5.6.4)
    // ------------------------------------------------------------------
    @EventListener
    public void onTagValueUpdated(TagValueUpdatedEvent event) {
        if (!props.isEnabled()) {
            return;
        }

        try {
            Long tagId = event.getTagId();
            TagConf conf = tagConfigs.get(tagId);
            if (conf == null || !conf.publish() || !conf.enabled()) return;

            Object value = event.getValue();
            String quality = event.getQuality() != null ? event.getQuality() : "Bad";

            // --- Deadband для числовых значений ---
            if (value instanceof Number num) {
                Double last = lastPublishedNumeric.get(tagId);
                if (last != null && conf.deadband() != null && conf.deadband() > 0
                        && Math.abs(num.doubleValue() - last) <= conf.deadband()) {
                    return;
                }
                lastPublishedNumeric.put(tagId, num.doubleValue());
            } else {
                lastPublishedNumeric.remove(tagId);
            }

            // Формируем payload и кладём в batchBuffer
            byte[] payload = buildJson(conf.name(), value, quality).getBytes(StandardCharsets.UTF_8);

            // ИСПОЛЬЗУЕМ ПЕРЕОПРЕДЕЛЕННЫЙ ТОПИК (Этап 4)
            String topic = resolveTopic(conf);

            BufferedMessage msg = new BufferedMessage(topic, payload, props.getQos(), props.isRetain());
            if (!batchBuffer.offer(msg)) {
                metrics.recordMessageDropped();
                log.warn("MQTT batch buffer full, message dropped for tag: {}", conf.name());
            } else {
                metrics.updateBufferSize(batchBuffer.size());
            }
        } catch (Exception e) {
            log.debug("MQTT onTagValueUpdated failed for tag {}: {}", event.getTagId(), e.getMessage());
        }
    }
    // НОВЫЙ МЕТОД: Разрешение топика с учетом переопределения
    private String resolveTopic(TagConf conf) {
        if (conf.mqttTopicOverride() != null && !conf.mqttTopicOverride().isBlank()) {
            return conf.mqttTopicOverride();
        }
        return props.getBaseTopic() + "/tags/" + conf.name();
    }
    //Чтобы UI мог запрашивать текущий статус подключения
    public boolean isConnected() {
        return client != null && client.isConnected();
    }
    // ------------------------------------------------------------------
    // Batch-публикация (ТЗ §5.6, оптимизация Этапа 1)
    // ------------------------------------------------------------------
    @Scheduled(fixedDelayString = "${app.mqtt.batch-interval-ms:100}")
    public void publishBatch() {
        if (!props.isEnabled() || batchBuffer.isEmpty()) {
            return;
        }

        // Если нет соединения — не пытаемся публиковать, ждём реконнекта
        if (client == null || !client.isConnected()) {
            return;
        }

        List<BufferedMessage> batch = new ArrayList<>();
        batchBuffer.drainTo(batch, props.getBatchSize());

        if (batch.isEmpty()) {
            return;
        }

        long startTime = System.currentTimeMillis();
        int successCount = 0;
        int errorCount = 0;

        for (BufferedMessage msg : batch) {
            try {
                client.publish(msg.topic(), toMqtt(msg));
                successCount++;
                metrics.recordPublishSuccess();
            } catch (Exception e) {
                errorCount++;
                metrics.recordPublishError();
                // Возвращаем в outbox для повторной отправки после реконнекта
                if (!outbox.offer(msg)) {
                    outbox.poll();   // discard oldest при переполнении outbox
                    outbox.offer(msg);
                }
                log.debug("MQTT publish failed for topic {}: {}", msg.topic(), e.getMessage());
            }
        }

        long duration = System.currentTimeMillis() - startTime;
        if (successCount > 0 || errorCount > 0) {
            metrics.recordPublishLatency(duration);
            metrics.updateLastPublishTimestamp();
            log.debug("MQTT batch: published {} messages in {} ms (errors: {})",
                    successCount, duration, errorCount);
        }

        metrics.updateBufferSize(batchBuffer.size());
    }

    // ------------------------------------------------------------------
    // Периодическое обновление снапшота настроек тегов
    // ------------------------------------------------------------------
    @Scheduled(fixedDelayString = "${app.mqtt.config-refresh-ms:5000}")
    public void refreshTagConfigs() {
        if (!props.isEnabled()) return;

        try {
            Map<Long, TagConf> newConfigs = new ConcurrentHashMap<>();
            for (Tag t : tagRepository.findAll()) {
                if (t.getSourceType() == SourceType.CALC && !Boolean.TRUE.equals(t.getEnabled())) {
                    continue;
                }
                newConfigs.put(t.getId(), new TagConf(
                        t.getName(),
                        Boolean.TRUE.equals(t.getPublishMqtt()),
                        t.getMqttDeadband() != null ? t.getMqttDeadband().doubleValue() : null,
                        Boolean.TRUE.equals(t.getEnabled()),
                        t.getMqttTopicOverride() // <-- ДОБАВИТЬ
                ));
            }
            tagConfigs.clear();
            tagConfigs.putAll(newConfigs);
            log.debug("MQTT tag-configs refreshed: {} tags", newConfigs.size());
        } catch (Exception e) {
            log.debug("MQTT tag-config refresh failed: {}", e.getMessage());
        }
    }
    // ------------------------------------------------------------------
    // Вспомогательные методы
    // ------------------------------------------------------------------
    private MqttMessage toMqtt(BufferedMessage m) {
        MqttMessage mm = new MqttMessage(m.payload());
        mm.setQos(m.qos());
        mm.setRetained(m.retained());
        return mm;
    }

    @Override
    public void connectComplete(boolean reconnect, String serverURI) {
        log.info("MQTT connectComplete (reconnect={}) to {}", reconnect, serverURI);
        if (!reconnect) {
            return;   // при первом старте outbox пуст
        }
        // Дренаж outbox'а после восстановления связи
        int drained = 0;
        BufferedMessage msg;
        while ((msg = outbox.poll()) != null) {
            try {
                if (client != null && client.isConnected()) {
                    client.publish(msg.topic(), toMqtt(msg));
                    drained++;
                    metrics.recordPublishSuccess();
                } else {
                    // Соединение снова порвалось — возвращаем в outbox и выходим
                    outbox.offer(msg);
                    break;
                }
            } catch (Exception e) {
                log.warn("MQTT drain failed: {}", e.getMessage());
                metrics.recordPublishError();
                break;
            }
        }
        if (drained > 0) {
            log.info("MQTT outbox drained: {} messages after reconnect", drained);
        }
        metrics.updateBufferSize(batchBuffer.size() + outbox.size());
    }

    /** Компактный JSON без внешних зависимостей. */
    private String buildJson(String tag, Object value, String quality) {
        String v = value == null ? "null"
                : value instanceof Number || value instanceof Boolean
                ? value.toString()
                : "\"" + value.toString()
                .replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
        return "{\"tag\":\"" + tag + "\",\"value\":" + v
                + ",\"quality\":\"" + quality + "\""
                + ",\"timestamp\":\"" + TS_FMT.format(Instant.now()) + "\"}";
    }

    // ------------------------------------------------------------------
    // MqttCallback
    // ------------------------------------------------------------------
    @Override
    public void connectionLost(Throwable cause) {
        log.warn("MQTT connection lost: {} — automatic reconnect in progress",
                cause != null ? cause.getMessage() : "unknown");
    }

    @Override
    public void messageArrived(String topic, MqttMessage message) {
        // шлюз только публикует; подписок нет
    }

    @Override
    public void deliveryComplete(IMqttDeliveryToken token) {
        // no-op
    }
}