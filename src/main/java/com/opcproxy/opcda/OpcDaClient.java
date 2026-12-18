package com.opcproxy.opcda;

import com.opcproxy.opcda.credentials.ConnectionCredentialsResolver;
import com.opcproxy.persistence.entity.OpcDaConnection;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.security.PasswordCipher;
import com.opcproxy.tags.TagRegistry;
import lombok.Getter;
import org.jinterop.dcom.common.JIException;
import org.jinterop.dcom.core.JIVariant;
import org.openscada.opc.dcom.common.KeyedResult;
import org.openscada.opc.dcom.common.KeyedResultSet;
import org.openscada.opc.dcom.da.OPCSERVERSTATE;
import org.openscada.opc.dcom.da.OPCSERVERSTATUS;
import org.openscada.opc.dcom.da.impl.OPCItemProperties;
import org.openscada.opc.lib.common.ConnectionInformation;
import org.openscada.opc.lib.common.NotConnectedException;
import org.openscada.opc.lib.da.*;
import org.openscada.opc.lib.da.browser.Branch;
import org.openscada.opc.lib.da.browser.FlatBrowser;
import org.openscada.opc.lib.da.browser.Leaf;
import org.openscada.opc.lib.da.browser.TreeBrowser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;

import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Клиент одного OPC DA-подключения (ТЗ 5.0 §4, ТЗ 5.1 ФТ-ДА-01…08).
 * <p>
 * Патч DeltaV/AIM.OPC:
 * <ul>
 *   <li>{@code disableSessionSecurity=true} → Server.setUseSessionSecurity(false)
 *       через reflection (если Server.java пропатчен) — обход NPE
 *       {@code JIRemActivation.getDualStringArrayForOxid() is null};</li>
 *   <li>{@code disableAsync20=true} → поллер сразу идёт в SyncAccess
 *       (без попытки Async20) — для серверов с 0x800706BA.</li>
 * </ul>
 */
@Getter
public class OpcDaClient {
    /** ReentrantLock вместо synchronized: VT внутри lock не пиннит carrier (Java 21). */
    private final ReentrantLock lock = new ReentrantLock();
    /** int[] — сигнатура OPCItemProperties::getItemProperties. */
    private static final int[] METADATA_PROP_IDS = {
            OpcItemMetadataMapper.PROP_DESCRIPTION,      // 1
            OpcItemMetadataMapper.PROP_DATATYPE,         // 2
            OpcItemMetadataMapper.PROP_ACCESS_RIGHTS,    // 3
            OpcItemMetadataMapper.PROP_SCAN_RATE,        // 4
            OpcItemMetadataMapper.PROP_EU_UNITS,         // 6
            OpcItemMetadataMapper.PROP_HIGH_EU,          // 100
            OpcItemMetadataMapper.PROP_LOW_EU            // 101
    };

    private static final DateTimeFormatter TS_FILE = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS");
    private List<String> browsePathSeparators = List.of(".", "/", "\\");
    private static final Logger log = LoggerFactory.getLogger(OpcDaClient.class);
    private volatile boolean fastShutdown = false;
    private final AtomicBoolean asyncSupported = new AtomicBoolean(true);
    private final ApplicationEventPublisher publisher;
    private final AtomicInteger consecutiveEmptyReads = new AtomicInteger(0);
    private static final Set<Class<?>> UA_SAFE = Set.of(
            Boolean.class, Byte.class, Short.class, Integer.class, Long.class,
            Float.class, Double.class, String.class,
            org.eclipse.milo.opcua.stack.core.types.builtin.DateTime.class);
    private volatile String lastServerState = "—";
    private static final Pattern CLSID_PATTERN = Pattern.compile(
            "^\\{?[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\\}?$");

    private final List<AccessBase> accesses = new CopyOnWriteArrayList<>();
    private final List<ScheduledFuture<?>> customPollers = new CopyOnWriteArrayList<>();
    private final Map<Item, Long> itemToTagId = new ConcurrentHashMap<>();
    private static final int MAX_ITEMS_PER_ACCESS = Math.max(1,
            Integer.getInteger("app.opcda.max-items-per-access", 100));

    private final Set<String> notFoundItemIds = ConcurrentHashMap.newKeySet();
    private final Set<String> quarantinedItemIds = ConcurrentHashMap.newKeySet();

    private final OpcDaConnection connectionConfig;
    private final Long connectionId;
    private final ConnectionCredentialsResolver credentialsResolver;
    private final TagRegistry tagRegistry;
    private final PasswordCipher legacyCipher;
    @Getter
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

    public OpcDaClient(OpcDaConnection connectionConfig,
                       PasswordCipher passwordCipher,
                       TagRegistry tagRegistry) {
        this(connectionConfig, passwordCipher, tagRegistry, null, null);
    }

    public OpcDaClient(OpcDaConnection connectionConfig,
                       TagRegistry tagRegistry,
                       ConnectionCredentialsResolver credentialsResolver,
                       ApplicationEventPublisher publisher) {
        this(connectionConfig, null, tagRegistry, publisher, credentialsResolver);
    }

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

