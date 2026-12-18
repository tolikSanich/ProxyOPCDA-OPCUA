package com.opcproxy.opcda;

import com.opcproxy.opcda.async.ConnectionStateChangedEvent;
import com.opcproxy.opcda.async.TagConfigChangedEvent;
import com.opcproxy.opcda.credentials.ConnectionCredentialsResolver;
import com.opcproxy.persistence.entity.OpcDaConnection;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.enums.SourceType;
import com.opcproxy.persistence.repository.OpcDaConnectionRepository;
import com.opcproxy.persistence.repository.OpcDaConnectionUserOpcRepository;
import com.opcproxy.persistence.repository.SystemSettingRepository;
import com.opcproxy.persistence.repository.TagRepository;
import com.opcproxy.security.PasswordCipher;
import com.opcproxy.tags.TagRegistry;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.lang.reflect.Method;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

@Slf4j
@Component
@RequiredArgsConstructor
public class OpcDaConnectionManager {
    private static final long RETRY_BASE_MS = 5_000;
    private static final long RETRY_MAX_MS = 60_000;
    private static final long BROWSE_CACHE_TTL_MS = 60_000;
    @Value("${app.opcda.browse-path-separators:.,/,\\}")
    private List<String> browsePathSeparators;
    @Value("${app.opcda.browse-cache-ttl-ms:60000}")
    private long browseCacheTtlMs;

    private static final Method UI_GET_CURRENT;
    static {
        Method m = null;
        try {
            m = Class.forName("com.vaadin.flow.component.UI").getMethod("getCurrent");
        } catch (ClassNotFoundException | NoSuchMethodException e) { /* Vaadin вне classpath — не UI */ }
        UI_GET_CURRENT = m;
    }

    private final SystemSettingRepository settingRepository;
    private final OpcDaConnectionRepository connectionRepository;
    private final TagRepository tagRepository;
    private final OpcDaConnectionUserOpcRepository bindingRepository;
    private final TagRegistry tagRegistry;
    private final ConnectionCredentialsResolver credentialsResolver;
    private final ApplicationEventPublisher eventPublisher;
    /** Фикс 2: реконнекты «в полёте» — защита от шторма повторных диспатчей каждым тиком. */
    private final Set<Long> reconnectInFlight = ConcurrentHashMap.newKeySet();
    private final Map<Long, OpcDaClient> clients = new ConcurrentHashMap<>();
    private final Map<Long, ConnectionPoller> pollers = new ConcurrentHashMap<>();
    private final Set<Long> forceDisconnected = ConcurrentHashMap.newKeySet();

    @Value("${app.opcda.polling-interval-ms:1000}")
    private long pollingIntervalMs;

    @Value("${app.opcda.health-check-divider:5}")
    private int healthCheckDivider;

    @Value("${app.opcda.failed-after-attempts:5}")
    private int failedAfterAttempts;

    private static final String KEY_MAX_CONNECTIONS = "opcda.maxConnections";
    private static final int DEFAULT_MAX_CONNECTIONS = 30;

    private final Map<Long, CompletableFuture<List<BrowseNodeDto>>> browseInFlight = new ConcurrentHashMap<>();
    private final Map<Long, List<BrowseNodeDto>> browseCache = new ConcurrentHashMap<>();
    private final Map<Long, Long> browseCacheTime = new ConcurrentHashMap<>();

    private final Map<Long, Long> nextAttemptAt = new ConcurrentHashMap<>();
    private final Map<Long, Integer> attemptCount = new ConcurrentHashMap<>();
    private final Map<Long, Object> locks = new ConcurrentHashMap<>();

    @EventListener(ApplicationReadyEvent.class)
    public void init() {
        long enabled = connectionRepository.findAll().stream().filter(OpcDaConnection::getEnabled).count();
        log.info("OPC DA Connection Manager initialized: {} enabled connection(s).", enabled);
    }

