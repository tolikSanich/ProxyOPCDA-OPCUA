package com.opcproxy.opcda;

import com.opcproxy.opcda.async.TagConfigChangedEvent;
import com.opcproxy.opcda.credentials.ConnectionCredentialsResolver;
import com.opcproxy.persistence.entity.OpcDaConnection;
import com.opcproxy.persistence.repository.OpcDaConnectionRepository;
import com.opcproxy.persistence.repository.TagRepository;
import com.opcproxy.rest.dto.RestDtos;
import com.opcproxy.security.PasswordCipher;
import com.opcproxy.tags.TagRegistry;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Менеджер подключений. Жизненным циклом опроса теперь управляют
 * виртуальные потоки (ConnectionPoller на каждое подключение);
 * scheduled-задача осталась только как страховка реконнекта.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OpcDaConnectionManager {

    private final OpcDaConnectionRepository connectionRepository;
    private final TagRepository tagRepository;
    private final TagRegistry tagRegistry;
    private final PasswordCipher passwordCipher;
    private final ConnectionCredentialsResolver credentialsResolver;

    private final Map<Long, OpcDaClient> clients = new ConcurrentHashMap<>();
    private final Map<Long, ConnectionPoller> pollers = new ConcurrentHashMap<>();

    private final ApplicationEventPublisher eventPublisher;

    /** ТЗ §11.5.1: защита от вызова DCOM из UI-потока Vaadin (T-33).
     *  Рефлексия с кэшированием — слой opcda не зависит от Vaadin. */
    private static final java.lang.reflect.Method UI_GET_CURRENT;
    static {
        java.lang.reflect.Method m = null;
        try { m = Class.forName("com.vaadin.flow.component.UI").getMethod("getCurrent"); }
        catch (ClassNotFoundException | NoSuchMethodException e) { /* Vaadin вне classpath — не UI */ }
        UI_GET_CURRENT = m;
    }


    private static final long RETRY_BASE_MS = 5_000;
    private static final long RETRY_MAX_MS  = 60_000;

    // Кэш для браузинга (ТЗ §5.2.6: кэширование результатов на сессию или TTL)
    private static final long BROWSE_CACHE_TTL_MS = 60_000; // 60 секунд
    private final Map<Long, List<RestDtos.BrowseNodeDto>> browseCache = new ConcurrentHashMap<>();
    private final Map<Long, Long> browseCacheTime = new ConcurrentHashMap<>();



    private final Map<Long, Long> nextAttemptAt = new ConcurrentHashMap<>();
    private final Map<Long, Integer> attemptCount = new ConcurrentHashMap<>();
    private final Map<Long, Object> locks = new ConcurrentHashMap<>();


    // ------------------------------------------------------------------
    // Жизненный цикл
    // ------------------------------------------------------------------

    @EventListener(ApplicationReadyEvent.class)
    public void init() {
        log.info("Initializing OPC DA Connection Manager...");
        connectionRepository.findAll().stream()
                .filter(OpcDaConnection::getEnabled)
                .forEach(conn -> {
                    if (!tryConnect(conn)) {
                        log.warn("Startup connect failed for '{}' — background backoff retry",
                                conn.getName());
                    }
                });
        log.info("OPC DA Connection Manager initialized. Active connections: {}", clients.size());
    }
    private static boolean isVaadinUiThread() {
        if (UI_GET_CURRENT == null) return false;
        try { return UI_GET_CURRENT.invoke(null) != null; }
        catch (Exception e) { return false; }
    }

    @PreDestroy
    public void shutdown() {
        log.info("Shutting down OPC DA Connection Manager...");
        clients.keySet().forEach(this::stopPoller);
        clients.values().forEach(OpcDaClient::disconnect);
        clients.clear();
        nextAttemptAt.clear();
        attemptCount.clear();
        locks.clear();
    }

    /**
     * ТЗ §5.2.8: теги с Bad_NotFound периодически перепроверяются.
     * Механика: если у живого подключения есть неподписавшиеся ItemID,
     * перезапускаем поллер — он выполнит subscribeAll() заново, и
     * отсутствовавшие ранее ItemID получат второй шанс добавиться.
     */
    @Scheduled(fixedDelayString = "${app.opcda.notfound-recheck-ms:300000}")
    public void recheckNotFoundTags() {
        clients.forEach((id, client) -> {
            if (client.isConnected() && client.hasNotFoundItems()) {
                log.info("Recheck: resubscribing {} not-found items of '{}'",
                        client.getNotFoundCount(), client.getConnectionConfig().getName());
                stopPoller(id);
                startPoller(id, client);
            }
        });
    }

    // ------------------------------------------------------------------
    // API
    // ------------------------------------------------------------------

    public boolean tryConnect(OpcDaConnection connection) {
        if (isVaadinUiThread()) {
            throw new IllegalStateException(
                    "tryConnect() не должен вызываться из UI-потока. Используйте событие "
                            + "ConnectionConfigChangedEvent -> ConnectionLifecycleService.");
        }
        Long id = connection.getId();
        synchronized (lockFor(id)) {
            if (clients.containsKey(id)) {
                return true;
            }
            try {
                // publisher передаётся: OpcDaClient публикует CONNECTING/CONNECTED (ТЗ §11.5.3)
                OpcDaClient client = new OpcDaClient(connection, tagRegistry, credentialsResolver, eventPublisher);                client.connect();
                clients.put(id, client);
                clearBackoff(id);
                startPoller(id, client);
                log.info("Successfully connected to OPC DA server: {}", connection.getName());
                return true;
            } catch (Exception e) {
                scheduleRetry(id);
                log.warn("Connect failed for '{}': {}", connection.getName(), e.getMessage());
                return false;
            }
        }
    }
    /**
     * Этап 3-фикс B: агрегированное состояние с учётом backoff-реконнекта.
     * CONNECTED — живой клиент; RECONNECTING — клиент мёртв, но retry запланирован;
     * DISCONNECTED — клиента нет и retry не планируется (выключен/удалён).
     */
    public ConnectionState getReportedState(Long id) {
        OpcDaClient client = clients.get(id);
        if (client != null && client.isConnected()) {
            return ConnectionState.CONNECTED;
        }
        if (attemptCount.containsKey(id)) {   // clearBackoff() снимает после успеха
            return ConnectionState.RECONNECTING;
        }
        return ConnectionState.DISCONNECTED;
    }

    public void disconnect(Long connectionId) {
        synchronized (lockFor(connectionId)) {
            stopPoller(connectionId);
            OpcDaClient client = clients.remove(connectionId);
            if (client != null) {
                client.disconnect();
                clearBackoff(connectionId);
                invalidateBrowseCache(connectionId); // <-- ОЧИСТКА КЭША
                log.info("Disconnected and removed OPC DA server: {}", client.getConnectionConfig().getName());
            }
        }
    }

    public void reconnect(Long connectionId) {
        synchronized (lockFor(connectionId)) {
            OpcDaClient client = clients.get(connectionId);
            if (client == null) return;
            try {
                log.info("Forcing reconnect for: {}", client.getConnectionConfig().getName());
                stopPoller(connectionId);
                client.disconnect();
                client.connect();
                clearBackoff(connectionId);
                startPoller(connectionId, client);
            } catch (Exception e) {
                client.markConnectionLost();
                scheduleRetry(connectionId);
                log.error("Failed to reconnect to {}: {}",
                        client.getConnectionConfig().getName(), e.getMessage());
            }
        }
    }
    /**
     * Очистка кэша браузинга при переподключении или изменении конфигурации.
     */
    public void invalidateBrowseCache(Long connectionId) {
        browseCache.remove(connectionId);
        browseCacheTime.remove(connectionId);
    }
    /**
     * Браузинг тегов для конкретного подключения с кэшированием (ТЗ §5.2.6, §5.9.3).
     *
     * @param connectionId ID подключения
     * @return список доступных элементов OPC DA (иерархический или плоский)
     * @throws Exception если подключение неактивно или ошибка DCOM
     */
    public List<RestDtos.BrowseNodeDto> browse(Long connectionId) throws Exception {
        long now = System.currentTimeMillis();
        Long lastUpdate = browseCacheTime.get(connectionId);

        if (lastUpdate != null && (now - lastUpdate) < BROWSE_CACHE_TTL_MS) {
            log.debug("Serving browse cache for connection {}", connectionId);
            return browseCache.get(connectionId);
        }

        OpcDaClient client = clients.get(connectionId);
        if (client == null || !client.isConnected()) {
            throw new IllegalStateException("Connection not active or not found: " + connectionId);
        }

        log.info("Fetching fresh browse list for connection {}", connectionId);
        List<RestDtos.BrowseNodeDto> result = client.browseTree();

        browseCache.put(connectionId, result);
        browseCacheTime.put(connectionId, now);

        return result;
    }

    public Optional<OpcDaClient> getClient(Long connectionId) {
        return Optional.ofNullable(clients.get(connectionId));
    }

    public Map<Long, OpcDaClient> getAllClients() {
        return Map.copyOf(clients);
    }

    // ------------------------------------------------------------------
    // Фоновая страховка реконнекта (поллеры сами держат подписки)
    // ------------------------------------------------------------------

    @Scheduled(fixedDelayString = "${app.opcda.reconnect-check-interval-ms:5000}")
    public void checkAndReconnect() {
        // 1. Мёртвые клиенты из пула
        clients.forEach((id, client) -> {
            if (client.isConnected() && client.checkAlive()) {
                return; // живо, поллер работает
            }
            attemptReconnect(id);
        });

        // 2. Не подключённые из БД
        connectionRepository.findAll().stream()
                .filter(OpcDaConnection::getEnabled)
                .filter(conn -> !clients.containsKey(conn.getId()))
                .forEach(conn -> {
                    if (!shouldTry(conn.getId())) return;
                    if (tryConnect(conn)) {
                        log.info("Auto-reconnect successful for: {}", conn.getName());
                    } else {
                        log.debug("Still unreachable: {} (attempt #{})",
                                conn.getName(), attemptCount.get(conn.getId()));
                    }
                });
    }

    /** ФИКС утечки: запись удалена из БД (DELETED) — клиент существовал, но не был отключён. */
    private void attemptReconnect(Long id) {
        if (!shouldTry(id)) return;
        synchronized (lockFor(id)) {
            OpcDaClient client = clients.get(id);
            String name = client != null ? client.getConnectionConfig().getName() : ("id=" + id);
            try {
                stopPoller(id);
                if (client != null) client.disconnect();

                OpcDaConnection conn = connectionRepository.findById(id).orElse(null);
                if (conn == null || !Boolean.TRUE.equals(conn.getEnabled())) {
                    if (client != null) {
                        // раньше был только remove без disconnect — утечка DCOM-сессии
                        client.disconnect();
                        clients.remove(id);
                    }
                    return;
                }
                OpcDaClient fresh = new OpcDaClient(conn, tagRegistry, credentialsResolver, eventPublisher);
                fresh.connect();
                clients.put(id, fresh);
                clearBackoff(id);
                startPoller(id, fresh);
                log.info("Auto-reconnect successful for: {}", name);
            } catch (Exception e) {
                if (client != null) client.markConnectionLost();
                scheduleRetry(id);
                log.warn("Auto-reconnect failed for {}: {}", name, e.getMessage());
            }
        }
    }
    /** ТЗ §11.7: поллеры просыпаются немедленно по TagConfigChangedEvent (AFTER_COMMIT —
     *  иначе hash пересчитался бы по старым данным тега). */
    @TransactionalEventListener(
            phase = org.springframework.transaction.event.TransactionPhase.AFTER_COMMIT,
            fallbackExecution = true)
    public void onTagConfigChanged(TagConfigChangedEvent event) {
        if (event.connectionId() == null) return;
        ConnectionPoller poller = pollers.get(event.connectionId());
        if (poller != null) poller.wakeUp();
    }

    // ------------------------------------------------------------------
    // Поллеры (виртуальные потоки)
    // ------------------------------------------------------------------

    private void startPoller(Long id, OpcDaClient client) {
        stopPoller(id);
        ConnectionPoller poller = new ConnectionPoller(client, tagRepository, tagRegistry);
        pollers.put(id, poller);
        Thread.ofVirtual().name("opc-poller-" + id + "-" + client.getConnectionConfig().getName())
                .start(poller);
    }

    private void stopPoller(Long id) {
        ConnectionPoller poller = pollers.remove(id);
        if (poller != null) {
            poller.stop();
        }
    }

    // ------------------------------------------------------------------
    // Backoff
    // ------------------------------------------------------------------

    private boolean shouldTry(Long id) {
        return System.currentTimeMillis() >= nextAttemptAt.getOrDefault(id, 0L);
    }

    private void scheduleRetry(Long id) {
        int attempts = attemptCount.merge(id, 1, Integer::sum);
        long backoff = Math.min(RETRY_MAX_MS, RETRY_BASE_MS << Math.min(attempts - 1, 10));
        nextAttemptAt.put(id, System.currentTimeMillis() + backoff);
    }

    private void clearBackoff(Long id) {
        nextAttemptAt.remove(id);
        attemptCount.remove(id);
    }

    private Object lockFor(Long id) {
        return locks.computeIfAbsent(id, k -> new Object());
    }
}