    // ================================================================
    // Метаданные OPC DA (IOPCItemProperties) — через reflection
    // ================================================================

    // ✅ СТАЛО:
    /**
     * Метаданные OPC DA-item'ов через IOPCItemProperties.
     * <p>После патча {@code Server.java} метод {@code getProperties()} публичный —
     * reflection не нужен. Возвращает null, если сервер не подключён или
     * сервер не поддерживает IOPCItemProperties (редкие legacy-случаи).
     */
    private OPCItemProperties accessOpcItemProperties() {
        if (server == null) return null;
        try {
            return server.getProperties();
        } catch (Exception e) {
            log.warn("Не удалось получить OPCItemProperties: {}", e.getMessage());
            return null;
        }
    }

    /**
     * Читает метаданные OPC DA-item'ов.
     * <p>Возвращает мапу для ВСЕХ переданных itemId (EMPTY для неудачных).
     */
    public Map<String, ItemMetadata> readItemMetadata(Collection<String> itemIds) throws Exception {
        if (!connected.get() || server == null) {
            throw new IllegalStateException("Not connected: " + connectionConfig.getName());
        }
        Map<String, ItemMetadata> out = new LinkedHashMap<>();
        if (itemIds == null || itemIds.isEmpty()) return out;

        OPCItemProperties props = accessOpcItemProperties();
        if (props == null) {
            log.warn("'{}': IOPCItemProperties не доступен — metadata пропущены",
                    connectionConfig.getName());
            for (String id : itemIds) out.put(id, ItemMetadata.EMPTY);
            return out;
        }

        for (String id : itemIds) {
            try {
                KeyedResultSet<Integer, JIVariant> got =
                        props.getItemProperties(id, METADATA_PROP_IDS);

                OpcItemMetadataMapper.Builder b = new OpcItemMetadataMapper.Builder();
                if (got != null) {
                    for (KeyedResult<Integer, JIVariant> r : got) {
                        if (r == null) continue;
                        Integer propId = r.getKey();
                        JIVariant v = r.getValue();
                        if (propId == null || v == null) continue;
                        // Result.getErrorCode() == 0 → свойство получено успешно;
                        // если сервер вернул ошибку для конкретного свойства — пропускаем.
                        if (r.getErrorCode() != 0) continue;
                        Object raw = OpcDaValues.unwrapVariant(v);
                        b.apply(propId, raw);
                    }
                }
                out.put(id, b.build());
            } catch (Exception ex) {
                log.debug("getItemProperties failed for '{}': {}", id, ex.getMessage());
                out.put(id, ItemMetadata.EMPTY);
            }
        }
        log.info("Metadata read for '{}': {}/{} items (with description)",
                connectionConfig.getName(),
                out.values().stream().filter(ItemMetadata::hasDescription).count(),
                out.size());
        return out;
    }

    private void publishState(ConnectionState oldState, ConnectionState newState, String error) {
        if (publisher == null) return;
        publisher.publishEvent(new com.opcproxy.opcda.async.ConnectionStateChangedEvent(
                connectionId, connectionConfig.getName(), oldState, newState, error));
    }

    // ================================================================
    // Подключение
    // ================================================================

