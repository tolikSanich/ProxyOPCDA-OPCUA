package com.opcproxy.opcda;

import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.enums.SourceType;
import com.opcproxy.persistence.repository.TagRepository;
import com.opcproxy.tags.TagRegistry;
import lombok.extern.slf4j.Slf4j;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Collectors;

/**
 * Петля жизненного цикла одного подключения на виртуальном потоке.
 *
 * Обязанности:
 *  - поддерживать подписку (Async20, при неудаче — SyncAccess), пересоздавая
 *    её при изменении набора тегов / периода (изменения через UI
 *    подхватываются без рестарта);
 *  - health-check канала (checkAlive) каждый цикл;
 *  - при смерти канала выйти — менеджер поднимет reconnect + новый поллер.
 *
 * Все блокирующие операции (DCOM-вызовы, sleep) безопасны на VT.
 */
@Slf4j
public class ConnectionPoller implements Runnable {

    /** Сколько циклов (по 1 с) между проверками, что подписка вообще существует. */
    private static final int RESUBSCRIBE_CHECK_DIVIDER = 5;
    private static final long CYCLE_MS = 1000;
    private volatile Thread self;
    private volatile boolean stopped = false;

    private final OpcDaClient client;
    private final TagRepository tagRepository;
    private final TagRegistry tagRegistry;

    private volatile boolean running = true;
    /** hash набора (itemId + period) активной подписки. 0 = ещё не подписаны. */
    private int subscribedHash = 0;

    public ConnectionPoller(OpcDaClient client,
                            TagRepository tagRepository,
                            TagRegistry tagRegistry) {
        this.client = client;
        this.tagRepository = tagRepository;
        this.tagRegistry = tagRegistry;
    }

    public void stop() {
        stopped = true;
        running = false;
    }

    /** Немедленное пробуждение цикла (ТЗ §11.7). Permit у park не накапливается
     *  (максимум один) — повторные unpark безопасны. */
    public void wakeUp() {
        Thread t = self;
        if (t != null) java.util.concurrent.locks.LockSupport.unpark(t);
    }

    @Override
    public void run() {
        String name = client.getConnectionConfig().getName();
        this.self = Thread.currentThread();
        log.info("Poller (virtual) started for '{}'", name);

        int cycle = 0;
        boolean failed = false;                 // выход ИЗ-ЗА потери связи (не stop())
        while (running) {
            // Fix C: stop() мог прийти, пока мы были в parkNanos — выходим сразу
            if (stopped) break;

            try {
                if (!client.isConnected()) {
                    if (stopped) break;         // Fix E: клиент разбирает менеджер — тихо
                    failed = true;              // клиент помечен мёртвым ранее
                    break;
                }

                List<Tag> tags = tagsOfThisConnection();
                int desiredHash = desiredHash(tags);
                boolean needResubscribe = desiredHash != subscribedHash;

                boolean subscriptionMissing = (cycle % RESUBSCRIBE_CHECK_DIVIDER == 0)
                        && !tags.isEmpty()
                        && !client.isSubscribed();

                if (needResubscribe || subscriptionMissing) {
                    long period = periodOf(tags);
                    boolean ok = establishSubscription(tags, period, name);
                    if (ok) {
                        subscribedHash = desiredHash;
                    }
                }

                if (!client.checkAlive()) {
                    // Fix E (прогон 30.09 01:34:38): при НАМЕРЕННОМ останове
                    // (disable/delete/rebind) канал параллельно рвёт
                    // manager.disconnect() — это НЕ потеря связи: без WARN,
                    // без markConnectionLost (RECONNECTING не затрёт DISABLED),
                    // без failed=true (Bad_NotConnected не затрёт Bad_Disabled).
                    if (stopped) {
                        log.debug("'{}': останов менеджером во время health-check (disable/rebind/реконнект)", name);
                        break;
                    }
                    log.warn("'{}': health check failed, poller exits", name);
                    failed = true;
                    // T-17: единая точка «канал умер» — публикация RECONNECTING
                    client.markConnectionLost();
                    break;
                }

            } catch (Exception e) {
                client.handleConnectionFailure(e);
                log.debug("'{}': poll cycle error: {}", name, e.getMessage());
            }

            cycle++;
            // ТЗ 4.2 §6.6: parkNanos + unpark — мгновенная реакция на TagConfigChangedEvent
            java.util.concurrent.locks.LockSupport.parkNanos(
                    java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(CYCLE_MS));
            if (Thread.currentThread().isInterrupted()) break;
        }

        client.stopSubscription();

        // Этап 3-фикс B (T-26): гасим теги только при потере связи,
        // не при stop() от менеджера (disable уже поставил Bad_Disabled).
        if (!stopped && failed) {
            markTagsConnectionLost();
        }
        log.info("Poller (virtual) stopped for '{}' (failed={})", name, failed);
    }
    /** T-26: теги недоступного сервера -> Bad_NotConnected, значение null. */
    private void markTagsConnectionLost() {
        Instant now = Instant.now();
        int n = 0;
        for (Tag t : tagsOfThisConnection()) {
            tagRegistry.updateTagValue(t.getId(), null, "Bad_NotConnected", now);
            n++;
        }
        log.info("'{}': {} tag(s) marked Bad_NotConnected (connection lost)",
                client.getConnectionConfig().getName(), n);
    }
    // ------------------------------------------------------------------
    // Подписка: Async20 -> SyncAccess fallback
    // ------------------------------------------------------------------

