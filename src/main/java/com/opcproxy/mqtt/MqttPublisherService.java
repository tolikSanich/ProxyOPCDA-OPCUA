package com.opcproxy.mqtt;

import com.opcproxy.core.Quality;
import com.opcproxy.core.SubscriptionState;
import com.opcproxy.mqtt.outbox.MqttOutboxStore;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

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
    /** Дисковый буфер: переживает рестарт, вытеснение старейших при переполнении. */
    private final MqttOutboxStore diskOutbox;

    /** Имя -> TagConf — для _status: узнать override родителя по имени. */
    private volatile Map<String, TagConf> tagConfigsByName = Map.of();

    /**
     * Монополия на жизненный цикл Paho-клиента: connect/restart/watchdog/shutdown.
     */
    private final Object clientMutex = new Object();
    /**
     * Защита от параллельных попыток коннекта (кнопка Save + watchdog).
     */
    /** Один коннект в полёте: CAS вместо volatile — иначе watchdog плодит потоки. */
    private final AtomicBoolean connecting = new AtomicBoolean(false);

    /** Троттлинг лога обрыва: шторм не должен заливать диск. */
    private final AtomicLong lastConnLostLogAt = new AtomicLong();
    private final AtomicLong connLostSinceLog = new AtomicLong();
    /** Троттлинг сводки дискового буфера: при обрыве pending>0 держится часами. */
    private final AtomicLong lastOutboxLogAt = new AtomicLong();
    /** Последняя увиденная глубина — для мгновенного лога «очередь разобрана». */
    private volatile long lastPendingSeen = -1;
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
                                MqttSettingsApplier settingsApplier, MqttOutboxStore diskOutbox) {

        this.props = props;
        this.tagRepository = tagRepository;
        this.metrics = metrics;
        this.settingsApplier = settingsApplier;
        // Ёмкость outbox фиксируется на время жизни бина: переконфигурация
        // bufferCapacity меняет метрику/поведение новых сообщений, но не
        // пересоздаёт очередь (документированное ограничение варианта 1).
        this.batchBuffer = new ArrayBlockingQueue<>(Math.max(20_000, props.getBufferCapacity()));
        this.outbox = new ArrayBlockingQueue<>(props.getBufferCapacity());
        this.diskOutbox = diskOutbox;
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
     *
     * <p>TLS: схема ssl:// (mqtts:// нормализуется) → SSLSocketFactory из
     * app.mqtt.tls. Отказ построения фабрики = ОТКАЗ коннекта: молча падать
     * на plaintext нельзя (fail-closed, ТЗ §5.10).
     *
     * <p>Ошибка первичного коннекта не пробрасывается: клиент закрывается,
     * this.client остаётся null — watchdog ensureConnected() будет ретраить.
     */
    private void connectClient() {
        synchronized (clientMutex) {
            if (client != null && client.isConnected()) return;
            connecting.set(true);
            MqttClient newClient = null;
            String url = MqttTlsSupport.normalizeUrl(props.getBroker());
            boolean tls = MqttTlsSupport.isTls(url);
            try {
                newClient = new MqttClient(url, props.getClientId(), new MemoryPersistence());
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
                if (tls) {
                    // Бросит исключение при неверном truststore/keystore —
                    // коннект не состоится, plaintext-фолбэка нет.
                    opts.setSocketFactory(MqttTlsSupport.socketFactory(props.getTls()));
                }
                newClient.connect(opts);
                this.client = newClient;
                log.info("MQTT publisher connected to {} as '{}', base topic '{}' (TLS={})",
                        url, props.getClientId(), props.getBaseTopic(), tls);
            } catch (Exception e) {
                log.warn("MQTT broker {} недоступен ({}), повторит watchdog", url, e.getMessage());
                if (tls) {
                    log.error("MQTT TLS: коннект к {} не удался — {}. Проверьте "
                                    + "app.mqtt.tls.trust-store (CA брокера), совпадение имени хоста "
                                    + "с SAN сертификата и срок действия. Plaintext НЕ используется.",
                            url, e.getMessage());
                }
                closeQuietly(newClient);
                this.client = null;
            } finally {
                connecting.set(false);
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
     * Сторож коннекта: единственный владелец переподключения.
     * Paho automaticReconnect выключен, поэтому после обрыва клиент мёртв
     * и пересоздаётся здесь — один экземпляр, один clientId.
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
        if (connecting.get()) {
            return;
        }
        if (client == null || !client.isConnected()) {
            // connect блокируется до 10 с на лежащем брокере — уводим в ВТ
            Thread.ofVirtual().name("mqtt-watchdog-connect").start(this::connectClient);
        }
    }

    /**
     * Полный останов клиента под clientMutex.
     * disconnectForcibly(0,0,false) — без ожидания и без DISCONNECT-пакета:
     * «мягкий» disconnect на мёртвом сокете висел до таймаута и оставлял
     * поток реконнекта живым.
     */
    private void stopClientLocked() {
        MqttClient c = this.client;
        this.client = null;
        if (c != null) {
            try {
                if (c.isConnected()) {
                    c.disconnectForcibly(0L, 0L, false);
                }
            } catch (Exception e) {
                log.debug("MQTT forcible disconnect на остановке: {}", e.getMessage());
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
        // Недоставленное из RAM — на диск, чтобы пережило рестарт JVM.
        // Порядок важен: outbox содержит БОЛЕЕ СТАРЫЕ сообщения, чем batchBuffer.
        int saved = 0;
        BufferedMessage m;
        while ((m = outbox.poll()) != null) {
            persist(m, MqttOutboxStore.Kind.VALUE);
            saved++;
        }
        while ((m = batchBuffer.poll()) != null) {
            persist(m, MqttOutboxStore.Kind.VALUE);
            saved++;
        }
        diskOutbox.flush();
        log.info("MQTT publisher остановлен, на диск сохранено={}", saved);
    }
    /** Публикация виртуального _status тега в MQTT. */
    /** Публикация виртуального _status тега в MQTT. */
    private void publishStatusTag(TagValueUpdatedEvent event) {
        String statusName = event.getTagName();
        String parentName = TagRegistry.parentNameOf(statusName);
        TagConf parentConf = tagConfigsByName.get(parentName);
        if (parentConf == null || !parentConf.useDefaultValue()) return; // P-Status: только если галочка стоит

        String topic = (parentConf.mqttTopicOverride() != null
                && !parentConf.mqttTopicOverride().isBlank())
                ? parentConf.mqttTopicOverride() + "_status"
                : props.getBaseTopic() + "/tags/" + statusName;
        byte[] payload = buildJson(statusName, event.getValue(), "Good",
                SubscriptionState.CONNECTED).getBytes(StandardCharsets.UTF_8);
        BufferedMessage msg = new BufferedMessage(topic, payload, props.getQos(), props.isRetain());
        if (!batchBuffer.offer(msg)) {
            // Переполнение RAM-батча — на диск, а не в потерю
            persist(msg, MqttOutboxStore.Kind.VALUE);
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
                // Переполнение RAM-батча (типично при обрыве брокера) — на диск, а не в потерю.
                // База deadband при этом НЕ обновляется: значение не опубликовано,
                // следующее отличие от последнего опубликованного снова пройдёт фильтр.
                persist(msg, MqttOutboxStore.Kind.VALUE);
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
        int successCount = 0, errorCount = 0, buffered = 0;
        for (int i = 0; i < batch.size(); i++) {
            BufferedMessage msg = batch.get(i);
            try {
                c.publish(msg.topic(), toMqtt(msg));
                successCount++;
                metrics.recordPublishSuccess();
            } catch (Exception e) {
                errorCount++;
                metrics.recordPublishError();
                log.debug("MQTT publish failed for topic {}: {}", msg.topic(), e.getMessage());
                // ФИКС: раньше при переполнении outbox вызывался outbox.poll() —
                // вытеснялось старейшее недоставленное сообщение, а повторный
                // offer мог снова вернуть false. Теперь недоставленное уходит
                // на диск: RAM не вытесняется, потери учитываются в persist().
                persist(msg, MqttOutboxStore.Kind.VALUE);
                buffered++;
                // Брокер отвалился посреди пачки — остаток не мучаем публикацией,
                // сохраняем в исходном порядке и выходим до следующего тика.
                if (!c.isConnected()) {
                    for (int j = i + 1; j < batch.size(); j++) {
                        persist(batch.get(j), MqttOutboxStore.Kind.VALUE);
                        buffered++;
                    }
                    break;
                }
            }
        }
        if (successCount > 0 || errorCount > 0) {
            metrics.recordPublishLatency(System.currentTimeMillis() - startTime);
            metrics.updateLastPublishTimestamp();
        }
        if (buffered > 0) {
            log.debug("MQTT publishBatch: отправлено={}, ошибок={}, на диск={}",
                    successCount, errorCount, buffered);
        }
        // ФИКС: та же семантика, что в drainOutbox — суммарный RAM-буфер
        metrics.updateBufferSize(batchBuffer.size() + outbox.size());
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
// ==================================================================
// Дисковый outbox (переживает рестарт)
// ==================================================================

    /** Положить сообщение на диск. Точка замены прежней потери. */
    private void persist(BufferedMessage m, MqttOutboxStore.Kind kind) {
        boolean ok = diskOutbox.append(m.topic(), m.qos(), m.retained(), m.payload(), kind, m.topic());
        if (!ok) {
            metrics.recordMessageDropped();
            log.warn("MQTT: сообщение потеряно (дисковый буфер недоступен), topic={}", m.topic());
        }
    }

    /** Дрен дискового буфера: пачками, ack только по фактически доставленным. */
    /** Дрен дискового буфера: пачками, ack только по фактически доставленным. */
    private int drainDiskOutbox(MqttClient c) {
        if (c == null || !c.isConnected()) {
            return 0;
        }
        int sent = 0;
        int rounds = 0;
        int batchSize = Math.max(1, props.getBatchSize());
        while (rounds++ < 64) {
            List<MqttOutboxStore.Record> recs = diskOutbox.peek(batchSize);
            if (recs.isEmpty()) {
                break;
            }
            long lastOk = -1;
            for (MqttOutboxStore.Record r : recs) {
                try {
                    BufferedMessage m = new BufferedMessage(r.topic(), r.payload(), r.qos(), r.retained());
                    c.publish(m.topic(), toMqtt(m));
                    lastOk = r.seq();
                    sent++;
                    metrics.recordPublishSuccess();
                } catch (Exception e) {
                    log.warn("MQTT disk-outbox: остановка на seq={} topic={}: {}",
                            r.seq(), r.topic(), e.getMessage());
                    metrics.recordPublishError();
                    break;
                }
            }
            // Часовой -1, поэтому >= 0: при seq == 0 прежняя проверка «> 0»
            // не подтверждала доставку и не выходила из цикла — peek возвращал
            // те же записи, подписчик получал дубликаты до 64 раз за тик.
            if (lastOk >= 0) {
                diskOutbox.ack(lastOk);
            }
            if (lastOk < 0 || !c.isConnected()) {
                break;
            }
        }
        return sent;
    }

    /**
     * Независимый тик дискового буфера: fsync + дрен + сводка.
     * Не зависит от publishBatch — работает даже когда RAM-батч пуст.
     *
     * <p>Сводка троттлится: при лежащем брокере pending>0 держится часами,
     * и безусловный INFO каждые 2 с давал 43 тыс. строк в сутки. Исключение —
     * момент полного разбора очереди: он логируется сразу.
     */
    @Scheduled(fixedDelayString = "${app.mqtt.outbox.watch-interval-ms:2000}")
    public void outboxWatch() {
        if (!props.isEnabled()) {
            return;
        }
        diskOutbox.flush();
        MqttClient c = this.client;
        int sent = (c != null && c.isConnected()) ? drainDiskOutbox(c) : 0;
        MqttOutboxStore.Stats st = diskOutbox.stats();
        long pending = st.pendingEstimate();
        metrics.updateBufferSize(batchBuffer.size() + outbox.size());

        boolean justDrained = pending == 0 && lastPendingSeen > 0;
        long now = System.currentTimeMillis();
        boolean due = now - lastOutboxLogAt.get() >= 30_000;
        if ((sent > 0 || pending > 0 || justDrained) && (due || justDrained)) {
            lastOutboxLogAt.set(now);
            log.info("MQTT outbox: отправлено с диска={}, осталось≈{}, байт={}, сегментов={}, вытеснено={}",
                    sent, pending, st.totalBytes(), st.segments(), st.dropped());
        }
        lastPendingSeen = pending;
    }

    /** Сводка дискового буфера для UI/REST (глубина, объём, вытеснения). */
    public MqttOutboxStore.Stats diskStats() {
        return diskOutbox.stats();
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
                    // ФИКС: сообщение уже вынуто из очереди. Если обратно не влезает —
                    // на диск, иначе оно терялось молча.
                    if (!outbox.offer(msg)) {
                        persist(msg, MqttOutboxStore.Kind.VALUE);
                    }
                    break;
                }
            } catch (Exception e) {
                log.warn("MQTT drain failed: {}", e.getMessage());
                metrics.recordPublishError();
                // ФИКС: раньше здесь был только break — вынутая запись исчезала.
                persist(msg, MqttOutboxStore.Kind.VALUE);
                break;
            }
        }
        int diskDrained = drainDiskOutbox(c);
        if (drained > 0 || diskDrained > 0) {
            log.info("MQTT outbox drained: RAM={}, disk={}", drained, diskDrained);
        }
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

    /**
     * Обрыв: лог не чаще раза в 10 с со счётчиком подавленных событий.
     * Без троттлинга шторм давал сотни строк в секунду и заполнял диск хоста.
     */
    @Override
    public void connectionLost(Throwable cause) {
        connLostSinceLog.incrementAndGet();
        long now = System.currentTimeMillis();
        long prev = lastConnLostLogAt.get();
        if (now - prev >= 10_000 && lastConnLostLogAt.compareAndSet(prev, now)) {
            long suppressed = connLostSinceLog.getAndSet(0);
            log.warn("MQTT connection lost: {} — переподключит watchdog (событий с прошлого лога: {})",
                    cause != null ? cause.getMessage() : "unknown", suppressed);
        }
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