    private static String translateConnectError(Throwable e, String host){
        String msg = e.getMessage() == null ? "" : e.getMessage();
        if (msg.contains("0xC0000001") || msg.contains("0xC0000002")) {
            return "Удалённый хост не отвечает (0xC0000001/STATUS_UNSUCCESSFUL). "
                    + "Проверьте: ping <host>, порт 135 (RPC Endpoint Mapper), "
                    + "диапазон 1024–65535 для DCOM, отсутствие блокировки файрволом. "
                    + "Для AIM.OPC также проверьте DCOM Launch/Activation permissions "
                    + "и отключите «DCOM hardening» (KB5004442). Оригинал: " + msg;
        }
        if (msg.contains("0x800706BA")) {
            return "RPC-сервер недоступен на <host>. Служба RPC (RpcSs) не запущена " +
                    "или блокируется файрволом. Оригинал: " + msg;
        }
        if (msg.contains("0x80070005") || msg.contains("Access is denied")) {
            return "DCOM Access Denied (0x80070005): аутентификация ПРОШЛА (NTLM принят), отказ "
                    + "на этапе прав запуска/доступа. На ЦЕЛИ (для локальной цели — на самом "
                    + "компьютере шлюза): dcomcnfg → Component Services → Computers → My Computer → "
                    + "Properties → COM Security → Launch and Activation Permissions → Edit Default → "
                    + "добавить учётку OPC: Local+Remote Launch, Local+Remote Activation; "
                    + "Access Permissions → Local+Remote Access (плюс ANONYMOUS LOGON — для "
                    + "DA-callback сервера в шлюз). Если у AppID сервера стоит custom security — "
                    + "выдать права в самом узле AppID. Контроль: удалённая native-активация под этой "
                    + "учёткой должна возвращать объект без исключения. Оригинал: " + msg;
        }
        if (msg.contains("0x80040154") || msg.contains("Class not registered")) {
            return "ProgID/CLSID не зарегистрирован на удалённом хосте. " +
                    "Укажите ProgID\\{CLSID} вручную. Оригинал: " + msg;
        }
        if (msg.contains("0x80080005")) {
            return "CO_E_SERVER_EXEC_FAILURE (0x80080005): RPC и права пройдены — SCM запустил "
                    + "процесс сервера, но тот не завершил регистрацию. Для exe-серверов в "
                    + "режиме 'launching user' это нестабильно; для Matrikon рекомендация вендора "
                    + "— установить как NT-сервис (/SERVICE). Проверьте запуск exe вручную под "
                    + "учёткой OPC на цели. Оригинал: " + msg;
        }

        if (msg.contains("0x80010111")) {
            return "RPC_E_INVALID_HEADER (0x80010111): DCOM-активация отклонила наш запрос "
                    + "(код возвращён в теле ответа, не RPC-fault). Провод верен: NTLM пройден, "
                    + "запрос подписан/зашифрован (auth level 6, auth_len=16 — подтверждено "
                    + "захватом), сервер принимает подпись (ответы приходят подписанными; "
                    + "Matrikon этой же цели доходит до запуска процесса). Нативная активация тех "
                    + "же CLSID под той же учёткой проходит → осталась разница в байтах "
                    + "RemoteActivation-запроса. Запустите с -Dapp.opcda.dump-remact=true и "
                    + "пришлите лог [REMACT REQUEST UNSEALED]. Оригинал: "
                    + "…Дельты против native устранены (10-байтный хвост удалён, "
                    + "COMVERSION 5.7). Если ошибка осталась: (1) проверьте, запущены ли "
                    + "процессы серверов на цели — похоже, 0x80010111 возникает только при "
                    + "наличии уже зарегистрированного класса; (2) снимите reference-захват "
                    + "native-активации (arOPC/PowerShell) и пришлите REMACT-кадр для диффа. "
                    + "Оригинал: " + msg;
        }

        if (msg.contains("getDualStringArrayForOxid")) {
            return "Сервер вернул неполный DCOM-ответ активации (типично для DeltaV/" +
                    "Honeywell). Включите disableSessionSecurity=true для этого подключения. "
                    + "Оригинал: " + msg;
        }
        if (msg.contains("0x8001FFFF")) {
            return "DCOM internal error: проверьте java.net.preferIPv4Stack=true " +
                    "и доступность резолва хоста. Оригинал: " + msg;
        }
        return msg;
    }

