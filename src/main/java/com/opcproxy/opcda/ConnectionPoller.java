package com.opcproxy.opcda;

import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.enums.SourceType;
import com.opcproxy.persistence.repository.TagRepository;
import com.opcproxy.tags.TagRegistry;
import lombok.extern.slf4j.Slf4j;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Collectors;

/**
 * Петля жизненного цикла одного подключения на виртуальном потоке
 * (ТЗ 5.0 §4 «ConnectionPoller», ТЗ 4.2 §6.6).
 *
 * Правки масштабирования (15 серверов / 6000–7000 тегов):
 *  - S-0 (БАГ): LockSupport.parkNanos теперь РЕАЛЬНО выполняется — раньше
 *    результат toNanos() выбрасывался и цикл крутился без паузы
 *    (busy-loop: 100% CPU carrier-потоков + DCOM health-check штормом);
 *  - S-1: набор тегов — кеш 5 с + запрос ТОЛЬКО своего подключения
 *    (было: findBySourceType(DA) по всем тегам шлюза каждый цикл каждого поллера);
 *  - S-6-adj: desiredHash учитывает период КАЖДОГО тега — подписки
 *    бакетируются по периодам внутри OpcDaClient (см. 3.5).
 */
@Slf4j
public class ConnectionPoller implements Runnable {

    private static final int RESUBSCRIBE_CHECK_DIVIDER = 5;
    /** S-1: TTL кеша набора тегов (страховка, если событие конфигурации потерялось). */
    private static final long TAG_CACHE_TTL_MS = 5_000;

    private volatile Thread self;
    private volatile boolean stopped = false;
    private final long cycleMs;
    private final int healthCheckDivider;
    private final OpcDaClient client;
    private final TagRepository tagRepository;
    private final TagRegistry tagRegistry;

    private volatile boolean running = true;
    private int subscribedHash = 0;

    /** S-1: кеш тегов подключения; инвалидация — wakeUp() по TagConfigChangedEvent. */
    private volatile List<Tag> cachedTags = List.of();
    private volatile long cacheAt = 0;

    public ConnectionPoller(OpcDaClient client, TagRepository tagRepository,
                            TagRegistry tagRegistry, long cycleMs, int healthCheckDivider) {
        this.client = client;
        this.tagRepository = tagRepository;
        this.tagRegistry = tagRegistry;
        this.cycleMs = Math.max(100, cycleMs);
        this.healthCheckDivider = Math.max(1, healthCheckDivider);
    }

    public void stop() {
        stopped = true;
        running = false;
        wakeUp();                       // S-0: немедленный выход из parkNanos
    }

    /** Немедленное пробуждение цикла + сброс кеша тегов (ТЗ 4.2 §6.6, §11.7). */
    public void wakeUp() {
        cacheAt = 0;                    // S-1: конфигурация тегов изменилась
        Thread t = self;
        if (t != null) LockSupport.unpark(t);
    }

    @Override
    public void run() {
        String name = client.getConnectionConfig().getName();
        this.self = Thread.currentThread();
        log.info("Poller (virtual) started for '{}'", name);

        int cycle = 0;
        boolean failed = false;         // выход ИЗ-ЗА потери связи (не stop())
        while (running) {
            if (stopped) break;

            try {
                if (!client.isConnected()) {
                    log.debug("'{}': останов менеджером во время health-check (disable/rebind/реконнект)", name);
                    if (stopped) break;
                    failed = true;
                    break;
                }

                List<Tag> tags = tagsOfThisConnection();
                int desiredHash = desiredHash(tags);
                boolean needResubscribe = desiredHash != subscribedHash;

                boolean subscriptionMissing = (cycle % RESUBSCRIBE_CHECK_DIVIDER == 0)
                        && !tags.isEmpty()
                        && !client.isSubscribed();

                if (needResubscribe || subscriptionMissing) {
                    if (establishSubscription(tags, periodOf(tags), name)) {
                        subscribedHash = desiredHash;
                    }
                }

                // P2-7: полный DCOM-вызов — раз в healthCheckDivider циклов
                if (cycle % healthCheckDivider == 0 && !client.checkAlive()) {
                    if (stopped) {
                        log.debug("'{}': останов менеджером во время health-check", name);
                        break;
                    }
                    log.warn("'{}': health check failed, poller exits", name);
                    failed = true;
                    client.markConnectionLost();       // T-17: единая точка «канал умер»
                    break;
                }

            } catch (Exception e) {
                client.handleConnectionFailure(e);
                log.debug("'{}': poll cycle error: {}", name, e.getMessage());
            }

            cycle++;
            // ===== S-0 (ФИКС busy-loop): реальный паркинг на cycleMs =====
            // Permit у parkNanos не накапливается (максимум один) — повторные
            // unpark из wakeUp()/stop() безопасны.
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(cycleMs));
            if (stopped) break;
            if (Thread.currentThread().isInterrupted()) break;
        }

        client.stopSubscription();

