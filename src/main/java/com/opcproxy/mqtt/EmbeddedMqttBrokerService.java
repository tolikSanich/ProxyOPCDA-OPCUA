package com.opcproxy.mqtt;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.moquette.BrokerConstants;
import io.moquette.broker.Server;
import io.moquette.broker.config.IConfig;
import io.moquette.broker.config.MemoryConfig;
import io.moquette.broker.security.AcceptAllAuthenticator;
import io.moquette.broker.security.IAuthenticator;
import io.moquette.broker.security.PermitAllAuthorizatorPolicy;
import io.moquette.interception.AbstractInterceptHandler;
import io.moquette.interception.messages.InterceptConnectMessage;
import io.moquette.interception.messages.InterceptConnectionLostMessage;
import io.moquette.interception.messages.InterceptDisconnectMessage;
import io.moquette.interception.messages.InterceptPublishMessage;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Встроенный MQTT-брокер Moquette (ТЗ §5.8, стенд §7): приёмка публикации тегов
 * без установки внешнего брокера. По умолчанию ВЫКЛЮЧЕН.
 *
 * API-контракт (подтверждён исходниками moquette-broker 0.17/0.19):
 *  - Server.startServer(IConfig, List<InterceptHandler>) / stopServer();
 *  - константы имён свойств — IConfig.PORT / HOST / ALLOW_ANONYMOUS / WEB_SOCKET_PORT;
 *  - MemoryConfig(Properties) — репозитории в памяти (data_path НЕ задаём);
 *  - AbstractInterceptHandler.onPublish ОСВОБОЖДАЕТ payload (ByteBuf) — override
 *    обязан звать super, иначе утечка direct-памяти Netty на каждом сообщении;
 *  - InterceptHandler 0.17 объявляет АБСТРАКТНЫЙ onSessionLoopError(Throwable),
 *    который НЕ покрыт AbstractInterceptHandler этой сборки — реализуем явно;
 *  - Server.listConnectedClients() кидает IllegalStateException, если брокер
 *    не initialized — все вызовы обёрнуты try-catch;
 *  - клиентский счётчик — только из реестра брокера (точнее ручных
 *    connect/disconnect-инкрементов, которые дрейфуют на ConnectionLost).
 *
 * Наблюдаемость (ТЗ §5.9.3/§6): счётчики Micrometer — в общий Prometheus-скрейп
 * шлюза (actuator/prometheus):
 *   mqtt.broker.published          — сообщения через брокер;
 *   mqtt.broker.client.connects    — CONNECT-события;
 *   mqtt.broker.client.disconnects — DISCONNECT + ConnectionLost (суммарно:
 *                                    иначе расходится с connects при аварийных
 *                                    разрывах — подтверждено исходником
 *                                    InterceptConnectionLostMessage);
 *   mqtt.broker.running            — gauge 0/1.
 * Счётчики НЕ сбрасываются при рестарте брокера (накопительная семантика
 * Prometheus); AtomicLong publishedCount — сбрасывается (живой счётчик UI).
 *
 * Решения:
 *  - бин создаётся ВСЕГДА (без @ConditionalOnProperty): вью (Settings/Dashboard)
 *    инжектят его и при enabled=false;
 *  - WEB_SOCKET_PORT=disabled: дефолт Moquette для websocket — 8080 (порт Tomcat);
 *  - конфликт TCP-порта (внешний Mosquitto на 1883) => ERROR + брокер off,
 *    шлюз НЕ падает;
 *  - ПОРЯДОК СТАРТА: @Order(HIGHEST_PRECEDENCE) — брокер поднимается РАНЬШЕ
 *    MqttPublisherService.start(), первый коннект Paho попадает в слушающий порт.
 */
@Slf4j
@Service
public class EmbeddedMqttBrokerService {

    private final MqttProperties props;
    private final MqttSettingsApplier settingsApplier;

