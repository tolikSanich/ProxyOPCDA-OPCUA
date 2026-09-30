package com.opcproxy.opcda;

import com.opcproxy.opcda.async.ConnectionStateChangedEvent;
import com.opcproxy.opcda.async.TagConfigChangedEvent;
import com.opcproxy.opcda.credentials.ConnectionCredentialsResolver;
import com.opcproxy.persistence.entity.OpcDaConnection;
import com.opcproxy.persistence.entity.Tag;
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
import java.util.Set;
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
    /** Фикс 2: реконнекты «в полёте» — защита от шторма повторных диспатчей каждым тиком. */
    private final Set<Long> reconnectInFlight = ConcurrentHashMap.newKeySet();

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
        // P0-4: последовательные блокирующие DCOM-коннекты (до 20 c на мёртвый хост)
        // задерживали ApplicationReady и старт OPC UA-сервера. Переносим в ВТ;
        // страховкой остаётся checkAndReconnect (первый тик через 5 c).
        Thread.ofVirtual().name("opcda-startup-connect").start(() -> {
            connectionRepository.findAll().stream()
                    .filter(OpcDaConnection::getEnabled)
                    .forEach(conn -> {
                        if (!tryConnect(conn)) {
                            log.warn("Startup connect failed for '{}' — background backoff retry",
                                    conn.getName());
                        }
                    });
            log.info("OPC DA Connection Manager initialized. Active connections: {}", clients.size());
        });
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
                OpcDaClient client = new OpcDaClient(connection, tagRegistry, credentialsResolver, eventPublisher);
                client.connect();
                clients.put(id, client);
                clearBackoff(id);
                startPoller(id, client);
                log.info("Successfully connected to OPC DA server: {}", connection.getName());
                return true;
            } catch (Exception e) {
                scheduleRetry(id);
                markTagsLost(id, connection.getName());
                eventPublisher.publishEvent(new ConnectionStateChangedEvent(
                        id, connection.getName(),
                        ConnectionState.DISCONNECTED, ConnectionState.RECONNECTING,
                        "Подключение не удалось, повтор по расписанию (backoff): " + e.getMessage()));
                // P0-5: WARN — только первая попытка; повторы — DEBUG (нет эха раз в 5–60 c)
                int attempt = attemptCount.getOrDefault(id, 0); // scheduleRetry уже инкрементнул
                if (attempt <= 1) {
                    log.warn("Connect failed for '{}': {}", connection.getName(), e.getMessage());
                } else {
                    log.debug("Connect retry #{} failed for '{}': {}",
                            attempt, connection.getName(), e.getMessage());
                }
                return false;
            }
        }
    }
    /**
     * Fix G (T-26, §6 «обрыв → Bad_NotConnected ≤ 2 c»): единая точка менеджера.
     * Поллер гасит теги при СВОЁМ выходе, но если детектцию выиграл checkAndReconnect
     * (stopPoller поставил stopped до выхода поллера — прогон 30.09 01:35:57),
     * теги остались бы с застывшим Good. Здесь гасим во всех путях входа в backoff.
     * Idempotent: updateTagValue публикует событие только при изменении.
     */
    private void markTagsLost(Long connectionId, String connName) {
        java.time.Instant now = java.time.Instant.now();
        int n = 0;
        for (Tag t : tagRepository.findBySourceType(com.opcproxy.persistence.enums.SourceType.DA)) {
            if (Boolean.TRUE.equals(t.getEnabled()) && t.getConnection() != null
                    && connectionId.equals(t.getConnection().getId())) {
                // P0-5: считаем только ПЕРЕХОДЫ в Bad_NotConnected — при повторных
                // неудачных ретраях состояние уже Bad, лог не нужен
                var cur = tagRegistry.getTagValue(t.getId());
                if (cur.isEmpty() || !"Bad_NotConnected".equals(cur.get().getQuality())) {
                    tagRegistry.updateTagValue(t.getId(), null, "Bad_NotConnected", now);
                    n++;
                }
            }
        }
        if (n > 0) log.info("'{}': {} tag(s) -> Bad_NotConnected (manager)", connName, n);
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
                markTagsLost(connectionId, client.getConnectionConfig().getName());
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
            List<RestDtos.BrowseNodeDto> cached = browseCache.get(connectionId); // гонка с invalidate
            if (cached != null) {                       // НИКОГДА не отдаём null из кеша
                log.debug("Serving browse cache for connection {}", connectionId);
                return cached;
            }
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
        // 1. Мёртвые клиенты из пула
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
        if (!reconnectInFlight.add(id)) return;          // уже в полёте с прошлого тика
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
                markTagsLost(id, name);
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