    private int maxConnections() {
        try {
            return settingRepository.findById(KEY_MAX_CONNECTIONS)
                    .map(s -> Integer.parseInt(s.getValue())).filter(n -> n > 0)
                    .orElse(DEFAULT_MAX_CONNECTIONS);
        } catch (Exception e) { return DEFAULT_MAX_CONNECTIONS; }
    }

    private static boolean isVaadinUiThread() {
        if (UI_GET_CURRENT == null) return false;
        try { return UI_GET_CURRENT.invoke(null) != null; } catch (Exception e) { return false; }
    }

    @PreDestroy
    public void shutdown() {
        int n = clients.size();
        if (n == 0) return;
        log.info("Fast shutdown OPC DA Manager: {} client(s), budget 2 s", n);

        clients.keySet().forEach(this::stopPoller);

        List<Thread> threads = new ArrayList<>(n);
        for (Map.Entry<Long, OpcDaClient> e : clients.entrySet()) {
            OpcDaClient c = e.getValue();
            threads.add(Thread.ofVirtual()
                    .name("opcda-shutdown-" + e.getKey())
                    .start(() -> { try { c.fastDisconnect(); } catch (Throwable ignore) {} }));
        }

        long deadline = System.currentTimeMillis() + 2000;
        for (Thread t : threads) {
            long left = deadline - System.currentTimeMillis();
            if (left <= 0) break;
            try { t.join(left); } catch (InterruptedException ignore) {}
        }
        clients.clear();
        nextAttemptAt.clear();
        attemptCount.clear();
        locks.clear();
        forceDisconnected.clear();
        log.info("OPC DA Manager shutdown completed");
    }

    @Scheduled(fixedDelayString = "${app.opcda.notfound-recheck-ms:300000}")
    public void recheckNotFoundTags() {
        clients.forEach((id, client) -> {
            if (client.isConnected()
                    && (client.hasNotFoundItems() || client.hasQuarantinedItems())) {
                client.clearQuarantine();
                stopPoller(id);
                startPoller(id, client);
            }
        });
    }
    public boolean tryConnect(OpcDaConnection connection) {
        if (isVaadinUiThread()) {
            throw new IllegalStateException(
                    "tryConnect() не должен вызываться из UI-потока. Используйте событие "
                            + "ConnectionConfigChangedEvent -> ConnectionLifecycleService.");
        }
        Long id = connection.getId();
        if (forceDisconnected.contains(id)) {
            log.debug("tryConnect cancelled for {}: forceDisconnected active (pre-lock)", id);
            return false;
        }
        ReentrantLock l = lockFor(id);
        l.lock();
        try {
            if (forceDisconnected.contains(id)) {
                log.debug("tryConnect cancelled for {}: forceDisconnected became active (post-lock)", id);
                return false;
            }
            if (!clients.containsKey(id) && clients.size() >= maxConnections()) {
                scheduleRetry(id);
                return false;
            }
            OpcDaClient client = null;
            try {
                client = new OpcDaClient(connection, tagRegistry, credentialsResolver, eventPublisher);
                client.setBrowsePathSeparators(browsePathSeparators);
                client.connect();
                if (forceDisconnected.contains(id)) {
                    log.info("tryConnect for '{}' completed but force-disconnect happened during connect — aborting",
                            connection.getName());
                    try { client.fastDisconnect(); } catch (Exception ignore) {}
                    markTagsLost(id, "Bad_DisconnectedByUser");
                    return false;
                }
                clients.put(id, client);
                clearBackoff(id);
                startPoller(id, client);
                markBindingVerified(id);
                return true;
            } catch (Exception e) {
                if (isPermanentError(e) && !forceDisconnected.contains(id)) {
                    log.error("'{}' permanently failed ({}). Marked as failed, retries stopped until manual intervention. "
                                    + "Fix DB connection or set enabled=false to stop retries altogether.",
                            connection.getName(), e.getMessage());
                    forceDisconnected.add(id);
                    markTagsLost(id, "Bad_Configuration");
                    return false;
                }
                scheduleRetry(id);
                if (connectionRepository.findById(id)
                        .map(c -> !tagRepository.findActiveDaByConnection(id, SourceType.DA).isEmpty())
                        .orElse(false)) {
                    markTagsLost(id, "Bad_NotConnected");
                }
                publishFailedOnce(id, connection.getName());
                return false;
            }
        } finally {
            l.unlock();
        }
    }

