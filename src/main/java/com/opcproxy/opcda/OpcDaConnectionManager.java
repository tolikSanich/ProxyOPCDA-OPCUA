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
import com.opcproxy.rest.dto.RestDtos;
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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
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
    private static final long RETRY_BASE_MS = 5_000;
    private static final long RETRY_MAX_MS = 60_000;
    // Кэш для браузинга (ТЗ §5.2.6: кэширование результатов на сессию или TTL)
    private static final long BROWSE_CACHE_TTL_MS = 60_000; // 60 секунд
    /**
     * ТЗ §11.5.1: защита от вызова DCOM из UI-потока Vaadin (T-33).
     * Рефлексия с кэшированием — слой opcda не зависит от Vaadin.
     */
    private static final Method UI_GET_CURRENT;

    static {
        Method m = null;
        try {
            m = Class.forName("com.vaadin.flow.component.UI").getMethod("getCurrent");
        } catch (ClassNotFoundException | NoSuchMethodException e) { /* Vaadin вне classpath — не UI */ }
        UI_GET_CURRENT = m;
    }
    private final SystemSettingRepository settingRepository;
    // ^ @RequiredArgsConstructor подхватит автоматически (слой opcda -> persistence — чистый)
    private final OpcDaConnectionRepository connectionRepository;
    private final TagRepository tagRepository;
    /** Q-12: успешный connect отмечает привязку как верифицированную. */
    private final OpcDaConnectionUserOpcRepository bindingRepository;

    private final TagRegistry tagRegistry;
    private final ConnectionCredentialsResolver credentialsResolver;
    /**
     * Фикс 2: реконнекты «в полёте» — защита от шторма повторных диспатчей каждым тиком.
     */
    private final Set<Long> reconnectInFlight = ConcurrentHashMap.newKeySet();

    private final Map<Long, OpcDaClient> clients = new ConcurrentHashMap<>();
    private final Map<Long, ConnectionPoller> pollers = new ConcurrentHashMap<>();

    private final ApplicationEventPublisher eventPublisher;

    /**
     * P2-6: базовый цикл поллера (раньше ключ в yml висел мёртвым).
     */
    @Value("${app.opcda.polling-interval-ms:1000}")
    private long pollingIntervalMs;

    /**
     * P2-7: каждый N-й цикл — полный DCOM health-check (getServerState —
     * это реальный сетевой вызов; для ферм с десятками серверов — поднять до 5–10).
     */
    @Value("${app.opcda.health-check-divider:1}")
    private int healthCheckDivider;

    /** P-F: N подряд неудачных попыток => FAILED в UI/REST/UA (backoff продолжается). */
    @Value("${app.opcda.failed-after-attempts:5}")
    private int failedAfterAttempts;

    private static final String KEY_MAX_CONNECTIONS = "opcda.maxConnections";
    /** Дефолт 30: целевой масштаб 15 серверов (ТЗ 5.0 §14-2) + запас на стенде. */
    private static final int DEFAULT_MAX_CONNECTIONS = 30;

    /** Дедупликация браузинга: параллельные диалоги/REST прицепляются к ОДНОМУ DCOM-запросу. */
    private final Map<Long, CompletableFuture<List<BrowseNodeDto>>> browseInFlight =
            new ConcurrentHashMap<>();

    private final Map<Long, List<BrowseNodeDto>> browseCache = new ConcurrentHashMap<>();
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
        // P0-4: последовательные блокирующие DCOM-коннекты (до 20 c на мёртвый хост,
        // rpc.socketTimeout=15 c + SMB-резолв) задерживали ApplicationReady и старт
        // OPC UA-сервера. Переносим в ВТ; страховка — checkAndReconnect (тик 5 c).
        long enabled = connectionRepository.findAll().stream()
                .filter(OpcDaConnection::getEnabled).count();
        log.info("OPC DA Connection Manager initialized: {} enabled connection(s) — "
                        + "стартовые коннекты выполняет checkAndReconnect (первый тик, ВТ)",
                enabled);
