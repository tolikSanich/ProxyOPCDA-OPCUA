package com.opcproxy.opcda;

import com.opcproxy.opcda.credentials.ConnectionCredentialsResolver;
import com.opcproxy.persistence.entity.OpcDaConnection;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.security.PasswordCipher;
import com.opcproxy.tags.TagRegistry;
import lombok.Getter;
import org.jinterop.dcom.common.JIException;
import org.openscada.opc.lib.common.ConnectionInformation;
import org.openscada.opc.lib.common.NotConnectedException;
import org.openscada.opc.lib.da.*;
import org.openscada.opc.lib.da.browser.FlatBrowser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;

import java.net.UnknownHostException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * Клиент одного OPC DA-подключения (ТЗ 5.0 §4, ТЗ 5.1 ФТ-ДА-01…08).
 * <p>
 * Режимы работы:
 * 1) Подписка (основной, ТЗ §5.2.3): SyncAccess/Async20Access — Utgard сам
 *    опрашивает группы с заданным периодом и дергает callback.
 * 2) Поштучный sync-режим (резерв, ТЗ §5.2.4): addItem() + readSync().
 * 3) Пакетное чтение (S-7): readValuesSync() — один DCOM Read на чанк item'ов
 *    (детект типов при автоимпорте 7000 тегов).
 * <p>
 * S-5: подписки — СПИСОК групп (бакеты по периоду × чанки по 1000 item'ов):
 * один быстрый тег не заставляет тысячи соседей опрашиваться на его периоде,
 * а IOPCSyncIO::Read не упирается в лимиты фрагментации RPC-сообщения.
 * <p>
 * Scheduler — на виртуальных потоках (нужен Utgard'у для AccessBase).
 * Патчи Server/JIComServer (session security, NTLMv2) — в src/main/java.
 */
@Getter
public class OpcDaClient {

    private static final Logger log = LoggerFactory.getLogger(OpcDaClient.class);

    private final AtomicBoolean asyncSupported = new AtomicBoolean(true);
    private final ApplicationEventPublisher publisher; // nullable (тесты)

    /** Типы значений, которые Milo кодирует без коэрции; остальное -> String. */
    private static final Set<Class<?>> UA_SAFE = Set.of(
            Boolean.class, Byte.class, Short.class, Integer.class, Long.class,
            Float.class, Double.class, String.class,
            org.eclipse.milo.opcua.stack.core.types.builtin.DateTime.class);

    private static final Pattern CLSID_PATTERN = Pattern.compile(
            "^\\{?[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\\}?$");

    /** S-5: активные подписки — бакеты (период × 1000 item'ов). */
    private final List<AccessBase> accesses = new CopyOnWriteArrayList<>();

    /**
     * S-5 + ФИКС по данным эксплуатации: Access с сотнями item'ов подвешивает
     * bind() — стабильно до ~80 точек (github.com/luoyan35714/OPC_Client#3).
     * Дефолт 100; override: -Dapp.opcda.max-items-per-access=200.
     */
    private static final int MAX_ITEMS_PER_ACCESS = Math.max(50,
            Integer.getInteger("app.opcda.max-items-per-access", 100));

    /** ItemID, не подписавшиеся на сервере (ТЗ §5.2.8) — речек по расписанию. */
    private final Set<String> notFoundItemIds = ConcurrentHashMap.newKeySet();

    private final OpcDaConnection connectionConfig;
    private final Long connectionId;
    private final ConnectionCredentialsResolver credentialsResolver;
    private final TagRegistry tagRegistry;
    /** ТОЛЬКО legacy-пути (null-резолвер): расшифровка ENC(...) из entity. */
    private final PasswordCipher legacyCipher;

    private Server server;
    private Group group;
    private ScheduledExecutorService scheduler;
    private final Map<String, Item> items = new ConcurrentHashMap<>();
    private final AtomicBoolean connected = new AtomicBoolean(false);
    private final AtomicInteger errorCount = new AtomicInteger(0);
    private volatile long lastDataTimestamp = System.currentTimeMillis();

    @FunctionalInterface
    public interface TagValueSink {
        void accept(Long tagId, Object value, String quality, Instant timestamp);
    }

    /** Совместимость: тестовый клиент без публикации событий (legacy-креды). */
    public OpcDaClient(OpcDaConnection connectionConfig,
                       PasswordCipher passwordCipher,
                       TagRegistry tagRegistry) {
        this(connectionConfig, passwordCipher, tagRegistry, null, null);
    }

    /** Основной конструктор Этапа 1 (ТЗ 4.2 §3.2): креды — через резолвер. */
    public OpcDaClient(OpcDaConnection connectionConfig,
                       TagRegistry tagRegistry,
                       ConnectionCredentialsResolver credentialsResolver,
                       ApplicationEventPublisher publisher) {
        this(connectionConfig, null, tagRegistry, publisher, credentialsResolver);
    }

    /** Полный конструктор. legacyCipher — для null-резолвера (legacy-ветка). */
    public OpcDaClient(OpcDaConnection connectionConfig, PasswordCipher passwordCipher,
                       TagRegistry tagRegistry,
                       ApplicationEventPublisher publisher,
                       ConnectionCredentialsResolver credentialsResolver) {
        this.connectionConfig = connectionConfig;
        this.connectionId = connectionConfig.getId();
        this.credentialsResolver = credentialsResolver;
        this.tagRegistry = tagRegistry;
        this.publisher = publisher;
        this.legacyCipher = passwordCipher;
    }

    /** Публикация события состояния (null-publisher → no-op, напр. тест). */
    private void publishState(ConnectionState oldState, ConnectionState newState, String error) {
        if (publisher == null) return;
        publisher.publishEvent(new com.opcproxy.opcda.async.ConnectionStateChangedEvent(
                connectionId, connectionConfig.getName(), oldState, newState, error));
    }

    // ------------------------------------------------------------------
    // Подключение
    // ------------------------------------------------------------------
    /** P0-фикс: превращаем сырые DCOM/SMB-ошибки в человекочитаемую диагностику. */
    private static String translateConnectError(Throwable e) {
        String msg = e.getMessage() == null ? "" : e.getMessage();
        if (msg.contains("0xC0000001") || msg.contains("0xC0000002")) {
            return "Удалённый хост не отвечает (0xC0000001/STATUS_UNSUCCESSFUL, " +
                    "обычно таймаут). Проверьте: ping <host>, порт 135 (RPC Endpoint Mapper), " +
                    "диапазон 1024–65535 для DCOM, отсутствие блокировки файрволом. " +
                    "Оригинал: " + msg;
        }
        if (msg.contains("0x800706BA")) {
            return "RPC-сервер недоступен на <host>. Служба RPC (RpcSs) не запущена " +
                    "или блокируется файрволом. Оригинал: " + msg;
        }
        if (msg.contains("0x80070005") || msg.contains("Access is denied")) {
            return "DCOM Access Denied: проверьте права учётки (domain\\user) в dcomcnfg → " +
                    "My Computer → COM Security → Access/Launch Permissions. Оригинал: " + msg;
        }
        if (msg.contains("0x80040154") || msg.contains("Class not registered")) {
            return "ProgID/CLSID не зарегистрирован на удалённом хосте. " +
                    "Укажите ProgID\\{CLSID} вручную. Оригинал: " + msg;
        }
        if (msg.contains("getDualStringArrayForOxid")) {
            return "Сервер вернул неполный DCOM-ответ активации (типично для DeltaV/" +
                    "Honeywell). Укажите ProgID\\{CLSID} вместо ProgID. Оригинал: " + msg;
        }
        if (msg.contains("0x8001FFFF")) {
            return "DCOM internal error: проверьте java.net.preferIPv4Stack=true " +
                    "и доступность резолва хоста. Оригинал: " + msg;
        }
        return msg;
    }
    public synchronized void connect() throws Exception {
        if (connected.get()) {
            log.warn("Connection {} already connected", connectionConfig.getName());
            return;
        }
        log.info("Connecting to OPC DA server: {}@{}",
                connectionConfig.getName(), connectionConfig.getHost());
        publishState(ConnectionState.DISCONNECTED, ConnectionState.CONNECTING, null);

        // ЭТАП 1 (ТЗ 4.2 §3.2): креды — только через резолвер.
        ConnectionInformation connInfo = new ConnectionInformation();
        connInfo.setHost(connectionConfig.getHost());
        var creds = credentialsResolver != null
                ? credentialsResolver.resolve(connectionConfig)
                : legacyCredentials();
        connInfo.setUser(creds.username());
        connInfo.setPassword(creds.password());
        connInfo.setDomain(creds.domain());

        String rawId = connectionConfig.getProgIdOrClsid() != null
                ? connectionConfig.getProgIdOrClsid().trim() : "";
        // И-18: "ProgID\{CLSID}" -> берём CLSID (без SMB-резолва ProgID)
        int bs = rawId.lastIndexOf('\\');
        if (bs > 0 && CLSID_PATTERN.matcher(rawId.substring(bs + 1)).matches()) {
            rawId = rawId.substring(bs + 1);
        }
        boolean clsidMode = rawId.matches(CLSID_PATTERN.pattern());

        try {
            if (clsidMode) {
                String clsid = rawId;
                if (clsid.startsWith("{")) clsid = clsid.substring(1);
                if (clsid.endsWith("}")) clsid = clsid.substring(0, clsid.length() - 1);
                connInfo.setClsid(clsid.toUpperCase(Locale.ROOT));
                log.info("Using CLSID: {}", clsid);
            } else {
                connInfo.setProgId(rawId);
                log.info("Using ProgID: {} (требует SMB-доступа к реестру)", rawId);
            }

            this.scheduler = Executors.newSingleThreadScheduledExecutor(r ->
                    Thread.ofVirtual()
                            .name("utgard-sched-" + connectionConfig.getName())
                            .unstarted(r));

            server = new Server(connInfo, this.scheduler);
            server.connect();
            group = server.addGroup();
            connected.set(true);
            errorCount.set(0);
            publishState(ConnectionState.CONNECTING, ConnectionState.CONNECTED, null);
            log.info("Successfully connected to OPC DA server: {} (credentials: {})",
                    connectionConfig.getName(),
                    credentialsResolver != null ? "resolver" : "legacy");
        } catch (Exception e) {
            publishState(ConnectionState.CONNECTING, ConnectionState.DISCONNECTED, e.getMessage());
            cleanupScheduler();
            connected.set(false);
            String friendly = translateConnectError(e);
            // P0-5: одна строка WARN, стектрейс — только в DEBUG
            log.warn("Failed to connect to OPC DA server '{}': {} ({})",
                    connectionConfig.getName(), friendly, e.getClass().getSimpleName());
            log.debug("Failed to connect to OPC DA server (stack): {}",
                    connectionConfig.getName(), e);
            throw e;
        }
    }
    public boolean isAsyncSupported() {
        return asyncSupported.get();
    }

    public void setAsyncSupported(boolean supported) {
        asyncSupported.set(supported);
    }
    /**
     * Переходный legacy-путь (null-резолвер): поля entity.
     * ENC(...) расшифровывается; plaintext-легаси проходит как есть
     * (PasswordMigrationRunner зашифрует при следующем старте).
     */
    private ConnectionCredentialsResolver.ResolvedCredentials legacyCredentials() {
        if (connectionConfig.getUsername() == null
                || connectionConfig.getPasswordEncrypted() == null) {
            throw new IllegalStateException(
                    "Для подключения '" + connectionConfig.getName()
                            + "' не заданы учётные данные (legacy-поля пусты).");
        }
        String stored = connectionConfig.getPasswordEncrypted();
        boolean encrypted = stored.startsWith("ENC(") && stored.endsWith(")");
        if (encrypted && legacyCipher == null) {
            throw new IllegalStateException(
                    "Для подключения '" + connectionConfig.getName()
                            + "' legacy-пароль зашифрован, но PasswordCipher недоступен "
                            + "(используйте конструктор с ConnectionCredentialsResolver).");
        }
        String plain = encrypted ? legacyCipher.decrypt(stored) : stored;
        if (!encrypted) {
            log.warn("Connection '{}' хранит PLAINTEXT legacy-пароль (ENC-миграция pending)",
                    connectionConfig.getName());
        }
        return new ConnectionCredentialsResolver.ResolvedCredentials(
                connectionConfig.getUsername(),
                plain,
                connectionConfig.getDomain() != null ? connectionConfig.getDomain() : "",
                ConnectionCredentialsResolver.CredentialSource.LEGACY, null);
    }
    /**
     * Штатное закрытие (Manager/TestService). finally-блок обязателен: по полевым
     * отчётам незавершённый disconnect/destroy сессии DCOM течёт памятью
     * (forum.prosysopc.com), поэтому scheduler/флаг гасим при любом исходе.
     */
    public synchronized void disconnect() {
        boolean was = connected.get();
        if (!connected.get() && server == null) return;
        log.info("Disconnecting from OPC DA server: {}", connectionConfig.getName());

        stopSubscription();
        try {
            if (group != null) {
                group.clear();
                group = null;
            }
            if (server != null) {
                server.disconnect();
                server = null;
            }
            items.clear();
            notFoundItemIds.clear();
            log.info("Disconnected from OPC DA server: {}", connectionConfig.getName());
        } catch (Exception e) {
            log.info("Disconnect from {} completed with cleanup note: {}",
                    connectionConfig.getName(), e.getMessage());
        } finally {
            cleanupScheduler();
            connected.set(false);
            if (was) publishState(ConnectionState.CONNECTED, ConnectionState.DISCONNECTED, null);
        }
    }
    // ------------------------------------------------------------------
    // Подписки (S-5: бакеты по периоду × чанки)
    // ------------------------------------------------------------------

    /** S-5: теги -> бакеты по периоду (null -> дефолт подключения, минимум 100 мс). */
    private Map<Integer, List<Tag>> bucketsByPeriod(Collection<Tag> tags, long defaultPeriodMs) {
        int def = connectionConfig.getDefaultRefreshPeriodMs() != null
                ? connectionConfig.getDefaultRefreshPeriodMs()
                : (int) Math.max(100, defaultPeriodMs);
        Map<Integer, List<Tag>> buckets = new TreeMap<>();
        for (Tag t : tags) {
            int p = t.getRefreshPeriodMs() != null
                    ? Math.max(100, t.getRefreshPeriodMs()) : Math.max(100, def);
            buckets.computeIfAbsent(p, k -> new ArrayList<>()).add(t);
        }
        return buckets;
    }

    /**
     * S-5: SyncAccess — группа на (период × 1000 item'ов).
     * Ошибка одного item'а не рвёт остальные (ТЗ §5.2.8): Bad_NotFound + речек.
     */
    public synchronized int subscribeAll(Collection<Tag> tags, long periodMs,
                                         TagValueSink sink) throws Exception {
        stopSubscription();
        if (!connected.get() || server == null) {
            throw new IllegalStateException("Not connected: " + connectionConfig.getName());
        }
        if (tags == null || tags.isEmpty()) return 0;

        int subscribed = 0;
        for (Map.Entry<Integer, List<Tag>> e : bucketsByPeriod(tags, periodMs).entrySet()) {
            List<Tag> bucket = e.getValue();
            for (int i = 0; i < bucket.size(); i += MAX_ITEMS_PER_ACCESS) {
                List<Tag> chunk = bucket.subList(i,
                        Math.min(i + MAX_ITEMS_PER_ACCESS, bucket.size()));
                SyncAccess sa = new SyncAccess(server, e.getKey());
                for (Tag tag : chunk) {
                    String itemId = tag.getSourceItemId();
                    try {
                        final Long tagId = tag.getId();
                        sa.addItem(itemId, (item, state) -> deliverValue(tagId, state, sink));
                        notFoundItemIds.remove(itemId);
                        subscribed++;
                    } catch (Exception ex) {
                        log.debug("Subscribe failed for item '{}': {}", itemId, ex.getMessage());
                        notFoundItemIds.add(itemId);
                        sink.accept(tag.getId(), null, "Bad_NotFound", Instant.now());
                    }
                }
                sa.bind();
                accesses.add(sa);
            }
        }
        log.info("Subscribed {} tags of '{}' in {} group(s)",
                subscribed, connectionConfig.getName(), accesses.size());
        if (!notFoundItemIds.isEmpty()) {
            log.warn("{} item(s) not found on '{}'",
                    notFoundItemIds.size(), connectionConfig.getName());
        }
        return subscribed;
    }

    /** S-5: Async20 — те же бакеты/чанки; любая ошибка -> откат + fallback SyncAccess. */
    public synchronized int subscribeAsyncAll(Collection<Tag> tags, long periodMs,
                                              TagValueSink sink) throws Exception {
        stopSubscription();
        if (!connected.get() || server == null) {
            throw new IllegalStateException("Not connected: " + connectionConfig.getName());
        }
        int subscribed = 0;
        try {
            for (Map.Entry<Integer, List<Tag>> e : bucketsByPeriod(tags, periodMs).entrySet()) {
                List<Tag> bucket = e.getValue();
                for (int i = 0; i < bucket.size(); i += MAX_ITEMS_PER_ACCESS) {
                    List<Tag> chunk = bucket.subList(i,
                            Math.min(i + MAX_ITEMS_PER_ACCESS, bucket.size()));
                    FailFastAsync20Access access =
                            new FailFastAsync20Access(server, e.getKey(), true);
                    for (Tag tag : chunk) {
                        final Long tagId = tag.getId();
                        access.addItem(tag.getSourceItemId(),
                                (item, state) -> deliverValue(tagId, state, sink));
                        subscribed++;
                    }
                    access.bind();
                    // Utgard глотает ошибку start() — проверяем сохранённую (ревизия)
                    Exception startError = access.getStartError();
                    if (startError != null) throw startError;
                    accesses.add(access);
                }
            }
            log.info("Async20 subscription: {} tags of '{}' in {} group(s)",
                    subscribed, connectionConfig.getName(), accesses.size());
            return subscribed;
        } catch (Exception e) {
            stopSubscription();          // откат частично поднятых групп
            throw e;                     // поллер переключит на SyncAccess
        }
    }

    public synchronized void stopSubscription() {
        if (accesses.isEmpty()) return;
        List<AccessBase> current = new ArrayList<>(accesses);
        accesses.clear();
        for (AccessBase a : current) {
            try {
                a.unbind();
            } catch (Exception e) {
                log.debug("Unbind failed for {}: {}",
                        connectionConfig.getName(), e.getMessage());
            }
        }
    }

    public boolean isSubscribed() {
        return !accesses.isEmpty();
    }

    // ------------------------------------------------------------------
    // Пакетное чтение (S-7: автоимпорт типов, ТЗ 5.0 §5.3)
    // ------------------------------------------------------------------

    /**
     * S-7: пакетное живое чтение для автоимпорта типов (ТЗ 5.0 §5.3).
     * addItem — по одному (валидация на сервере), Read — ОДНИМ DCOM-вызовом на чанк.
     *
     * ФИКС КОМПИЛЯЦИИ: Utgard 1.5.0 Group.read(boolean, Item...) возвращает
     * Map<Item, ItemState>, а НЕ ItemState[] — итерируемся по entrySet.
     */
    public Map<String, Object> readValuesSync(Collection<String> itemIds) throws Exception {
        if (!connected.get() || group == null) {
            throw new IllegalStateException("Not connected: " + connectionConfig.getName());
        }
        Map<String, Object> out = new LinkedHashMap<>();
        List<Item> batch = new ArrayList<>(itemIds.size());
        for (String id : itemIds) {
            try {
                batch.add(addItem(id));              // кеш в items
            } catch (Exception e) {
                notFoundItemIds.add(id);
                out.put(id, null);
            }
        }
        if (!batch.isEmpty()) {
            Map<Item, ItemState> states = group.read(false, batch.toArray(new Item[0]));
            for (Map.Entry<Item, ItemState> e : states.entrySet()) {
                ItemState st = e.getValue();
                if (st == null) {                    // сервер не вернул состояние item'а
                    out.put(e.getKey().getId(), null);
                    continue;
                }
                String q = OpcDaValues.parseOpcQuality(st.getQuality());
                Object v = q.startsWith("Good")
                        ? OpcDaValues.unwrapVariant(st.getValue()) : null;
                if (v instanceof String s) {
                    v = OpcDaValues.fixCyrillicMojibake(s);          // ФТ-ДА-10
                }
                out.put(e.getKey().getId(), v);
            }
            lastDataTimestamp = System.currentTimeMillis();
        }
        return out;
    }

    /** S-7: очистка ad-hoc item'ов автоимпорта ОДНИМ DCOM-вызовом. */
    public void clearAdhocReadItems() {
        items.clear();
        try {
            if (group != null) group.clear();
        } catch (Exception e) {
            log.debug("clearAdhocReadItems: {}", e.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // Браузинг (ТЗ §5.2.6)
    // ------------------------------------------------------------------

    /**
     * FlatBrowser (поддерживается всеми DA-серверами) -> дерево на стороне Java
     * по разделителям '/' и '\' (fallback-плоского-списка, ТЗ §5.2.6).
     */
    public List<BrowseNodeDto> browseTree() throws Exception {
        if (!connected.get() || server == null) {
            throw new IllegalStateException("Not connected: " + connectionConfig.getName());
        }
        FlatBrowser flatBrowser = server.getFlatBrowser();
        if (flatBrowser == null) {
            throw new UnsupportedOperationException(
                    "Flat browsing not supported by this server");
        }
        Collection<String> flatItems = flatBrowser.browse();

        Map<String, BrowseNodeDto> nodeMap = new LinkedHashMap<>();
        List<BrowseNodeDto> rootNodes = new ArrayList<>();

        for (String itemId : flatItems) {
            if (itemId == null || itemId.isBlank()) continue;
            String[] parts = itemId.split("[\\\\/]");
            String currentPath = "";
            BrowseNodeDto parent = null;
            for (int i = 0; i < parts.length; i++) {
                String part = parts[i];
                currentPath = currentPath.isEmpty() ? part : currentPath + "/" + part;
                boolean isLeaf = (i == parts.length - 1);
                if (!nodeMap.containsKey(currentPath)) {
                    BrowseNodeDto node = new BrowseNodeDto(
                            part,
                            isLeaf ? itemId : null,
                            !isLeaf,
                            new ArrayList<>());
                    nodeMap.put(currentPath, node);
                    if (parent == null) {
                        rootNodes.add(node);
                    } else {
                        parent.children().add(node);
                    }
                }
                parent = nodeMap.get(currentPath);
            }
        }
        return rootNodes;
    }

    // ------------------------------------------------------------------
    // Доставка значений
    // ------------------------------------------------------------------

    private void deliverValue(Long tagId, ItemState state, TagValueSink sink) {
        try {
            Object value = OpcDaValues.unwrapVariant(state.getValue());
            if (value instanceof String str) {
                value = OpcDaValues.fixCyrillicMojibake(str);     // ФТ-ДА-10
            }
            String quality = OpcDaValues.parseOpcQuality(state.getQuality());
            if (!quality.startsWith("Good")) {
                value = null;
            } else if (value != null && !UA_SAFE.contains(value.getClass())) {
                log.debug("Coercing unsupported value type {} for tag {}",
                        value.getClass().getName(), tagId);
                value = String.valueOf(value);
            }
            Calendar ts = state.getTimestamp();
            sink.accept(tagId, value, quality, ts != null ? ts.toInstant() : Instant.now());
            lastDataTimestamp = System.currentTimeMillis();
        } catch (Exception e) {
            log.debug("Deliver value failed for tag {}: {}", tagId, e.getMessage());
            sink.accept(tagId, null, "Bad_CommunicationFailure", Instant.now());
        }
    }

    // ------------------------------------------------------------------
    // Поштучный sync-режим (резерв / тестирование)
    // ------------------------------------------------------------------

    public Item addItem(String itemId) throws Exception {
        if (!connected.get() || group == null) {
            throw new IllegalStateException("Not connected to OPC DA server");
        }
        Item existing = items.get(itemId);
        if (existing != null) return existing;
        try {
            Item item = group.addItem(itemId);
            items.put(itemId, item);
            return item;
        } catch (Exception e) {
            handleConnectionFailure(e);
            notFoundItemIds.add(itemId);
            log.debug("addItem failed for '{}': {}", itemId, e.getMessage());
            throw e;
        }
    }

    public void removeItem(String itemId) {
        Item item = items.remove(itemId);
        if (item != null && group != null) {
            try {
                group.removeItem(itemId);
            } catch (Exception e) {
                log.debug("removeItem {} failed: {}", itemId, e.getMessage());
            }
        }
    }

    public ItemState readSync(String itemId) throws Exception {
        Item item = addItem(itemId);
        ItemState state = item.read(false);
        lastDataTimestamp = System.currentTimeMillis();
        return state;
    }

    // ------------------------------------------------------------------
    // Health / отказоустойчивость
    // ------------------------------------------------------------------

    public boolean checkAlive() {
        if (server == null) {
            connected.set(false);
            return false;
        }
        try {
            if (server.getServerState() == null) {
                log.warn("Health check failed for {}, session disposed",
                        connectionConfig.getName());
                connected.set(false);
                return false;
            }
            return true;
        } catch (Throwable t) {
            log.warn("Health check threw for {}: {}",
                    connectionConfig.getName(), t.getMessage());
            connected.set(false);
            return false;
        }
    }

    public synchronized void handleConnectionFailure(Throwable e) {
        String msg = String.valueOf(e.getMessage());
        boolean fatal = msg.contains("0x8001FFFF")
                || msg.contains("0x80010108")
                || msg.contains("0x800706BA")
                || msg.contains("0x800703FA")
                || msg.contains("0x800700A4")
                || msg.contains("Connection reset")
                || msg.contains("ping failed");
        if (fatal && connected.get()) {
            log.warn("Connection-level failure for {}: {} — marking lost",
                    connectionConfig.getName(), msg);
            markConnectionLost();
        }
    }

    /**
     * P0-2-фикс B (T-17): RECONNECTING публикуем БЕЗУСЛОВНО — единая точка
     * «канал умер». Статус до dispose: зависший dispose не задержит событие.
     */
    public synchronized void markConnectionLost() {
        boolean wasConnected = connected.get();     // P2-1: честный oldState
        connected.set(false);
        errorCount.incrementAndGet();
        stopSubscription();
        publishState(wasConnected ? ConnectionState.CONNECTED : ConnectionState.DISCONNECTED,
                ConnectionState.RECONNECTING,
                "Потеря DCOM-канала: теги переведены в Bad_NotConnected (T-26)");
        try {
            if (server != null) {
                server.dispose();
            }
        } catch (Exception ex) {
            log.debug("Dispose after failure: {}", ex.getMessage());
        }
    }

    public boolean isConnected() {
        return connected.get();
    }

    public ConnectionState getState() {
        return connected.get() ? ConnectionState.CONNECTED : ConnectionState.DISCONNECTED;
    }

    public int getErrorCount() {
        return errorCount.get();
    }

    public boolean hasNotFoundItems() {
        return !notFoundItemIds.isEmpty();
    }

    public int getNotFoundCount() {
        return notFoundItemIds.size();
    }

    // ------------------------------------------------------------------
    // Внутреннее
    // ------------------------------------------------------------------

    private void cleanupScheduler() {
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
    }

    /**
     * Подкласс Async20Access, детектирующий silent-failure start():
     * Utgard глотает ошибку внутри connectionStateChanged() — сохраняем её
     * для проверки в subscribeAsyncAll (fallback на SyncAccess).
     */
    private static class FailFastAsync20Access extends Async20Access {
        private volatile Exception startError;

        FailFastAsync20Access(Server server, int period, boolean initialRefresh)
                throws DuplicateGroupException, UnknownHostException,
                NotConnectedException, JIException {
            super(server, period, initialRefresh);
        }

        @Override
        protected void start() throws DuplicateGroupException, UnknownHostException,
                NotConnectedException, JIException {
            try {
                super.start();
            } catch (Exception e) {
                this.startError = e;
                throw e;
            }
        }

        Exception getStartError() {
            return startError;
        }
    }
}