    public void connect() throws Exception {
        lock.lock();
        try {
            if (connected.get()) {
                log.warn("Connection {} already connected", connectionConfig.getName());
                return;
            }
            log.info("Connecting to OPC DA server: {}@{}",
                    connectionConfig.getName(), connectionConfig.getHost());
            publishState(ConnectionState.DISCONNECTED, ConnectionState.CONNECTING, null);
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
                doConnect(connInfo);
                connected.set(true);
                errorCount.set(0);
                publishState(ConnectionState.CONNECTING, ConnectionState.CONNECTED, null);
                log.info("Successfully connected to OPC DA server: {} (credentials: {}, "
                                + "disableSessionSecurity={})",
                        connectionConfig.getName(),
                        credentialsResolver != null ? "resolver" : "legacy",
                        connectionConfig.getDisableSessionSecurity());
            } catch (Exception e) {
                publishState(ConnectionState.CONNECTING, ConnectionState.DISCONNECTED, e.getMessage());
                cleanupScheduler();
                connected.set(false);
                String friendly = translateConnectError(e, connectionConfig.getHost());
                log.warn("Failed to connect to OPC DA server '{}': {} ({})",
                        connectionConfig.getName(), friendly, e.getClass().getSimpleName());
                log.debug("Failed to connect to OPC DA server (stack): {}",
                        connectionConfig.getName(), e);
                throw e;
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Одна попытка подключения. Не публикует состояния и не ловит исключения —
     * только создаёт Server, применяет session-security флаг, вызывает connect().
     */
    private void doConnect(ConnectionInformation connInfo) throws Exception {
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r ->
                Thread.ofVirtual()
                        .name("utgard-sched-" + connectionConfig.getName())
                        .unstarted(r));

        server = new Server(connInfo, this.scheduler);

        // DeltaV/AIM.OPC: отключение NTLM session security
        // (reflection — работает только если Server.java пропатчен
        //  методом setUseSessionSecurity(boolean); иначе — WARN, дефолт true).
        Boolean disableSec = connectionConfig.getDisableSessionSecurity();
        if (Boolean.TRUE.equals(disableSec)) {
            if (!trySetUseSessionSecurity(false)) {
                log.warn("'{}': disableSessionSecurity=true, но Server.java не пропатчен "
                                + "(нет метода setUseSessionSecurity). Будет использован "
                                + "дефолт Utgard (true). Примените патч Server.java.",
                        connectionConfig.getName());
            } else {
                log.info("'{}': session security disabled for DCOM", connectionConfig.getName());
            }
        }

        try {
            server.connect();
            group = server.addGroup();
        } catch (Exception e) {
            cleanupScheduler();
            throw e;
        }
    }

    /**
     * Устанавливает session security через reflection.
     * @return true — метод есть и вызван успешно; false — нет (Server.java не пропатчен).
     */
    private boolean trySetUseSessionSecurity(boolean value) {
        try {
            java.lang.reflect.Method m = Server.class.getMethod("setUseSessionSecurity", boolean.class);
            m.invoke(server, value);
            return true;
        } catch (NoSuchMethodException e) {
            return false;
        } catch (Exception e) {
            log.warn("Не удалось вызвать setUseSessionSecurity: {}", e.getMessage());
            return false;
        }
    }

    public boolean isAsyncSupported() {
        return asyncSupported.get();
    }

    public void setAsyncSupported(boolean supported) {
        asyncSupported.set(supported);
    }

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

    public void disconnect() {
        lock.lock();
        try {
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
        } finally {
            lock.unlock();
        }
    }
    // ================================================================
    // Подписки
    // ================================================================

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

    public int subscribeAll(Collection<Tag> tags, long periodMs, TagValueSink sink) throws Exception {
        lock.lock();
        try {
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
                    List<Item> chunkItems = new CopyOnWriteArrayList<>();
                    for (Tag tag : chunk) {
                        String itemId = tag.getSourceItemId();
                        if (quarantinedItemIds.contains(itemId)) {
                            sink.accept(tag.getId(), null, "Bad_DataLost", Instant.now());
                            continue;
                        }
                        try {
                            Item item = group.addItem(itemId);
                            chunkItems.add(item);
                            itemToTagId.put(item, tag.getId());
                            notFoundItemIds.remove(itemId);
                            subscribed++;
                        } catch (Exception ex) {
                            log.debug("Subscribe failed for item '{}': {}", itemId, ex.getMessage());
                            notFoundItemIds.add(itemId);
                            sink.accept(tag.getId(), null, "Bad_NotFound", Instant.now());
                        }
                    }
                    if (!chunkItems.isEmpty()) {
                        Runnable pollTask = () -> pollChunk(chunkItems, sink);
                        ScheduledFuture<?> future = scheduler.scheduleAtFixedRate(
                                pollTask, 0, e.getKey(), TimeUnit.MILLISECONDS);
                        customPollers.add(future);
                    }
                }
            }
            log.info("Subscribed {} tags of '{}' in {} custom poller group(s)",
                    subscribed, connectionConfig.getName(), customPollers.size());
            if (!notFoundItemIds.isEmpty()) {
                log.warn("{} item(s) not found on '{}'",
                        notFoundItemIds.size(), connectionConfig.getName());
            }
            return subscribed;
        } finally {
            lock.unlock();
        }
    }

    private void pollChunk(List<Item> items, TagValueSink sink) {
        if (!connected.get() || group == null || items.isEmpty()) return;

        int delivered = 0;
        int nullKeyCount = 0;
        boolean batchSoftFailed = false;

        try {
            Map<Item, ItemState> states = group.read(false, items.toArray(new Item[0]));
            for (Map.Entry<Item, ItemState> e : states.entrySet()) {
                if (e.getKey() == null) { nullKeyCount++; continue; }
                Long tagId = itemToTagId.get(e.getKey());
                if (tagId != null && e.getValue() != null) {
                    deliverValue(tagId, e.getValue(), sink);
                    delivered++;
                }
            }
            if (delivered == 0 && nullKeyCount > 0) {
                log.debug("Batch '{}' returned only {} null-key entries — trying single-item fallback",
                        connectionConfig.getName(), nullKeyCount);
                batchSoftFailed = true;
            }
        } catch (Exception batchEx) {
            int code = errorCodeOf(batchEx);
            String friendly = code != 0 ? resolveError(code) : batchEx.getMessage();
            log.warn("Batch read failed ({}), isolating bad tags via single-item reads",
                    friendly);
            batchSoftFailed = true;
        }

        if (batchSoftFailed) {
            List<Item> quarantined = new ArrayList<>();
            for (Item item : items) {
                if (!connected.get()) break;
                try {
                    ItemState st = item.read(false);
                    if (st == null) {
                        Long tagId = itemToTagId.get(item);
                        if (tagId != null) sink.accept(tagId, null, "Bad_CommunicationFailure", Instant.now());
                        continue;
                    }
                    Long tagId = itemToTagId.get(item);
                    if (tagId != null) { deliverValue(tagId, st, sink); delivered++; }
                } catch (Exception singleEx) {
                    int code = errorCodeOf(singleEx);
                    String friendly = code != 0
                            ? resolveError(code)
                            : singleEx.getMessage();
                    log.warn("Quarantining item '{}' due to read error: {}",
                            item.getId(), friendly);
                    quarantined.add(item);
                    quarantinedItemIds.add(item.getId());

                    Long tagId = itemToTagId.get(item);
                    if (tagId != null) {
                        sink.accept(tagId, null, "Bad_DataLost", Instant.now());
                        itemToTagId.remove(item);
                    }
                }
            }
            if (!quarantined.isEmpty()) {
                items.removeAll(quarantined);
                log.warn("Removed {} bad item(s) from polling chunk. Total quarantined: {}",
                        quarantined.size(), quarantinedItemIds.size());
            }
        }

        if (delivered > 0) {
            lastDataTimestamp = System.currentTimeMillis();
            consecutiveEmptyReads.set(0);
        } else {
            if (quarantinedItemIds.isEmpty()) {
                int fails = consecutiveEmptyReads.incrementAndGet();
                if (fails >= 3) {
                    log.warn("Channel '{}' produced 0 values for {} cycles — marking lost",
                            connectionConfig.getName(), fails);
                    markConnectionLost();
                }
            }
        }
    }

    public void fastDisconnect() {
        connected.set(false);
        for (ScheduledFuture<?> f : customPollers) f.cancel(true);
        customPollers.clear();
        for (AccessBase a : accesses) { try { a.unbind(); } catch (Exception ignore) {} }
        accesses.clear();
        itemToTagId.clear();
        // ФИКС: карантин НЕ сбрасываем на reconnect — иначе заведомо мёртвые item
        // переподписываются каждый цикл и роняют poller (цикл ~75 с).
        // Ретрай — раз в notfound-recheck-ms через clearQuarantine().
        Group g = this.group; this.group = null;
        Server s = this.server; this.server = null;
        cleanupScheduler();
        Thread.ofVirtual().name("opcda-fast-cleanup-" + connectionConfig.getName()).start(() -> {
            try { if (g != null) g.clear(); } catch (Throwable ignore) {}
            try { if (s != null) s.disconnect(); } catch (Throwable ignore) {}
        });
        try { publishState(ConnectionState.CONNECTED, ConnectionState.DISCONNECTED, "Fast shutdown"); }
        catch (Exception ignore) {}
    }

    /** Есть ли карантинные item (для периодического ретрая). */
    public boolean hasQuarantinedItems() {
        return !quarantinedItemIds.isEmpty();
    }

    /** Сброс карантина перед переподпиской (вызывает менеджер по расписанию). */
    public void clearQuarantine() {
        int n = quarantinedItemIds.size();
        quarantinedItemIds.clear();
        if (n > 0) {
            log.info("'{}': карантин сброшен ({} item) — пробую переподписку",
                    connectionConfig.getName(), n);
        }
    }

    public int subscribeAsyncAll(Collection<Tag> tags, long periodMs, TagValueSink sink) throws Exception {
        lock.lock();
        try {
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
                        Exception startError = access.getStartError();
                        if (startError != null) throw startError;
                        accesses.add(access);
                    }
                }
                log.info("Async20 subscription: {} tags of '{}' in {} group(s)",
                        subscribed, connectionConfig.getName(), accesses.size());
                return subscribed;
            } catch (Exception e) {
                stopSubscription();
                throw e;
            }
        } finally {
            lock.unlock();
        }
    }

    public void stopSubscription() {
        lock.lock();
        try {
            for (ScheduledFuture<?> f : customPollers) {
                f.cancel(false);
            }
            customPollers.clear();
            if (!accesses.isEmpty()) {
                List<AccessBase> current = new ArrayList<>(accesses);
                accesses.clear();
                for (AccessBase a : current) {
                    try {
                        a.unbind();
                    } catch (Exception e) {
                        log.debug("Unbind failed for {}: {}", connectionConfig.getName(), e.getMessage());
                    }
                }
            }
            // ФИКС: Thread.sleep(200) внутри synchronized пиннил carrier на каждом
            // цикле. Пауза не нужна: futures отменены, group.clear уходит в фон,
            // незавершённое чтение завершится по rpc.socketTimeout.
            itemToTagId.clear();
            if (group != null) {
                final Group g = group;
                try {
                    Thread.ofVirtual().start(() -> {
                        try {
                            g.clear();
                        } catch (Exception e) {
                            log.debug("Group clear failed for {}: {}",
                                    connectionConfig.getName(), e.getMessage());
                        }
                    });
                } catch (Exception e) {
                    log.debug("Group clear scheduling failed: {}", e.getMessage());
                }
            }
        } finally {
            lock.unlock();
        }
    }

    public boolean isSubscribed() {
        return !accesses.isEmpty() || !customPollers.isEmpty();
    }

    // ================================================================
    // Пакетное чтение (S-7)
    // ================================================================

    public Map<String, Object> readValuesSync(Collection<String> itemIds) throws Exception {
        if (!connected.get() || group == null) {
            throw new IllegalStateException("Not connected: " + connectionConfig.getName());
        }
        Map<String, Object> out = new LinkedHashMap<>();
        List<Item> batch = new ArrayList<>(itemIds.size());
        for (String id : itemIds) {
            try {
                batch.add(addItem(id));
            } catch (Exception e) {
                notFoundItemIds.add(id);
                out.put(id, null);
            }
        }
        if (!batch.isEmpty()) {
            try {
                Map<Item, ItemState> states = group.read(false, batch.toArray(new Item[0]));
                for (Map.Entry<Item, ItemState> e : states.entrySet()) {
                    ItemState st = e.getValue();
                    if (st == null) {
                        out.put(e.getKey().getId(), null);
                        continue;
                    }
                    String q = OpcDaValues.parseOpcQualityDetailed(st.getQuality());
                    Object v = q.startsWith("Good")
                            ? OpcDaValues.unwrapVariant(st.getValue()) : null;

                    if (v instanceof String s) {
                        v = OpcDaValues.fixCyrillicMojibake(s);
                    }
                    out.put(e.getKey().getId(), v);
                }
            } catch (Exception batchEx) {
                log.warn("Batch read failed ({}), falling back to single-item reads for type detection",
                        batchEx.getMessage());
                for (Item item : batch) {
                    try {
                        ItemState st = item.read(false);
                        if (st == null || st.getValue() == null) {
                            out.put(item.getId(), null);
                            continue;
                        }
                        String q = OpcDaValues.parseOpcQualityDetailed(st.getQuality());
                        Object v = q.startsWith("Good")
                                ? OpcDaValues.unwrapVariant(st.getValue()) : null;
                        if (v instanceof String s) {
                            v = OpcDaValues.fixCyrillicMojibake(s);
                        }
                        out.put(item.getId(), v);   // ← ДОБАВИТЬ
                    } catch (Exception singleEx) {
                        log.debug("Single-item read failed for '{}': {}", item.getId(), singleEx.getMessage());
                        out.put(item.getId(), null);
                    }
                }
            }
            lastDataTimestamp = System.currentTimeMillis();
        }
        return out;
    }

    /**
     * P0-5: удалить ТОЛЬКО ad-hoc items (от readValuesSync/probeItem).
     * Подписки SyncAccess (subscribeAll) кладут items в локальный chunkItems и
     * в itemToTagId, но НЕ в this.items — значит removeItem по ключам items
     * безопасен и не тронет subscription-items.
     * group.clear() убивал бы ВСЕ группы, включая живую подписку → после
     * автоимпорта поллер читает пустые handles и уходит в карантин.
     */
    public void clearAdhocReadItems() {
        new ArrayList<>(items.keySet()).forEach(this::removeItem);
    }

    public void setBrowsePathSeparators(List<String> browsePathSeparators) {
        this.browsePathSeparators = browsePathSeparators != null && !browsePathSeparators.isEmpty()
                ? browsePathSeparators
                : List.of(".", "/", "\\");
    }

    // ================================================================
    // Браузинг
    // ================================================================

    public List<BrowseNodeDto> browseTree() throws Exception {
        if (!connected.get() || server == null) {
            throw new IllegalStateException("Not connected: " + connectionConfig.getName());
        }

        log.info("browseTree() start for '{}', separators={}",
                connectionConfig.getName(), browsePathSeparators);

        List<BrowseNodeDto> bestTree = List.of();
        String bestStrategy = "none";
        int bestLeaves = 0;

        TreeBrowser treeBrowser = server.getTreeBrowser();
        if (treeBrowser != null) {
            try {
                treeBrowser.setBatchSize(10);
                Branch root = treeBrowser.browse();
                List<BrowseNodeDto> tree = convertBranch(root);
                int leaves = countLeaves(tree);
                int nodes = countNodes(tree);
                log.info("TreeBrowser.browse() for '{}': rootBranches={}, rootLeaves={}, nodes={}, leaves={}",
                        connectionConfig.getName(),
                        root.getBranches().size(),
                        root.getLeaves().size(),
                        nodes,
                        leaves);
                dumpBrowse("tree-browser-browse", flattenTree(tree));
                if (leaves > bestLeaves) {
                    bestLeaves = leaves;
                    bestTree = tree;
                    bestStrategy = "TreeBrowser.browse()";
                }
            } catch (Exception e) {
                log.warn("TreeBrowser.browse() failed for '{}': {} - {}",
                        connectionConfig.getName(), e.getClass().getSimpleName(), e.getMessage());
            }

            try {
                Branch root = treeBrowser.browseBranches();
                log.info("TreeBrowser.browseBranches() for '{}': {} root branches",
                        connectionConfig.getName(), root.getBranches().size());
                List<BrowseNodeDto> result = new ArrayList<>();
                for (Branch branch : root.getBranches()) {
                    try {
                        recursivelyFill(treeBrowser, branch);
                        List<BrowseNodeDto> branchTree = convertBranch(branch);
                        result.addAll(branchTree);
                        log.info("TreeBrowser recursive fill('{}') for '{}': nodes={}, leaves={}",
                                branch.getName(), connectionConfig.getName(),
                                countNodes(branchTree), countLeaves(branchTree));
                    } catch (Exception e) {
                        log.warn("TreeBrowser fill('{}') failed for '{}': {} - {}",
                                branch.getName(), connectionConfig.getName(),
                                e.getClass().getSimpleName(), e.getMessage());
                    }
                }
                int leaves = countLeaves(result);
                int nodes = countNodes(result);
                log.info("TreeBrowser recursive branch-by-branch for '{}': nodes={}, leaves={}",
                        connectionConfig.getName(), nodes, leaves);
                dumpBrowse("tree-browser-recursive", flattenTree(result));
                if (leaves > bestLeaves) {
                    bestLeaves = leaves;
                    bestTree = result;
                    bestStrategy = "TreeBrowser.recursiveFill()";
                }
            } catch (Exception e) {
                log.warn("TreeBrowser recursive fill failed for '{}': {} - {}",
                        connectionConfig.getName(), e.getClass().getSimpleName(), e.getMessage());
            }
        } else {
            log.warn("server.getTreeBrowser() returned null for '{}'", connectionConfig.getName());
        }

        FlatBrowser flatBrowser = server.getFlatBrowser();
        if (flatBrowser != null) {
            List<String> filters = List.of("", "*", "%");
            for (String filter : filters) {
                try {
                    Collection<String> items = flatBrowser.browse(filter);
                    log.info("FlatBrowser.browse('{}') for '{}': {} items",
                            filter, connectionConfig.getName(), items.size());
                    dumpBrowse("flat-browser-" + (filter.isEmpty() ? "empty" : filter), items);
                    if (items.size() > bestLeaves) {
                        List<BrowseNodeDto> tree = buildTreeFromFlat(items);
                        int leaves = countLeaves(tree);
                        if (leaves > bestLeaves) {
                            bestLeaves = leaves;
                            bestTree = tree;
                            bestStrategy = "FlatBrowser.filter='" + filter + "'";
                        }
                    }
                } catch (Exception e) {
                    log.warn("FlatBrowser.browse('{}') failed for '{}': {} - {}",
                            filter, connectionConfig.getName(),
                            e.getClass().getSimpleName(), e.getMessage());
                }
            }
        } else {
            log.warn("server.getFlatBrowser() returned null for '{}'", connectionConfig.getName());
        }

        if (bestLeaves > 0) {
            log.info("browseTree() for '{}' choosing strategy '{}': nodes={}, leaves={}",
                    connectionConfig.getName(), bestStrategy, countNodes(bestTree), bestLeaves);
            return bestTree;
        }

        throw new UnsupportedOperationException(
                "Unable to browse " + connectionConfig.getName() + " - see logs");
    }

    private void deliverValue(Long tagId, ItemState state, TagValueSink sink) {
        if (state == null) {
            sink.accept(tagId, null, "Bad_CommunicationFailure", Instant.now());
            return;
        }
        try {
            Object value = OpcDaValues.unwrapVariant(state.getValue());
            if (value instanceof String str) {
                value = OpcDaValues.fixCyrillicMojibake(str);
            }
            String quality = OpcDaValues.parseOpcQualityDetailed(state.getQuality());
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
            int code = errorCodeOf(e);
            String friendly = code != 0 ? resolveError(code) : e.getMessage();
            log.debug("addItem failed for '{}': {}", itemId, friendly);
            throw e;
        }
    }

    public String resolveError(int errorCode) {
        if (errorCode == 0) return "0x00000000 (OK)";
        if (server == null || !connected.get()) {
            return String.format("0x%08X", errorCode);
        }
        try {
            String msg = server.getErrorMessage(errorCode);
            if (msg != null && !msg.startsWith("Unknown error")) {
                return msg;
            }
        } catch (Exception e) {
            log.debug("resolveError({}) failed: {}", errorCode, e.getMessage());
        }
        return String.format("0x%08X", errorCode);
    }

    private static int errorCodeOf(Throwable e) {
        if (e instanceof org.jinterop.dcom.common.JIException ji) {
            return ji.getErrorCode();
        }
        return 0;
    }

    public void removeItem(String itemId) {
        Item item = items.remove(itemId);
        if (item != null && group != null) {
            try { group.removeItem(itemId); }
            catch (Exception e) { log.debug("removeItem {} failed: {}", itemId, e.getMessage()); }
        }
    }

    public ItemState readSync(String itemId) throws Exception {
        Item item = addItem(itemId);
        ItemState state = item.read(false);
        lastDataTimestamp = System.currentTimeMillis();
        return state;
    }

    public boolean checkAlive() {
        if (server == null) {
            connected.set(false);
            return false;
        }

        long dataAge = System.currentTimeMillis() - lastDataTimestamp;
        if (isSubscribed() && dataAge < 10_000) {
            return true;
        }

        try {
            OPCSERVERSTATUS status = server.getServerState(2500);
            if (status == null) {
                lastServerState = "—";
                log.debug("Health probe: getServerState() == null for '{}'", connectionConfig.getName());
                return false;
            }
            OPCSERVERSTATE state = status.getServerState();
            this.lastServerState = state != null ? state.name() : "—";   // ← P0-6
            if (state != OPCSERVERSTATE.OPC_STATUS_RUNNING) {
                log.warn("OPC DA '{}' state = {} (not RUNNING) — marking lost", connectionConfig.getName(), state);
                return false;
            }
            return true;
        } catch (Throwable t) {
            lastServerState = "—";                                       // ← P0-6
            log.debug("Health probe failed for {}: {} — marking lost", connectionConfig.getName(), t.getMessage());
            return false;
        }
    }
    public String getLastServerState() { return lastServerState; }
    public void handleConnectionFailure(Throwable e) {
        lock.lock();
        try {
            String msg = String.valueOf(e.getMessage());
            boolean fatal = msg.contains("0x8001FFFF")
                    || msg.contains("0x80010108")
                    || msg.contains("0x800706BA")
                    || msg.contains("0x800703FA")
                    || msg.contains("0x800700A4")
                    || msg.contains("Connection reset")
                    || msg.contains("ping failed");
            if (fatal && connected.get()) {
                int code = errorCodeOf(e);
                String friendly = code != 0 ? resolveError(code) : msg;
                log.warn("Connection-level failure for {}: {} — marking lost",
                        connectionConfig.getName(), friendly);
                markConnectionLost();
            }
        } finally {
            lock.unlock();
        }
    }

    public void markConnectionLost() {
        lock.lock();
        try {
            boolean wasConnected = connected.get();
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
        } finally {
            lock.unlock();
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

    private void cleanupScheduler() {
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
    }

    private List<BrowseNodeDto> convertBranch(Branch branch) {
        List<BrowseNodeDto> children = new ArrayList<>();
        for (Branch b : branch.getBranches()) {
            children.addAll(convertBranch(b));
        }
        for (Leaf leaf : branch.getLeaves()) {
            children.add(new BrowseNodeDto(leaf.getName(), leaf.getItemId(), false, new ArrayList<>()));
        }
        if (branch.getName() == null) {
            return children;
        }
        return List.of(new BrowseNodeDto(branch.getName(), null, true, children));
    }

    private List<BrowseNodeDto> buildTreeFromFlat(Collection<String> flatItems) {
        Map<String, BrowseNodeDto> nodeMap = new LinkedHashMap<>();
        List<BrowseNodeDto> rootNodes = new ArrayList<>();

        String separatorRegex = browsePathSeparators.stream()
                .map(Pattern::quote)
                .collect(Collectors.joining("|"));

        for (String itemId : flatItems) {
            if (itemId == null || itemId.isBlank()) continue;
            String[] parts = itemId.split(separatorRegex);
            String currentPath = "";
            BrowseNodeDto parent = null;
            for (int i = 0; i < parts.length; i++) {
                String part = parts[i];
                if (part.isBlank()) continue;
                currentPath = currentPath.isEmpty() ? part : currentPath + "/" + part;
                boolean isLeaf = (i == parts.length - 1);
                BrowseNodeDto node = nodeMap.get(currentPath);
                if (node == null) {
                    node = new BrowseNodeDto(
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
                parent = node;
            }
        }
        return rootNodes;
    }

    private int countLeaves(List<BrowseNodeDto> nodes) {
        int n = 0;
        for (BrowseNodeDto node : nodes) {
            if (!node.isBranch()) n++;
            else n += countLeaves(node.children());
        }
        return n;
    }

    private int countNodes(List<BrowseNodeDto> nodes) {
        int n = nodes.size();
        for (BrowseNodeDto node : nodes) {
            if (node.isBranch()) n += countNodes(node.children());
        }
        return n;
    }

    private void dumpBrowse(String strategy, Collection<String> items) {
        try {
            Path dir = Paths.get("logs");
            if (!Files.exists(dir)) Files.createDirectories(dir);
            Path file = dir.resolve(String.format("browse-%s-%s-%s.txt",
                    connectionConfig.getName().replaceAll("[^a-zA-Z0-9_.-]", "_"),
                    strategy,
                    LocalDateTime.now().format(TS_FILE)));
            StringBuilder sb = new StringBuilder();
            sb.append("Strategy: ").append(strategy).append("\n");
            sb.append("Connection: ").append(connectionConfig.getName()).append("\n");
            sb.append("Count: ").append(items.size()).append("\n");
            sb.append("---\n");
            int i = 1;
            for (String item : items) {
                sb.append(i++).append(": ").append(item).append("\n");
            }
            Files.writeString(file, sb.toString(), StandardOpenOption.CREATE);
            log.info("Browse dump written: {} ({} items)", file, items.size());
        } catch (Exception e) {
            log.warn("Failed to dump browse results: {}", e.getMessage());
        }
    }

    private void recursivelyFill(TreeBrowser treeBrowser, Branch branch) throws Exception {
        treeBrowser.fill(branch);
        for (Branch child : new ArrayList<>(branch.getBranches())) {
            recursivelyFill(treeBrowser, child);
        }
    }

    private List<String> flattenTree(List<BrowseNodeDto> nodes) {
        List<String> result = new ArrayList<>();
        for (BrowseNodeDto node : nodes) {
            if (node.isBranch()) {
                result.addAll(flattenTree(node.children()));
            } else if (node.itemId() != null) {
                result.add(node.itemId());
            }
        }
        return result;
    }

    public boolean probeItem(String itemId) {
        try {
            Item item = addItem(itemId);
            if (item == null) {
                log.warn("probeItem('{}') -> addItem returned null", itemId);
                return false;
            }
            ItemState state = readSync(itemId);
            log.info("probeItem('{}') OK: value={}, quality={}",
                    itemId, state == null ? null : state.getValue(),
                    state == null ? null : state.getQuality());
            removeItem(itemId);
            return true;
        } catch (Exception e) {
            log.warn("probeItem('{}') FAILED: {} - {}",
                    itemId, e.getClass().getSimpleName(), e.getMessage());
            return false;
        }
    }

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