    /** Реестр метрик; null допустим (юнит-тесты без Spring-контекста). */
    @Nullable
    private final MeterRegistry meterRegistry;

    /** Монополия на жизненный цикл брокера (start/stop/sync из UI и старта). */
    private final Object mutex = new Object();
    private volatile Server broker;
    private volatile boolean running;

    /** Живой счётчик сообщений для UI (Dashboard) — без зависимости от Micrometer. */
    private final AtomicLong publishedCount = new AtomicLong();

    // --- Micrometer-счётчики (nullable при meterRegistry == null) ---
    @Nullable private final Counter publishedCounter;
    @Nullable private final Counter connectsCounter;
    @Nullable private final Counter disconnectsCounter;

    /**
     * Явный конструктор (вместо @RequiredArgsConstructor): третий параметр
     * nullable — тест собирает сервис без Spring: new ...(props, null, null).
     * Counter.register() идемпотентен — повторные start() не дублируют метрики.
     */
    public EmbeddedMqttBrokerService(MqttProperties props,
                                     MqttSettingsApplier settingsApplier,
                                     @Nullable MeterRegistry meterRegistry) {
        this.props = props;
        this.settingsApplier = settingsApplier;
        this.meterRegistry = meterRegistry;

        if (meterRegistry != null) {
            this.publishedCounter = Counter.builder("mqtt.broker.published")
                    .description("Messages published through embedded Moquette broker")
                    .register(meterRegistry);
            this.connectsCounter = Counter.builder("mqtt.broker.client.connects")
                    .description("Client CONNECT events on embedded broker")
                    .register(meterRegistry);
            this.disconnectsCounter = Counter.builder("mqtt.broker.client.disconnects")
                    .description("Client disconnects (DISCONNECT + connection lost) on embedded broker")
                    .register(meterRegistry);
            // strongReference: gauge хранит weak-ref на объект по умолчанию;
            // при inproc-рестарте старый контекст умирает — держим явно
            Gauge.builder("mqtt.broker.running", this, s -> s.isRunning() ? 1 : 0)
                    .description("Embedded MQTT broker running flag (1=running)")
                    .strongReference(true)
                    .register(meterRegistry);
        } else {
            this.publishedCounter = null;
            this.connectsCounter = null;
            this.disconnectsCounter = null;
        }
    }

    /**
     * Старт по поднятию контекста. БД поверх yml применяем ЗДЕСЬ (P0-1 паттерн):
     * embedded-listener идёт ПЕРВЫМ, publisher ещё не вызывал loadFromDb.
     * Повторный вызов из publisher идемпотентен (те же ключи поверх тех же значений).
     */
    @Order(Ordered.HIGHEST_PRECEDENCE)
    @EventListener(ApplicationReadyEvent.class)
    public void onStart() {
        try {
            settingsApplier.loadFromDb();               // БД > yml (ТЗ §5.8)
        } catch (Exception e) {
            log.warn("MQTT: настройки из БД не прочитаны ({}) — действуют значения yml",
                    e.getMessage());
        }
        if (!props.getEmbedded().isEnabled()) {
            log.info("Встроенный MQTT-брокер выключен (app.mqtt.embedded.enabled=false)");
            return;
        }
        // ВТ: bind Netty не блокирует ApplicationReady (паттерн mqtt-initial-connect)
        Thread.ofVirtual().name("mqtt-embedded-start").start(this::start);
    }