    private static boolean isPermanentError(Throwable e) {
        String msg = String.valueOf(e.getMessage());
        return msg.contains("0x80070005")
                || msg.contains("Access is denied")
                || msg.contains("0x80040154")
                || msg.contains("Class not registered")
                || msg.contains("Не зарегистрирован");
    }
    public void toggleForceDisconnect(Long connectionId) {
        boolean forcedNow = !forceDisconnected.contains(connectionId);
        if (forcedNow) {
            forceDisconnected.add(connectionId);
            log.warn("Подключение {}: Force Disconnect активен — авто-реконнект остановлен "
                            + "до снятия (кнопка Detach на экране Servers & Tags). "
                            + "Теги стоят в Bad_DisconnectedByUser.",
                    connectionId);
        } else {
            forceDisconnected.remove(connectionId);
        }
        Thread.ofVirtual().name("force-disconnect-" + connectionId).start(() -> {
            ReentrantLock l = lockFor(connectionId);
            l.lock();
            try {
                if (!forcedNow) {
                    try { Thread.sleep(500); } catch (InterruptedException ignored) {}
                    dispatchReconnect(connectionId);
                } else {
                    reconnectInFlight.remove(connectionId);
                    clearBackoff(connectionId);
                    stopPoller(connectionId);
                    markTagsLost(connectionId, "Bad_DisconnectedByUser");
                    OpcDaClient client = clients.remove(connectionId);
                    if (client != null) {
                        try { client.fastDisconnect(); }
                        catch (Exception e) {
                            log.warn("Fast disconnect error for {}: {}", connectionId, e.getMessage());
                        }
                    }
                }
            } finally {
                l.unlock();
            }
        });
    }

    public boolean isForceDisconnected(Long id) {
        return forceDisconnected.contains(id);
    }

    private void markTagsLost(Long connectionId, String quality) {
        java.time.Instant now = java.time.Instant.now();
        int n = 0;
        for (Tag t : tagRepository.findActiveDaByConnection(connectionId, SourceType.DA)) {
            var cur = tagRegistry.getTagValue(t.getId());
            if (cur.isEmpty() || !quality.equals(cur.get().getQuality())) {
                tagRegistry.updateTagValue(t.getId(), null, quality, now);
                n++;
            }
        }
        if (n > 0) log.info("Connection {}: {} tag(s) -> {}", connectionId, n, quality);
    }

    private void markBindingVerified(Long connectionId) {
        try {
            bindingRepository.findByConnectionId(connectionId).ifPresent(b -> {
                b.setLastVerifiedAt(java.time.LocalDateTime.now());
                b.setLastVerifyStatus(com.opcproxy.persistence.entity.OpcDaConnectionUserOpc.VerifyStatus.OK);
                bindingRepository.save(b);
            });
        } catch (Exception e) { log.debug("markBindingVerified({}) failed: {}", connectionId, e.getMessage()); }
    }

    public ConnectionState getReportedState(Long id) {
        OpcDaClient client = clients.get(id);
        if (client != null && client.isConnected()) return ConnectionState.CONNECTED;
        Integer attempts = attemptCount.get(id);
        if (attempts != null) return isFailed(id) ? ConnectionState.FAILED : ConnectionState.RECONNECTING;
        return ConnectionState.DISCONNECTED;
    }