    /**
     * Устанавливает подписку. Порядок:
     *   1. Если тегов нет — просто сбрасываем текущую подписку.
     *   2. Если клиент ещё считает Async20 поддерживаемым — пробуем Async20.
     *      При ЛЮБОЙ ошибке (в т.ч. silent failure внутри bind()) помечаем
     *      Async20 недоступным и переходим к п.3.
     *   3. Пробуем SyncAccess. Если и он падает — пробрасываем исключение,
     *      внешний catch вызовет handleConnectionFailure.
     *
     * @return true, если подписка успешно установлена (или тегов нет).
     */
    private boolean establishSubscription(List<Tag> tags, long period, String name)
            throws Exception {

        // --- Нет тегов: останавливаем любую текущую подписку ---
        if (tags.isEmpty()) {
            try {
                client.stopSubscription();
            } catch (Exception e) {
                log.debug("'{}': stopSubscription for empty tag set failed: {}",
                        name, e.getMessage());
            }
            log.debug("'{}': no tags to subscribe", name);
            return true;
        }

        // --- Пытаемся Async20 (если ещё не помечен как нерабочий) ---
        if (client.isAsyncSupported()) {
            try {
                log.debug("'{}': attempting Async20 subscription for {} tags", name, tags.size());
                client.subscribeAsyncAll(tags, period, this::onValue);
                log.info("'{}': Async20 subscription established ({} tags)", name, tags.size());
                return true;
            } catch (Exception e) {
                log.warn("'{}': Async20 subscription failed ({}), switching to SyncAccess: {}",
                        name, e.getClass().getSimpleName(), e.getMessage());
                client.setAsyncSupported(false);
                // НЕ пробрасываем — идём в SyncAccess
            }
        }

        // --- Fallback: SyncAccess ---
        try {
            int n = client.subscribeAll(tags, period, this::onValue);
            log.info("'{}': SyncAccess subscription established ({} of {} tags)",
                    name, n, tags.size());
            return true;
        } catch (Exception e) {
            log.warn("'{}': SyncAccess subscription failed: {}", name, e.getMessage());
            throw e;   // внешний catch -> handleConnectionFailure
        }
    }

    private void onValue(Long tagId, Object value, String quality, Instant ts) {
        tagRegistry.updateTagValue(tagId, value, quality, ts);
    }

    // ------------------------------------------------------------------
    // Хелперы
    // ------------------------------------------------------------------

    private List<Tag> tagsOfThisConnection() {
        Long connId = client.getConnectionId();
        return tagRepository.findBySourceType(SourceType.DA).stream()
                .filter(t -> Boolean.TRUE.equals(t.getEnabled()))
                .filter(t -> t.getConnection() != null
                        && connId.equals(t.getConnection().getId()))
                .filter(t -> t.getSourceItemId() != null
                        && !t.getSourceItemId().isBlank())
                .collect(Collectors.toList());
    }

    private long periodOf(List<Tag> tags) {
        return tags.isEmpty()
                ? client.getConnectionConfig().getDefaultRefreshPeriodMs()
                : tags.stream()
                .map(Tag::getRefreshPeriodMs)
                .filter(Objects::nonNull)
                .min(Integer::compare)     // самый быстрый тег задаёт период группы
                .map(Integer::longValue)
                .orElse(Long.valueOf(
                        client.getConnectionConfig().getDefaultRefreshPeriodMs()));
    }

    private int desiredHash(List<Tag> tags) {
        return Objects.hash(
                tags.stream().map(Tag::getId).sorted().collect(Collectors.toList()),
                periodOf(tags));
    }
}