    /** Запуск (idempotent). Ошибка bind НЕ валит приложение. */
    public void start() {
        synchronized (mutex) {
            if (running) return;
            MqttProperties.Embedded cfg = props.getEmbedded();
            Server server = new Server();               // новый экземпляр на каждый старт
            try {
                // Фича B: requireAuth без заданных кредов публикатора — НЕ СТАРТУЕМ.
                // Fail-closed (паттерн Moquette ACL): тихий fallback на анонима
                // был бы дырой при bind-address=0.0.0.0.
                if (cfg.isRequireAuth()
                        && (isBlank(props.getUsername()) || isBlank(props.getPassword()))) {
                    log.error("❌ Встроенный брокер: включена аутентификация клиентов, но "
                            + "username/password публикатора не заданы (Settings → MQTT). "
                            + "Брокер НЕ запущен (fail-closed). Шлюз продолжает работу.");
                    return;
                }

                Properties p = new Properties();
                p.setProperty(IConfig.PORT_PROPERTY_NAME, String.valueOf(cfg.getPort()));
                p.setProperty(IConfig.HOST_PROPERTY_NAME, cfg.getBindAddress());
                p.setProperty(IConfig.ALLOW_ANONYMOUS_PROPERTY_NAME, String.valueOf(!cfg.isRequireAuth()));
                // Защита от коллизии: дефолт websocket-порта Moquette = 8080 (порт Tomcat).
                p.setProperty(IConfig.WEB_SOCKET_PORT_PROPERTY_NAME, BrokerConstants.DISABLED_PORT_BIND);

                // ФИКС: MemoryConfig(Properties) — это КОНФИГ в памяти, а не хранилище.
                // Без data_path Moquette пишет H2 в "data" относительно CWD: шлюз и
                // юнит-тесты делили один moquette_store.h2 → "The file is locked".
                // Ключ задан литералом (документированное имя свойства Moquette):
                // если сборка его не знает — он просто игнорируется, поведение
                // не хуже прежнего; фактический путь виден в логе H2Builder.
                String dataPath = isBlank(cfg.getDataPath()) ? "data" : cfg.getDataPath();
                p.setProperty("data_path", dataPath);

                IConfig config = new MemoryConfig(p);
                // Перегрузка с IAuthenticator/IAuthorizatorPolicy: sslCtxCreator=null —
                // Moquette подставит дефолтный контекст-заглушку (ssl_port не задаём).
                // Авторизация — PermitAll: ACL появится вместе с прод-брокером.
                IAuthenticator authenticator = cfg.isRequireAuth()
                        ? new PublisherCredentialsAuthenticator()
                        : new AcceptAllAuthenticator();
                server.startServer(config, List.of(new StatsHandler()),
                        null, authenticator, new PermitAllAuthorizatorPolicy());
                this.broker = server;
                this.running = true;
                publishedCount.set(0);   // UI-счётчик с нуля; Micrometer — накопительный
                log.info("✅ Встроенный MQTT-брокер (Moquette) запущен: tcp://{}:{} "
                                + "(аутентификация клиентов={}, хранилище={}, WS отключён)",
                        cfg.getBindAddress(), cfg.getPort(),
                        cfg.isRequireAuth() ? "логин/пароль публикатора" : "выключена (аноним)",
                        dataPath);
                log.info("MQTT-публикатор должен указывать broker=tcp://{}:{}",
                        cfg.getBindAddress(), cfg.getPort());
            } catch (Exception e) {
                running = false;
                broker = null;
                // Частично инициализированный сервер гасим тихо (bind мог пройти,
                // а упало позже — иначе утечка event-loop'ов Netty)
                try { server.stopServer(); } catch (Exception ignore) { /* уже мёртв */ }
                log.error("❌ Встроенный MQTT-брокер НЕ запущен на {}:{} — {}. "
                                + "Если порт занят внешним брокером (Mosquitto) — отключите "
                                + "«Встроенный брокер» в Settings → MQTT и укажите его адрес. "
                                + "Шлюз продолжает работу.",
                        cfg.getBindAddress(), cfg.getPort(), e.getMessage());
            }
        }
    }