    public boolean isFailed(Long id) {
        Integer attempts = attemptCount.get(id);
        return attempts != null && attempts >= failedAfterAttempts;
    }

    private void publishFailedOnce(Long id, String connName) {
        if (attemptCount.getOrDefault(id, 0) == failedAfterAttempts) {
            eventPublisher.publishEvent(new ConnectionStateChangedEvent(id, connName, ConnectionState.RECONNECTING, ConnectionState.FAILED, "Подключение не удалось"));
        }
    }

    public void disconnect(Long connectionId) {
        ReentrantLock l = lockFor(connectionId);
        l.lock();
        try {
            stopPoller(connectionId);
            OpcDaClient client = clients.remove(connectionId);
            if (client != null) {
                client.fastDisconnect();
                clearBackoff(connectionId);
                invalidateBrowseCache(connectionId);
            }
        } finally {
            l.unlock();
        }
    }

    public void reconnect(Long connectionId) {
        ReentrantLock l = lockFor(connectionId);
        l.lock();
        try {
            OpcDaClient client = clients.get(connectionId);
            if (client == null) return;
            invalidateBrowseCache(connectionId);
            stopPoller(connectionId);
            client.fastDisconnect();
            Thread.ofVirtual().name("opcda-reconnect-" + connectionId).start(() -> {
                try {
                    OpcDaClient fresh = new OpcDaClient(
                            client.getConnectionConfig(), tagRegistry,
                            credentialsResolver, eventPublisher);
                    fresh.setBrowsePathSeparators(browsePathSeparators);
                    fresh.connect();
                    ReentrantLock inner = lockFor(connectionId);
                    inner.lock();
                    try {
                        clients.put(connectionId, fresh);
                        clearBackoff(connectionId);
                        startPoller(connectionId, fresh);
                    } finally {
                        inner.unlock();
                    }
                } catch (Exception e) {
                    scheduleRetry(connectionId);
                    markTagsLost(connectionId, "Bad_NotConnected");
                    publishFailedOnce(connectionId, client.getConnectionConfig().getName());
                }
            });
        } finally {
            l.unlock();
        }
    }


    public void invalidateBrowseCache(Long connectionId) {
        browseCache.remove(connectionId);
        browseCacheTime.remove(connectionId);
    }

    public CompletableFuture<List<BrowseNodeDto>> browseAsync(Long connectionId) {
        long now = System.currentTimeMillis();
        Long lastUpdate = browseCacheTime.get(connectionId);
        if (lastUpdate != null && now - lastUpdate < browseCacheTtlMs) {
            List<BrowseNodeDto> cached = browseCache.get(connectionId);
            if (cached != null) return CompletableFuture.completedFuture(cached);
        }
        CompletableFuture<List<BrowseNodeDto>> inFlight = browseInFlight.get(connectionId);
        if (inFlight != null) return inFlight;
        ReentrantLock l = lockFor(connectionId);
        l.lock();
        try {
            inFlight = browseInFlight.get(connectionId);
            if (inFlight != null) return inFlight;
            OpcDaClient client = clients.get(connectionId);
            if (client == null || !client.isConnected()) {
                throw new IllegalStateException("Сервер не готов. Статус: " + getReportedState(connectionId));
            }
            CompletableFuture<List<BrowseNodeDto>> future = new CompletableFuture<>();
            browseInFlight.put(connectionId, future);
            Thread.ofVirtual().name("opcda-browse-" + connectionId).start(() -> {
                try {
                    List<BrowseNodeDto> result = client.browseTree();
                    browseCache.put(connectionId, result);
                    browseCacheTime.put(connectionId, System.currentTimeMillis());
                    future.complete(result);
                } catch (Throwable t) { future.completeExceptionally(t); }
                finally { browseInFlight.remove(connectionId, future); }
            });
            return future;
        } finally {
            l.unlock();
        }
    }