        // T-26: гасим теги только при потере связи (disable уже поставил Bad_Disabled)
        if (!stopped && failed) {
            markTagsConnectionLost();
        }
        log.info("Poller (virtual) stopped for '{}' (failed={})", name, failed);
    }

    /** T-26: теги недоступного сервера -> Bad_NotConnected. */
    private void markTagsConnectionLost() {
        Instant now = Instant.now();
        int n = 0;
        for (Tag t : tagsOfThisConnection()) {
            tagRegistry.updateTagValue(t.getId(), null, "Bad_NotConnected", now);
            n++;
        }
        log.info("'{}': {} tag(s) marked Bad_NotConnected", client.getConnectionConfig().getName(), n);
    }

    // ------------------------------------------------------------------
    // Подписка: Async20 -> SyncAccess fallback (логика без изменений)
    // ------------------------------------------------------------------

    private boolean establishSubscription(List<Tag> tags, long period, String name) throws Exception {

        // FIX: j-Interop 2.1.8 падает (NPE в VariantBody.decode) на JICurrency, JIArray,
        // и тегах с намеренной ошибкой чтения/записи (Read Error, Write Error, Write Only).
        // Фильтруем их, чтобы SyncAccess не умирал и не рвал DCOM-канал.

        if (tags.isEmpty()) {
            log.warn("'{}': All tags filtered out (unsupported types), stopping subscription", name);
            try { client.stopSubscription(); } catch (Exception e) { log.debug("'{}': {}", name, e.getMessage()); }
            return true;
        }

        if (client.isAsyncSupported() && !Boolean.TRUE.equals(client.getConnectionConfig().getDisableAsync20())) {
            try {
                client.subscribeAsyncAll(tags, period, this::onValue);
                log.info("'{}': Async20 subscription established ({} tags)", name, tags.size());
                return true;
            } catch (Exception e) {
                log.warn("'{}': Async20 failed ({}), switching to SyncAccess",
                        name, e.getMessage());
                client.setAsyncSupported(false);
            }
        }
        try {
            tags = tags.stream()
                    .filter(t -> {
                        String id = t.getSourceItemId();
                        if (id == null) return false;
                        String lower = id.toLowerCase(Locale.ROOT);

                        // Существующий фильтр
                        if (lower.contains("uint8") || lower.contains("uint16")) {
                            log.debug("Filtered unsupported UInt item '{}' from subscription", id);
                            return false;
                        }

                        // НОВЫЙ ФИЛЬТР: Matrikon роняет сессию на Write Only / ArrayOf /
                        // Read Error / Write Error, а также на VT_CY (Money) и массиве
                        // качеств (Qualities) — j-Interop 2.1.8 NPE в VariantBody.decode.
                        if (lower.contains("write only") || lower.contains("arrayof")
                                || lower.contains("read error") || lower.contains("write error")
                                || lower.endsWith(".money") || lower.endsWith(".qualities")) {
                            log.debug("Filtered problematic item '{}' from subscription", id);
                            return false;
                        }

                        return true;
                    })
                    .collect(Collectors.toList());
            int n = client.subscribeAll(tags, period, this::onValue);
            log.info("'{}': SyncAccess established ({} of {} tags)", name, n, tags.size());
            return true;
        } catch (Exception e) {
            log.warn("'{}': SyncAccess failed: {}", name, e.getMessage());
            throw e;
        }
    }

    private void onValue(Long tagId, Object value, String quality, Instant ts) {
        tagRegistry.updateTagValue(tagId, value, quality, ts);
    }

    // ------------------------------------------------------------------
    // Хелперы
    // ------------------------------------------------------------------

    /**
     * S-1 (КРИТИЧНО для 7000 тегов): теги ТОЛЬКО этого подключения из БД,
     * с кешем. Было: tagRepository.findBySourceType(DA) + фильтр в памяти —
     * 15 поллеров × все теги шлюза × каждую секунду.
     * EntityGraph(connection) обязателен: Tag.connection EAGER, без джойна
     * получили бы N+1 селектов (ТЗ 5.1 ФТ-ДА-04, НФТ-06).
     */
    private List<Tag> tagsOfThisConnection() {
        long now = System.currentTimeMillis();
        List<Tag> cache = cachedTags;
        if (cacheAt == 0 || now - cacheAt > TAG_CACHE_TTL_MS) {
            cache = tagRepository.findActiveDaByConnection(
                    client.getConnectionId(), SourceType.DA);
            cachedTags = cache;
            cacheAt = now;
        }
        return cache;
    }

    private long periodOf(List<Tag> tags) {
        return tags.isEmpty()
                ? client.getConnectionConfig().getDefaultRefreshPeriodMs()
                : tags.stream().map(Tag::getRefreshPeriodMs)
                .filter(Objects::nonNull)
                .min(Integer::compare)
                .map(Integer::longValue)
                .orElse(Long.valueOf(client.getConnectionConfig().getDefaultRefreshPeriodMs()));
    }

    /**
     * S-6-adj: hash пар (id:period) — подписка пересоздаётся и при смене периода
     * ОДНОГО тега (при периоде только min это ловилось не всегда).
     */
    private int desiredHash(List<Tag> tags) {
        int def = client.getConnectionConfig().getDefaultRefreshPeriodMs() != null
                ? client.getConnectionConfig().getDefaultRefreshPeriodMs() : 1000;
        return Objects.hash(tags.stream()
                .map(t -> t.getId() + ":" + (t.getRefreshPeriodMs() != null
                        ? t.getRefreshPeriodMs() : def))
                .sorted()
                .toList());
    }
}