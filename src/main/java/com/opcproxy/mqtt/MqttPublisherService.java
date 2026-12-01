package com.opcproxy.mqtt;

import com.opcproxy.core.Quality;
import com.opcproxy.core.SubscriptionState;
import com.opcproxy.persistence.enums.DataType;
import com.opcproxy.persistence.repository.TagRepository;
import com.opcproxy.simulation.SimulationConfig;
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
import java.util.*;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;

/**
 * MQTT-публикатор значений тегов (ТЗ §5.5, §5.6).
 * <p>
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
    private volatile Set<String> publishedTagNames = new HashSet<>();
    private final MqttProperties props;
    private final TagRepository tagRepository;
    private final MqttMetrics metrics;
    // --- новые поля класса ---
    private final MqttSettingsApplier settingsApplier;

    /** Имя -> TagConf — для _status: узнать override родителя по имени. */
    private volatile Map<String, TagConf> tagConfigsByName = Map.of();

    /**
     * Монополия на жизненный цикл Paho-клиента: connect/restart/watchdog/shutdown.
     */
    private final Object clientMutex = new Object();
    /**
     * Защита от параллельных попыток коннекта (кнопка Save + watchdog).
     */
    private volatile boolean connecting = false;

    private record BufferedMessage(String topic, byte[] payload, int qos, boolean retained) {
    }

    /**
     * Буфер для batch-публикации (сообщения ждут отправки по расписанию).
     */
    private final ArrayBlockingQueue<BufferedMessage> batchBuffer;

    /**
     * Outbox для повторной отправки после реконнекта (при обрыве связи).
     */
    private final ArrayBlockingQueue<BufferedMessage> outbox;

    /**
     * Снапшот настроек публикации: tagId -> TagConf.
     */
    private record TagConf(String name, boolean publish,
                           Double deadband, boolean enabled,
                           String mqttTopicOverride, boolean useDefaultValue,
                           boolean simulated, String simulationMode,
                           DataType dataType) {
    }

    /**
     * Снапшот настроек публикации: tagId -> TagConf.
     * D4-фикс: volatile-ссылка, подменяемая ЦЕЛИКОМ. Раньше clear()+putAll()
     * оставляли окно, в котором onTagValueUpdated видел пустую карту и молча
     * терял сообщения (фрагмент этого фикса ошибочно попал в ServerStatusOpcUaService).
     */
    private volatile Map<Long, TagConf> tagConfigs = new ConcurrentHashMap<>();

    /**
     * Последнее опубликованное числовое значение (для deadband).
     */
    private final Map<Long, Double> lastPublishedNumeric = new ConcurrentHashMap<>();

    private volatile boolean running = true;
    private MqttClient client;

    public MqttPublisherService(MqttProperties props, TagRepository tagRepository,
                                TagRegistry tagRegistry, MqttMetrics metrics,
                                MqttSettingsApplier settingsApplier) {

        this.props = props;
        this.tagRepository = tagRepository;
        this.metrics = metrics;
        this.settingsApplier = settingsApplier;
        // Ёмкость outbox фиксируется на время жизни бина: переконфигурация
        // bufferCapacity меняет метрику/поведение новых сообщений, но не
        // пересоздаёт очередь (документированное ограничение варианта 1).
        this.batchBuffer = new ArrayBlockingQueue<>(Math.max(20_000, props.getBufferCapacity()));
        this.outbox = new ArrayBlockingQueue<>(props.getBufferCapacity());
    }


    // ------------------------------------------------------------------
    // Жизненный цикл
    // ------------------------------------------------------------------
    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        // P0-1: БД поверх yml ДО решения о запуске
        settingsApplier.loadFromDb();
        if (!props.isEnabled()) {
            log.info("MQTT publisher disabled (mqtt.enabled=false)");
            return;
        }
        metrics.updateBufferCapacity(props.getBufferCapacity());
        // Первый коннект — в фоновом ВТ (возвращаем закомментированный вызов,
        // но без блокировки): слушатели ApplicationReady идут последовательно в main,
        // блокировка на connect (до 10 с при лежащем брокере) тормозила старт OPC UA.
        // Watchdog ensureConnected() остаётся страховкой (первый тик — сразу после старта).
        Thread.ofVirtual().name("mqtt-initial-connect").start(this::connectClient);
    }

    /**
     * Единица подключения: создать Paho-клиент по ТЕКУЩИМ props и подключиться.
     * Ошибка первичного коннекта не пробрасывается: клиент закрывается,
     * this.client остаётся null — watchdog ensureConnected() будет ретраить.
     */
    private void connectClient() {
        synchronized (clientMutex) {
            if (client != null && client.isConnected()) return;
            connecting = true;
            MqttClient newClient = null;
            try {
                newClient = new MqttClient(props.getBroker(), props.getClientId(),
                        new MemoryPersistence());
                newClient.setCallback(this);

                MqttConnectOptions opts = new MqttConnectOptions();
                opts.setAutomaticReconnect(true);   // ретраи ПОСЛЕ первого успеха
                opts.setCleanSession(true);
                opts.setConnectionTimeout(10);
                opts.setKeepAliveInterval(60);
                if (props.getUsername() != null && !props.getUsername().isBlank()) {
                    opts.setUserName(props.getUsername());
                    opts.setPassword(props.getPassword() != null
                            ? props.getPassword().toCharArray() : new char[0]);
                }
                newClient.connect(opts);
                this.client = newClient;
                log.info("MQTT publisher connected to {} as '{}', base topic '{}'",
                        props.getBroker(), props.getClientId(), props.getBaseTopic());
            } catch (Exception e) {
                log.warn("MQTT broker {} недоступен ({}), повторит watchdog",
                        props.getBroker(), e.getMessage());
                closeQuietly(newClient);
                this.client = null;
            } finally {
                connecting = false;
            }
        }
    }

    /**
     * ТЗ §5.8 «переподключение брокера»: применить новые настройки НЕМЕДЛЕННО.
     * Paho после ручного disconnect() НЕ возобновляет automaticReconnect —
     * поэтому клиент пересоздаётся целиком (подхватятся и broker, и clientId).
     * Пакет в batchBuffer переживает рестарт; недоставленное уходит в outbox.
     */
    public void restartClient() {
        Thread.ofVirtual().name("mqtt-restart").start(() -> {
            synchronized (clientMutex) {
                stopClientLocked();
            }
            if (props.isEnabled()) {
                metrics.updateBufferCapacity(props.getBufferCapacity());
                connectClient();
            }
        });
    }

    /**
     * Сторож первичного коннекта (P0-1, дефект №2): Paho auto-reconnect не
     * работает, если НЕ БЫЛО ни одного успешного connect(). Без этого тика
     * брокер, лежавший при старте приложения, означал бы мёртвую публикацию
     * до рестарта. Заодно корректно гасит клиент при enabled=false из UI.
     */
    @Scheduled(fixedDelayString = "${app.mqtt.watchdog-interval-ms:10000}")
    public void ensureConnected() {
        if (!props.isEnabled()) {
            if (client != null) {
                synchronized (clientMutex) {
                    stopClientLocked();
                }
            }
            return;
        }
        if (connecting) return;
        if (client == null || !client.isConnected()) {
            // P1-6: connectClient() блокируется до 10 c на лежащем брокере —
            // уводим в ВТ, пул @Scheduled (=1 поток) не должен стоять в connect()
            Thread.ofVirtual().name("mqtt-watchdog-connect").start(this::connectClient);
        }
    }

    /**
     * Полный останов клиента под clientMutex (disconnect + close + null).
     */
    private void stopClientLocked() {
        MqttClient c = this.client;
        this.client = null;
        if (c != null) {
            try {
                if (c.isConnected()) c.disconnect();
            } catch (MqttException e) {
                log.debug("MQTT disconnect на остановке: {}", e.getMessage());
            }
            closeQuietly(c);
        }
    }

    private void closeQuietly(MqttClient c) {
        if (c == null) return;
        try {
            c.close();
        } catch (Exception ignore) { /* уже закрыт */ }
    }

    @PreDestroy
    public void shutdown() {
        running = false;
        synchronized (clientMutex) {
            stopClientLocked();
        }
        log.info("MQTT publisher остановлен");
    }
    /** Публикация виртуального _status тега в MQTT. */
    private void publishStatusTag(TagValueUpdatedEvent event) {
        String statusName = event.getTagName();
        String parentName = TagRegistry.parentNameOf(statusName);
        TagConf parentConf = tagConfigsByName.get(parentName);
        if (parentConf == null || !parentConf.useDefaultValue()) return; // P-Status: публикуем только если галочка стоит

        String topic = (parentConf.mqttTopicOverride() != null
                && !parentConf.mqttTopicOverride().isBlank())
                ? parentConf.mqttTopicOverride() + "_status"
                : props.getBaseTopic() + "/tags/" + statusName;

        byte[] payload = buildJson(statusName, event.getValue(), "Good",
                SubscriptionState.CONNECTED).getBytes(StandardCharsets.UTF_8);
        BufferedMessage msg = new BufferedMessage(topic, payload, props.getQos(), props.isRetain());
        if (!batchBuffer.offer(msg)) {
            metrics.recordMessageDropped();
            log.warn("MQTT batch buffer full, _status message dropped: {}", statusName);
        }
    }
    // ------------------------------------------------------------------
    // Событие: тег изменился (ТЗ §5.5, §5.6.4)
    // ------------------------------------------------------------------
    @EventListener
    public void onTagValueUpdated(TagValueUpdatedEvent event) {
        if (!props.isEnabled()) return;
        // === обработка виртуального _status тега ===
        if (event.getTagName() != null && com.opcproxy.tags.TagRegistry.isStatusTag(event.getTagName())) {
            publishStatusTag(event);
            return;
        }
        try {
            Long tagId = event.getTagId();
            Map<Long, TagConf> confs = this.tagConfigs;      // D4: один согласованный снимок
            TagConf conf = confs.get(tagId);
            if (conf == null || !conf.publish() || !conf.enabled()) return;
            Object value = event.getValue();
            String quality = event.getQuality() != null ? event.getQuality() : "Bad";
            Double numValue = null;
            // --- Deadband для числовых значений ---
            if (value instanceof Number num) {
                numValue = num.doubleValue();
                Double last = lastPublishedNumeric.get(tagId);
                if (last != null && conf.deadband() != null && conf.deadband() > 0
                        && Math.abs(numValue - last) <= conf.deadband()) {
                    return;
                }
            } else {
                lastPublishedNumeric.remove(tagId);
            }
            // D-DT: dataType передаётся для ISO-форматирования DATETIME
            byte[] payload = buildJson(conf.name(), value, quality,
                    event.getSubscriptionState(), conf.simulated(), conf.simulationMode(),
                    conf.dataType())
                    .getBytes(StandardCharsets.UTF_8);
            String topic = resolveTopic(conf);
            BufferedMessage msg = new BufferedMessage(topic, payload, props.getQos(), props.isRetain());
            if (!batchBuffer.offer(msg)) {
                metrics.recordMessageDropped();
                log.warn("MQTT batch buffer full, message dropped for tag: {}", conf.name());
            } else {
                // P2-2: база deadband обновляется только при реальной постановке в батч
                if (numValue != null) lastPublishedNumeric.put(tagId, numValue);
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
        if (!props.isEnabled()) return;
        MqttClient c = this.client;
        if (c == null || !c.isConnected()) return;

        // P0-9: дрен outbox при каждом тике, если непуст (страховка от «залипания»)
        if (!outbox.isEmpty()) drainOutbox(c);

        if (batchBuffer.isEmpty()) return;
        List<BufferedMessage> batch = new ArrayList<>();
        batchBuffer.drainTo(batch, props.getBatchSize());
        if (batch.isEmpty()) return;

        long startTime = System.currentTimeMillis();
        int successCount = 0, errorCount = 0;
        for (BufferedMessage msg : batch) {
            try {
                c.publish(msg.topic(), toMqtt(msg));
                successCount++;
                metrics.recordPublishSuccess();
            } catch (Exception e) {
                errorCount++;
                metrics.recordPublishError();
                if (!outbox.offer(msg)) {
                    outbox.poll();
                    outbox.offer(msg);
                }
                log.debug("MQTT publish failed for topic {}: {}", msg.topic(), e.getMessage());
            }
        }
        if (successCount > 0 || errorCount > 0) {
            metrics.recordPublishLatency(System.currentTimeMillis() - startTime);
            metrics.updateLastPublishTimestamp();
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
            Map<Long, TagConf> newById = new ConcurrentHashMap<>();
            Map<String, TagConf> newByName = new ConcurrentHashMap<>();
            for (TagRepository.MqttConf c : tagRepository.findMqttConfigs()) {
                String simMode = null;
                if (Boolean.TRUE.equals(c.getSimulated())) {
                    simMode = SimulationConfig.parse(c.getSimulationConfig()).mode().name();
                }
                TagConf conf = new TagConf(
                        c.getName(),
                        true,
                        c.getMqttDeadband() != null ? c.getMqttDeadband().doubleValue() : null,
                        true,
                        c.getMqttTopicOverride(),
                        Boolean.TRUE.equals(c.getUseDefaultValue()),
                        Boolean.TRUE.equals(c.getSimulated()),
                        simMode,
                        c.getDataType());
                newById.put(c.getId(), conf);
                newByName.put(c.getName(), conf);
            }
            this.tagConfigs = newById;
            this.tagConfigsByName = newByName;
            if (lastPublishedNumeric.size() > newById.size() * 2) {
                lastPublishedNumeric.keySet().retainAll(newById.keySet());
            }
            log.debug("MQTT tag-configs refreshed: {} tags", newById.size());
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
        // P0-9: дрен на ЛЮБОМ успешном коннекте. При ручном restartClient
        // Paho даёт reconnect=false, но outbox мог накопиться с прошлого раза.
        MqttClient c = this.client;
        if (c == null || !c.isConnected()) return;
        drainOutbox(c);
    }

    private void drainOutbox(MqttClient c) {
        int drained = 0;
        BufferedMessage msg;
        while ((msg = outbox.poll()) != null) {
            try {
                if (c.isConnected()) {
                    c.publish(msg.topic(), toMqtt(msg));
                    drained++;
                    metrics.recordPublishSuccess();
                } else {
                    outbox.offer(msg);
                    break;
                }
            } catch (Exception e) {
                log.warn("MQTT drain failed: {}", e.getMessage());
                metrics.recordPublishError();
                break;
            }
        }
        if (drained > 0) log.info("MQTT outbox drained: {} messages", drained);
        metrics.updateBufferSize(batchBuffer.size() + outbox.size());
    }
    private String buildJson(String tag, Object value, String quality,
                             SubscriptionState sub, boolean simulated, String simulationMode,
                             DataType dataType) {
        quality = Quality.of(quality).baseLabel();
        String v;
        if (value == null) {
            v = "null";
        } else if (dataType == DataType.DATETIME) {
            // D-DT: реестр хранит DATETIME как Long (epoch millis) → ISO-8601 в payload.
            // Подписчик получает читаемую дату, а не 1795838113000.
            Long ms = value instanceof Number n ? n.longValue() : null;
            v = ms != null ? "\"" + TS_FMT.format(Instant.ofEpochMilli(ms)) + "\"" : "null";
        } else if (value instanceof Number || value instanceof Boolean) {
            v = value.toString();
        } else if (value instanceof org.eclipse.milo.opcua.stack.core.types.builtin.DateTime dt) {
            v = "\"" + TS_FMT.format(dt.getJavaDate().toInstant()) + "\"";
        } else {
            v = "\"" + value.toString().replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
        }
        StringBuilder sb = new StringBuilder(128);
        sb.append("{\"tag\":\"").append(tag).append("\"")
                .append(",\"value\":").append(v)
                .append(",\"quality\":\"").append(quality).append("\"");
        if (sub != null) {
            sb.append(",\"subscription\":\"").append(sub.name()).append("\"");
        }
        if (simulated) {
            sb.append(",\"simulated\":true");
            if (simulationMode != null) {
                sb.append(",\"simulationMode\":\"").append(simulationMode).append("\"");
            }
        }
        sb.append(",\"timestamp\":\"").append(TS_FMT.format(Instant.now())).append("\"}");
        return sb.toString();
    }

    // Совместимость (_status — Boolean, dataType не нужен)
    private String buildJson(String tag, Object value, String quality, SubscriptionState sub) {
        return buildJson(tag, value, quality, sub, false, null, null);
    }

    private String buildJson(String tag, Object value, String quality) {
        return buildJson(tag, value, quality, null);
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