    public List<BrowseNodeDto> browse(Long connectionId) throws Exception {
        if (isVaadinUiThread()) throw new IllegalStateException("browse() blocks UI thread. Use browseAsync().");
        try { return browseAsync(connectionId).get(); }
        catch (java.util.concurrent.ExecutionException e) {
            throw (e.getCause() instanceof Exception ex) ? ex : new RuntimeException(e.getCause());
        }
    }

    public Optional<OpcDaClient> getClient(Long connectionId) { return Optional.ofNullable(clients.get(connectionId)); }
    public Map<Long, OpcDaClient> getAllClients() { return Map.copyOf(clients); }

    /**
     * Фоновая страховка реконнекта (поллеры сами держат подписки).
     *
     * Фикс 2 (прогон 30.09 01:57): РАНЬШЕ попытки шли ПОСЛЕДОВАТЕЛЬНО в scheduling-потоке:
     * один мёртвый хост = до 20 с (OS TCP connect timeout), 6 хостов = ~2 мин на проход,
     * и все стояли в очереди (замер: InSAT ждал 26 с). Теперь scheduling-поток только
     * собирает кандидатов (миллисекунды), каждая попытка — свой ВТ. Health-check из
     * цикла УБРАТ: его делают поллеры (1 Гц) — минус двойной dispose и дубли
     * WARN «Health check failed» в одну миллисекунду (01:55:46.633).
     */
    @Scheduled(fixedDelayString = "${app.opcda.reconnect-check-interval-ms:5000}")
    public void checkAndReconnect() {
        // 1. Мёртвые клиенты из пула: connected=false уже выставил поллер (markConnectionLost)
        clients.forEach((id, client) -> {
            if (!client.isConnected()) dispatchReconnect(id);
        });

        // 2. Включённые в БД, но без клиента (старт, CREATED/ENABLED мимо lifecycle)
        connectionRepository.findAll().stream()
                .filter(OpcDaConnection::getEnabled)
                .filter(conn -> !clients.containsKey(conn.getId()))
                .forEach(conn -> dispatchReconnect(conn.getId()));
    }


    /**
     * Фикс 2: одна попытка реконнекта — один ВТ. Попытки разных подключений идут
     * ПАРАЛЛЕЛЬНО: мёртвый 192.168.56.10 больше не задерживает локальные симуляторы.
     * attemptReconnect/tryCheck внутри сами синхронизируются на lockFor(id) и
     * перепроверяют shouldTry (backoff), поэтому гонка с lifecycle-подключением безопасна.
     */
    private void dispatchReconnect(Long id) {
        // Ручной разрыв / фатальная ошибка: реконнект не нужен вовсе — не спавним ВТ
        // и не берём слот reconnectInFlight (иначе каждые 5 с холостая задача).
        if (forceDisconnected.contains(id)) return;
        if (!reconnectInFlight.add(id)) return;          // уже в полёте с прошлого тика     // уже в полёте с прошлого тика
        Thread.ofVirtual().name("auto-reconnect-" + id).start(() -> {
            try {
                if (!shouldTry(id)) return;              // backoff мог уйти вперёд
                if (clients.containsKey(id)) {
                    attemptReconnect(id);                // мёртвый клиент: полный rebind
                } else {
                    connectionRepository.findById(id).ifPresent(this::tryConnect);
                }
            } catch (Exception e) {
                log.debug("Reconnect dispatch failed for {}: {}", id, e.getMessage());
            } finally {
                reconnectInFlight.remove(id);
            }
        });
    }