    /** Остановка (idempotent). */
    public void stop() {
        synchronized (mutex) {
            Server s = broker;
            broker = null;
            running = false;
            if (s != null) {
                try {
                    s.stopServer();
                    log.info("Встроенный MQTT-брокер остановлен");
                } catch (Exception e) {
                    log.debug("Stop embedded broker: {}", e.getMessage());
                }
            }
        }
    }
    /**
     * Перезапуск с новыми bindAddress/port.
     *
     * <p>start() идемпотентен ({@code if (running) return}) — смену адреса или порта
     * он НЕ применяет. Поэтому при изменении сетевых параметров нужен явный
     * stop() перед start(), иначе сокет остаётся на старом адресе.
     */
    public void restart() {
        synchronized (mutex) {
            stop();
            start();
        }
    }
    /**
     * Применение ТЕКУЩИХ props (после Save в Settings). СИНХРОННО намеренно:
     * гарантирует, что порт уже слушает к моменту пересоздания Paho-клиента
     * в MqttPublisherService.restartClient() (bind/unbind Netty — миллисекунды).
     */
    public void sync() {
        if (props.getEmbedded().isEnabled()) start();
        else stop();
    }

    @PreDestroy
    public void shutdown() {
        stop();
    }

    // ------------------------------------------------------------------
    // Показатели для MqttDashboardView
    // ------------------------------------------------------------------
    public boolean isRunning()      { return running; }
    public int getBindPort()        { return props.getEmbedded().getPort(); }
    public String getBindAddress()  { return props.getEmbedded().getBindAddress(); }
    public long getPublishedCount() { return publishedCount.get(); }

    /**
     * Живые подключения — из реестра брокера (точнее ручных счётчиков).
     * listConnectedClients() кидает IllegalStateException при неинициализированном
     * сервере (подтверждено исходником Server) — обёрнуто.
     */
    // ------------------------------------------------------------------
    // Фича C: панель подключённых клиентов (MqttDashboardView, диагностика
    // приёмки ТЗ §5.8 — раньше требовался mosquitto_sub)
    // ------------------------------------------------------------------

    /** Снимок клиента брокера для UI (immutable DTO). */
    public record ClientInfo(String clientId, String address, int port) {}

    /** Снимок подключённых клиентов (пустой список, если брокер не запущен). */
    public List<ClientInfo> listClients() {
        Server s = broker;
        if (s == null || !running) return List.of();
        try {
            List<ClientInfo> out = new ArrayList<>();
            for (var d : s.listConnectedClients()) {
                out.add(new ClientInfo(d.getClientID(), d.getAddress(), d.getPort()));
            }
            return out;
        } catch (Exception e) {
            // listConnectedClients() кидает IllegalStateException на неинициализированном сервере
            return List.of();
        }
    }

    /**
     * Отключить клиента (сессия сохраняется — переподключение по чистой сессии
     * вернёт накопленное QoS1/2). false = клиента уже нет.
     */
    public boolean disconnectClient(String clientId) {
        Server s = broker;
        if (s == null || !running || clientId == null) return false;
        try {
            return s.disconnectClient(clientId);
        } catch (Exception e) {
            log.debug("disconnectClient({}) failed: {}", clientId, e.getMessage());
            return false;
        }
    }

    /**
     * Отключить клиента и УДАЛИТЬ его состояние сессии (подписки, очередь QoS1/2).
     * Лечит «залипшие» сессии наблюдателей (MQTT Explorer убит процессом —
     * DISCONNECT не пришёл): следующее подключение — с чистого листа.
     */
    public boolean disconnectAndPurgeClientState(String clientId) {
        Server s = broker;
        if (s == null || !running || clientId == null) return false;
        try {
            return s.disconnectAndPurgeClientState(clientId);
        } catch (Exception e) {
            log.debug("disconnectAndPurgeClientState({}) failed: {}", clientId, e.getMessage());
            return false;
        }
    }

    // ------------------------------------------------------------------
    // Фича B: аутентификатор по кредам публикатора
    // ------------------------------------------------------------------