//        connectionRepository.findAll().stream()
//                .filter(OpcDaConnection::getEnabled)
//                .forEach(conn -> Thread.ofVirtual()
//                        .name("opcda-startup-" + conn.getId())
//                        .start(() -> {
//                            if (!tryConnect(conn)) {
//                                log.warn("Startup connect failed for '{}' — background backoff retry",
//                                        conn.getName());
//                            }
//                        }));
    }

    private int maxConnections() {
        try {
            return settingRepository.findById(KEY_MAX_CONNECTIONS)
                    .map(s -> Integer.parseInt(s.getValue()))
                    .filter(n -> n > 0)
                    .orElse(DEFAULT_MAX_CONNECTIONS);
        } catch (Exception e) {
            return DEFAULT_MAX_CONNECTIONS;
        }
    }

    private static boolean isVaadinUiThread() {
        if (UI_GET_CURRENT == null) return false;
        try {
            return UI_GET_CURRENT.invoke(null) != null;
        } catch (Exception e) {
            return false;
        }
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
            if (!clients.containsKey(id) && clients.size() >= maxConnections()) {
                log.warn("Лимит подключений достигнут ({}) — '{}' отклонён (Settings → OPC DA)",
                        maxConnections(), connection.getName());
                scheduleRetry(id);      // без шторма: backoff 5–60 c по reconnectIntervalMs
                eventPublisher.publishEvent(new ConnectionStateChangedEvent(
                        id, connection.getName(),
                        ConnectionState.DISCONNECTED, ConnectionState.RECONNECTING,
                        "Достигнут лимит подключений (" + maxConnections()
                                + ") — увеличьте Max Connections в Settings → OPC DA"));
                return false;
            }
            try {
                OpcDaClient client = new OpcDaClient(connection, tagRegistry, credentialsResolver, eventPublisher);
                client.connect();
                clients.put(id, client);
                clearBackoff(id);
                startPoller(id, client);
                markBindingVerified(id);   // Q-12: только УСПЕХ — ошибки backoff-ретраев
                // не флипают статус (иначе шум FAILED раз в 5–60 с)
                log.info("Successfully connected to OPC DA server: {}", connection.getName());
                return true;
            } catch (Exception e) {
                scheduleRetry(id);
                if (connectionRepository.findById(id)
                        .map(c -> !tagRepository.findActiveDaByConnection(id, SourceType.DA).isEmpty())
                        .orElse(false)) {
                    markTagsLost(id, connection.getName());
                }
                eventPublisher.publishEvent(new ConnectionStateChangedEvent(
                        id, connection.getName(),
                        ConnectionState.DISCONNECTED, ConnectionState.RECONNECTING,
                        "Подключение не удалось, повтор по расписанию (backoff): " + e.getMessage()));
                publishFailedOnce(id, connection.getName());   // P-F
                // P0-5: WARN только на первой попытке; эхо повторов (раз в 5–60 c) — DEBUG
                int attempt = attemptCount.getOrDefault(id, 0);   // scheduleRetry уже инкрементнул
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
    // --- markTagsLost(): S-1 — запрос своего подключения вместо full-scan ---
    private void markTagsLost(Long connectionId, String connName) {
        java.time.Instant now = java.time.Instant.now();
        int n = 0;
        for (Tag t : tagRepository.findActiveDaByConnection(
                connectionId, com.opcproxy.persistence.enums.SourceType.DA)) {
            var cur = tagRegistry.getTagValue(t.getId());
            if (cur.isEmpty() || !"Bad_NotConnected".equals(cur.get().getQuality())) {
                tagRegistry.updateTagValue(t.getId(), null, "Bad_NotConnected", now);
                n++;
            }
        }
        if (n > 0) log.info("'{}': {} tag(s) -> Bad_NotConnected (manager)", connName, n);
    }

    /** Q-12: успешный connect = креды привязки живые. Неудачи НЕ пишем — их
     *  фиксирует Test-сервис (осознанная проверка), а не backoff-шторм. */
    private void markBindingVerified(Long connectionId) {
        try {
            bindingRepository.findByConnectionId(connectionId).ifPresent(b -> {
                b.setLastVerifiedAt(java.time.LocalDateTime.now());
                b.setLastVerifyStatus(com.opcproxy.persistence.entity.OpcDaConnectionUserOpc
                        .VerifyStatus.OK);
                bindingRepository.save(b);
            });
        } catch (Exception e) {
            log.debug("markBindingVerified({}) failed: {}", connectionId, e.getMessage());
        }
    }
    /**
     * Этап 3-фикс B + Д-1: агрегированное состояние. isFailed() вынесен публичным —
     * ServerStatusOpcUaService должен держать FAILED, пока счётчик не снят успехом
     * (clearBackoff). UI уже ходит через getReportedState — теперь и UA-узел честен.
     */
    public ConnectionState getReportedState(Long id) {
        OpcDaClient client = clients.get(id);
        if (client != null && client.isConnected()) {
            return ConnectionState.CONNECTED;
        }
        Integer attempts = attemptCount.get(id);   // clearBackoff() снимает после успеха
        if (attempts != null) {
            return isFailed(id) ? ConnectionState.FAILED : ConnectionState.RECONNECTING;
        }
        return ConnectionState.DISCONNECTED;
    }

    /** Д-1 (P-F): достигнут ли порог N подряд неудач. */
    public boolean isFailed(Long id) {
        Integer attempts = attemptCount.get(id);
        return attempts != null && attempts >= failedAfterAttempts;
    }

    /**
     * P-F: публикация FAILED ровно один раз — на N-й подряд неудаче
     * (проверка == порога: счётчик монотонно растёт до clearBackoff, >= дало бы
     * повтор на каждой следующей попытке). Backoff продолжается: при успехе
     * штатная цепочка CONNECTING→CONNECTED перекроет FAILED.
     */
    private void publishFailedOnce(Long id, String connName) {
        if (attemptCount.getOrDefault(id, 0) == failedAfterAttempts) {
            eventPublisher.publishEvent(new ConnectionStateChangedEvent(
                    id, connName, ConnectionState.RECONNECTING, ConnectionState.FAILED,
                    failedAfterAttempts + " попыток подключения подряд не удались — "
                            + "проверьте хост, DCOM и учётные данные"));
        }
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
                publishFailedOnce(connectionId, client.getConnectionConfig().getName());    // P-F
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
     * ФИКС «первого раза» автоимпорта (ТЗ §5.2.6, ТЗ 5.1 ФТ-ДА-07):
     *  1) состояние подключения проверяется СИНХРОННО и попадает в текст ошибки
     *     с текущим статусом (было: безликое "Connection not active or not found"
     *     при ещё идущем CONNECTING);
     *  2) дедупликация in-flight: повторное открытие диалога прицепляется к тому же
     *     future — отмена диалога НЕ отменяет DCOM-вызов, поэтому второй заход
     *     раньше конкурировал с брошенным первым (двойная нагрузка на канал),
     *     а теперь честно ждёт ОДИН запрос и получает результат;
     *  3) сам DCOM-обход — в собственном ВТ (T-33: никогда не из UI-потока).
     */
    public CompletableFuture<List<BrowseNodeDto>> browseAsync(Long connectionId) {
        long now = System.currentTimeMillis();
        Long lastUpdate = browseCacheTime.get(connectionId);
        if (lastUpdate != null && now - lastUpdate < BROWSE_CACHE_TTL_MS) {
            List<BrowseNodeDto> cached = browseCache.get(connectionId);
            if (cached != null) return CompletableFuture.completedFuture(cached);
        }
        CompletableFuture<List<BrowseNodeDto>> inFlight = browseInFlight.get(connectionId);
        if (inFlight != null) return inFlight;

        synchronized (lockFor(connectionId)) {
            inFlight = browseInFlight.get(connectionId);
            if (inFlight != null) return inFlight;

            OpcDaClient client = clients.get(connectionId);
            if (client == null || !client.isConnected()) {
                // Честный диагноз вместо «not found»: пользователь видит, ЧТО делать
                throw new IllegalStateException("Сервер ещё не готов (статус: "
                        + getReportedState(connectionId)
                        + "). DCOM-браузинг требует живого канала — повторите через несколько секунд.");
            }
            CompletableFuture<List<BrowseNodeDto>> future = new CompletableFuture<>();
            browseInFlight.put(connectionId, future);
            Thread.ofVirtual().name("opcda-browse-" + connectionId).start(() -> {
                try {
                    List<BrowseNodeDto> result = client.browseTree();
                    browseCache.put(connectionId, result);
                    browseCacheTime.put(connectionId, System.currentTimeMillis());
                    future.complete(result);
                } catch (Throwable t) {
                    future.completeExceptionally(t);
                } finally {
                    browseInFlight.remove(connectionId, future);  // двухаргументный remove — только свой
                }
            });
            return future;
        }
    }
    /**
     * Синхронный браузинг (REST FR-REST-03, BrowseView, TagSearchDialog).
     * Теперь: кеш -> in-flight (ждём ДОРАБОТЫВАЮЩИЙ первый запрос) -> browseAsync.
     * Тяжёлый DCOM-обход НЕ дублируется при конкурентных вызовах.
     */
    public List<BrowseNodeDto> browse(Long connectionId) throws Exception {
        if (isVaadinUiThread()) {
            throw new IllegalStateException(
                    "browse() блокирует поток до завершения DCOM-обхода — из UI вызывайте browseAsync() (T-33)");
        }
        long now = System.currentTimeMillis();
        Long lastUpdate = browseCacheTime.get(connectionId);
        if (lastUpdate != null && (now - lastUpdate) < BROWSE_CACHE_TTL_MS) {
            List<BrowseNodeDto> cached = browseCache.get(connectionId);
            if (cached != null) return cached;
        }
        try {
            return browseAsync(connectionId).get();
        } catch (java.util.concurrent.ExecutionException e) {
            throw (e.getCause() instanceof Exception ex) ? ex : new RuntimeException(e.getCause());
        }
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
     * <p>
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
            if (client != null && client.isConnected()) {
                log.debug("Reconnect skipped for {}: клиент жив (поднялся, пока ждали блокировку)", id);
                return;
            }
            String name = client != null ? client.getConnectionConfig().getName() : ("id=" + id);
            try {
                stopPoller(id);
                if (client != null) client.disconnect();

                OpcDaConnection conn = connectionRepository.findById(id).orElse(null);
                if (conn == null || !Boolean.TRUE.equals(conn.getEnabled())) {
                    if (client != null) client.markConnectionLost();
                    scheduleRetry(id);
                    markTagsLost(id, name);
                    publishFailedOnce(id, name);   // P-F: FAILED поверх RECONNECTING от markConnectionLost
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
                publishFailedOnce(id, name);
                int attempt = attemptCount.getOrDefault(id, 0);
                if (attempt <= 1) {
                    log.warn("Auto-reconnect failed for '{}': {}", name, e.getMessage());
                } else {
                    log.debug("Auto-reconnect retry #{} failed for '{}': {}",
                            attempt, name, e.getMessage());
                }
            }
        }
    }

    /**
     * ТЗ §11.7: поллеры просыпаются немедленно по TagConfigChangedEvent (AFTER_COMMIT —
     * иначе hash пересчитался бы по старым данным тега).
     * onTagConfigChanged(): агрегированное событие (null connectionId) будит ВСЕХ
     */
    @TransactionalEventListener(
            phase = org.springframework.transaction.event.TransactionPhase.AFTER_COMMIT,
            fallbackExecution = true)
    public void onTagConfigChanged(TagConfigChangedEvent event) {
        if (event.connectionId() != null) {
            ConnectionPoller poller = pollers.get(event.connectionId());
            if (poller != null) poller.wakeUp();
            return;
        }
        if (event.tagId() == null) {                 // bulk (saveAll/deleteAll/setEnabledMany)
            pollers.values().forEach(ConnectionPoller::wakeUp);
        }
    }

    // ------------------------------------------------------------------
    // Поллеры (виртуальные потоки)
    // ------------------------------------------------------------------

    private void startPoller(Long id, OpcDaClient client) {
        stopPoller(id);
        ConnectionPoller poller = new ConnectionPoller(client, tagRepository, tagRegistry,
                                pollingIntervalMs, healthCheckDivider);   // P2-6/P2-7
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

    // --- scheduleRetry(): ФИКС — база backoff = reconnectIntervalMs ПОДКЛЮЧЕНИЯ (ТЗ 5.0 §5.1) ---
    private void scheduleRetry(Long id) {
        int attempts = attemptCount.merge(id, 1, Integer::sum);
        long base = retryBaseOf(id);
        long cap = Math.max(RETRY_MAX_MS, base);      // база > 60 c — уважаем настройку
        long backoff = Math.min(cap, base << Math.min(attempts - 1, 10));
        nextAttemptAt.put(id, System.currentTimeMillis() + backoff);
    }
    private long retryBaseOf(Long id) {
        try {
            return connectionRepository.findById(id)
                    .map(OpcDaConnection::getReconnectIntervalMs)
                    .filter(ms -> ms != null && ms >= 1000)
                    .map(Integer::longValue)
                    .orElse(RETRY_BASE_MS);
        } catch (Exception e) {
            return RETRY_BASE_MS;
        }
    }
    private void clearBackoff(Long id) {
        nextAttemptAt.remove(id);
        attemptCount.remove(id);
    }

    private Object lockFor(Long id) {
        return locks.computeIfAbsent(id, k -> new Object());
    }
}