    private void attemptReconnect(Long id) {
        if (!shouldTry(id)) return;
        ReentrantLock l = lockFor(id);
        l.lock();
        try {
            if (forceDisconnected.contains(id)) {
                log.warn("attemptReconnect  отклонён: у подключения {} активен Force Disconnect "
                        + "(фатальная ошибка или ручной разрыв). Снимите его на экране "
                        + "Servers & Tags (колонка Detach) или перезапустите шлюз.", id);
                return;
            }
            OpcDaClient client = clients.get(id);
            if (client != null && client.isConnected()) return;
            String name = client != null ? client.getConnectionConfig().getName() : ("id=" + id);
            OpcDaClient fresh = null;
            try {
                stopPoller(id);
                if (client != null) client.fastDisconnect();
                OpcDaConnection conn = connectionRepository.findById(id).orElse(null);
                if (conn == null || !Boolean.TRUE.equals(conn.getEnabled())) {
                    if (client != null) client.markConnectionLost();
                    scheduleRetry(id);
                    markTagsLost(id, "Bad_NotConnected");
                    return;
                }
                fresh = new OpcDaClient(conn, tagRegistry, credentialsResolver, eventPublisher);
                fresh.setBrowsePathSeparators(browsePathSeparators);
                fresh.connect();
                if (forceDisconnected.contains(id)) {
                    log.info("attemptReconnect for '{}' completed but force-disconnect happened — aborting", name);
                    try { fresh.fastDisconnect(); } catch (Exception ignore) {}
                    markTagsLost(id, "Bad_DisconnectedByUser");
                    return;
                }
                clients.put(id, fresh);
                clearBackoff(id);
                startPoller(id, fresh);
            } catch (Exception e) {
                if (isPermanentError(e) && !forceDisconnected.contains(id)) {
                    forceDisconnected.add(id);
                    markTagsLost(id, "Bad_Configuration");
                    return;
                }
                if (client != null) client.markConnectionLost();
                scheduleRetry(id);
                markTagsLost(id, "Bad_NotConnected");
                publishFailedOnce(id, name);
            }
        } finally {
            l.unlock();
        }
    }
    /**
     * Принудительное отключение всех OPC DA клиентов (Shutdown All).
     * Теги автоматически получат Bad_DisconnectedByUser, что погасит их в UA и MQTT.
     */
    public void shutdownAll() {
        log.info("Executing global shutdown of all DA clients...");
        new ArrayList<>(clients.keySet()).forEach(id -> {
            if (!forceDisconnected.contains(id)) {
                toggleForceDisconnect(id);
            }
        });
    }
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onTagConfigChanged(TagConfigChangedEvent event) {
        if (event.connectionId() != null) {
            ConnectionPoller poller = pollers.get(event.connectionId());
            if (poller != null) poller.wakeUp();
            return;
        }
        if (event.tagId() == null) { pollers.values().forEach(ConnectionPoller::wakeUp); }
    }

    private void startPoller(Long id, OpcDaClient client) {
        stopPoller(id);
        ConnectionPoller poller = new ConnectionPoller(client, tagRepository, tagRegistry, pollingIntervalMs, healthCheckDivider);
        pollers.put(id, poller);
        Thread.ofVirtual().name("opc-poller-" + id).start(poller);
    }

    private void stopPoller(Long id) {
        ConnectionPoller poller = pollers.remove(id);
        if (poller != null) poller.stop();
    }

    private boolean shouldTry(Long id) { return System.currentTimeMillis() >= nextAttemptAt.getOrDefault(id, 0L); }

    private void scheduleRetry(Long id) {
        int attempts = attemptCount.merge(id, 1, Integer::sum);
        long base = connectionRepository.findById(id).map(OpcDaConnection::getReconnectIntervalMs).filter(ms -> ms >= 1000).map(Integer::longValue).orElse(RETRY_BASE_MS);
        long cap = Math.max(RETRY_MAX_MS, base);
        long backoff = Math.min(cap, base << Math.min(attempts - 1, 10));
        nextAttemptAt.put(id, System.currentTimeMillis() + backoff);
    }

    private void clearBackoff(Long id) {
        nextAttemptAt.remove(id);
        attemptCount.remove(id);
    }
    private ReentrantLock lockFor(Long id) {
        return (ReentrantLock) locks.computeIfAbsent(id, k -> new ReentrantLock());
    }
}