    /**
     * Клиенты проходят по кредам ПУБЛИКАТОРА (props.username/password —
     * расшифрованный ENC из БД, только в памяти). Сравнение константного
     * времени (MessageDigest.isEqual) — против timing-атак.
     */
    private class PublisherCredentialsAuthenticator implements IAuthenticator {
        @Override
        public boolean checkValid(String clientId, String username, byte[] password) {
            byte[] expectedUser = props.getUsername().getBytes(StandardCharsets.UTF_8);
            byte[] expectedPass = props.getPassword().getBytes(StandardCharsets.UTF_8);
            byte[] actualUser = username == null ? new byte[0] : username.getBytes(StandardCharsets.UTF_8);
            byte[] actualPass = password == null ? new byte[0] : password;
            boolean ok = MessageDigest.isEqual(expectedUser, actualUser)
                    && MessageDigest.isEqual(expectedPass, actualPass);
            if (!ok) {
                // Никогда не логируем секрет — только кто и под кем
                log.warn("Embedded broker: отказ аутентификации clientId={}, username={}",
                        clientId, username);
            }
            return ok;
        }
    }

    private static boolean isBlank(String v) { return v == null || v.isBlank(); }
    public int getClientCount() {
        Server s = broker;
        if (s == null || !running) return 0;
        try {
            return s.listConnectedClients().size();
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * Статистика встроенного брокера: счётчики сообщений и подключений.
     * Геттеры подтверждены исходниками Intercept*Message (getClientID,
     * getTopicName, getClientAddress).
     */
    private class StatsHandler extends AbstractInterceptHandler {
        @Override
        public String getID() { return "gateway-embedded-stats"; }

        @Override
        public void onConnect(InterceptConnectMessage msg) {
            if (connectsCounter != null) connectsCounter.increment();
            // Наблюдаемость без шума: кто подключился — только DEBUG
            log.debug("Embedded broker: CONNECT clientId={}, username={}",
                    msg.getClientID(), msg.getUsername());
        }

        @Override
        public void onDisconnect(InterceptDisconnectMessage msg) {
            if (disconnectsCounter != null) disconnectsCounter.increment();
            log.debug("Embedded broker: DISCONNECT clientId={}", msg.getClientID());
        }

        /**
         * Аварийный разрыв (сеть/timeout) — НЕ штатный DISCONNECT: тоже уходит
         * в общий disconnects, иначе расходится с connects (типичный кейс —
         * убитый MQTT Explorer без DISCONNECT-пакета).
         */
        @Override
        public void onConnectionLost(InterceptConnectionLostMessage msg) {
            if (disconnectsCounter != null) disconnectsCounter.increment();
            log.debug("Embedded broker: CONNECTION LOST clientId={}", msg.getClientID());
        }

        @Override
        public void onPublish(InterceptPublishMessage msg) {
            publishedCount.incrementAndGet();
            if (publishedCounter != null) publishedCounter.increment();
            log.debug("Embedded broker: PUBLISH topic={}, clientId={}",
                    msg.getTopicName(), msg.getClientID());
            super.onPublish(msg);   // release payload (ByteBuf) — ОБЯЗАТЕЛЕН
        }

        /**
         * Ошибка event-loop'а сессии брокера (SessionEventLoop ловит Throwable,
         * чтобы соседние сессии выживали, и уведомляет интерсепторы через
         * BrokerInterceptor). Только лог: наш хендлер — статистика,
         * ронять брокер из-за неё нельзя.
         *
         * ФИКС 0.17: InterceptHandler этой версии объявляет метод АБСТРАКТНЫМ,
         * а AbstractInterceptHandler его НЕ реализует — реализуем явно.
         */
        @Override
        public void onSessionLoopError(Throwable error) {
            log.warn("Embedded broker: session loop error: {}",
                    error != null ? error.getMessage() : "unknown");
            log.debug("Embedded broker session loop error (stack)", error);
        }
    }
}