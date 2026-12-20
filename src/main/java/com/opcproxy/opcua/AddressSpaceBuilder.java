package com.opcproxy.opcua;

import com.opcproxy.config.OpcUaConfig;
import com.opcproxy.core.Quality;
import com.opcproxy.history.HistoryIndex;
import com.opcproxy.opcda.async.TagConfigChangedEvent;
import com.opcproxy.opcua.history.UaHistoryProvider;
import com.opcproxy.persistence.entity.HierarchyNode;
import com.opcproxy.persistence.entity.OpcDaConnection;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.enums.DataType;
import com.opcproxy.persistence.repository.HierarchyNodeRepository;
import com.opcproxy.persistence.repository.OpcDaConnectionRepository;
import com.opcproxy.persistence.repository.TagRepository;
import com.opcproxy.simulation.SimulationConfig;
import com.opcproxy.tags.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.milo.opcua.sdk.core.AccessLevel;
import org.eclipse.milo.opcua.sdk.core.Reference;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.nodes.UaFolderNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.builtin.*;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

@Slf4j
@Component
@RequiredArgsConstructor
public class AddressSpaceBuilder {
    /** Имена stat-узлов узла иерархии — как в buildHierarchyNode/onAssetStatsUpdated. */
    private static final List<String> STAT_NAMES =
            List.of("TotalTags", "GoodTags", "BadTags", "ActiveAlarms");
    private static final long STATUS_UNCERTAIN = 0x4000_0000L;
    private static final long STATUS_BAD = 0x8000_0000L;
    private final HistoryIndex historyIndex;
    private final AlarmConditionService alarmConditionService;
    private OpcUaServer server;
    private CustomNamespace namespace;

    /** P0-22: NodeId property-узлов симуляции: tagId → суффикс → NodeId. */
    private final Map<Long, Map<String, NodeId>> simulationProps = new ConcurrentHashMap<>();

    private final OpcDaConnectionRepository opcDaConnectionRepository;
    private final Map<Long, UaFolderNode> hierarchyFolders = new ConcurrentHashMap<>();

    private final Map<Long, UaFolderNode> sourceFolders = new ConcurrentHashMap<>();
    /** Кэш Tags/Unassigned: folder() создаёт новый узел, повторно вызывать нельзя. */
    private UaFolderNode unassignedFolder;

    /** tagId → NodeId папки, в которой узел реально лежит (для детекта переноса). */
    private final Map<Long, NodeId> tagParentFolder = new ConcurrentHashMap<>();
    /** tagId → NodeId папки, в которой лежит _status узел (для удаления). */
    private final Map<Long, NodeId> statusParentFolder = new ConcurrentHashMap<>();
    /** tagId → DataType, с которым узел реально создан (для детекта смены типа). */
    private final Map<Long, DataType> tagDataType =
            new ConcurrentHashMap<>();
    /** hierarchyNodeId → parentId (0 = Tags); для детекта смены родителя папки. */
    private final Map<Long, Long> folderParentId = new ConcurrentHashMap<>();

    private final TagRegistry tagRegistry;
    private final TagRepository tagRepository;
    private final HierarchyNodeRepository hierarchyRepository;
    private final OpcUaConfig opcUaConfig;
    private final SamplingIntervalResolver samplingResolver;
    private final ServerStatusOpcUaService serverStatusService;
    private final AssetStatsService assetStatsService;
    private final UaHistoryProvider uaHistoryProvider;

    private final Map<Long, UaVariableNode> statusNodes = new ConcurrentHashMap<>();
    private final Map<Long, UaVariableNode> tagNodes = new ConcurrentHashMap<>();
    //TODO:  для группировки тегов по подключению внутри Sources
    private final Map<Long, NodeId> tagConnFolderMap = new ConcurrentHashMap<>();

    // Кеш статистических узлов: Key = nodeId + "." + statName (TotalTags, GoodTags, etc.)
    private final Map<String, UaVariableNode> statNodes = new ConcurrentHashMap<>();

    private final AtomicBoolean syncAllScheduled = new AtomicBoolean(false);

    private volatile boolean built = false;
    private UaFolderNode tagsFolder;
    private UaFolderNode sourcesFolder;

    public void build(OpcUaServer server) throws UaException {
        if (built) return;
        built = true;
        this.server = server;                                   // <-- Сохраняем сервер
        namespace = new CustomNamespace(server, opcUaConfig.getNamespaceUri());
        namespace.setHistoryProvider(uaHistoryProvider);
        namespace.startup();
        buildAddressSpace();
        serverStatusService.init(namespace);
        // В2: применяем гейт publish_ua сразу после сборки — иначе узлы
        // непубликуемых серверов жили бы до первого TagConfigChangedEvent.
        try {
            syncAll();
        } catch (Exception ex) {
            log.warn("UA: стартовый syncAll не выполнен: {}", ex.toString());
        }
        log.info("✅ AddressSpaceBuilder initialized (hierarchical stats)");
    }


    private void buildAddressSpace() throws UaException {
        tagsFolder = folder("Tags");
        sourcesFolder = folder("Sources");
        statNodes.clear();
        hierarchyFolders.clear();
        sourceFolders.clear();

        List<HierarchyNode> allNodes = hierarchyRepository.findAll();
        List<Tag> allTags = tagRepository.findAll();                    // ← P1-1: один запрос

        Map<Long, List<Tag>> tagsByNode = new HashMap<>();
        for (Tag t : allTags) {
            if (t.getHierarchyNode() != null) {
                tagsByNode.computeIfAbsent(t.getHierarchyNode().getId(), k -> new ArrayList<>()).add(t);
            }
        }

        Map<Long, List<HierarchyNode>> childrenMap = new HashMap<>();
        List<HierarchyNode> roots = new ArrayList<>();
        for (HierarchyNode n : allNodes) {
            if (n.getParent() != null) childrenMap.computeIfAbsent(n.getParent().getId(), k -> new ArrayList<>()).add(n);
            else roots.add(n);
        }

        for (HierarchyNode root : roots) buildHierarchyNode(tagsFolder, root, childrenMap, tagsByNode);

        UaFolderNode unassigned = folder(tagsFolder, "Unassigned");
        for (Tag tag : allTags) {
            if (tag.getHierarchyNode() == null) createTagNode(unassigned, tag);
        }

        // P0-20: Sources/<connId>
        for (OpcDaConnection c : opcDaConnectionRepository.findAll()) {
            createSourceFolder(c);
        }

        log.info("Address Space built. Roots: {}, Unassigned tags: {}, Sources: {}",
                roots.size(), allTags.stream().filter(t -> t.getHierarchyNode() == null).count(),
                sourceFolders.size());
    }
    private void createSourceFolder(OpcDaConnection c) {
        UaFolderNode connFolder = folder(sourcesFolder, c.getName());
        connFolder.setDescription(LocalizedText.english(
                "OPC DA: " + c.getHost() + " / " + c.getProgIdOrClsid()));
        sourceFolders.put(c.getId(), connFolder);

        // host (String, static)
        createReadonlyString(connFolder, "Source/" + c.getId() + "/host",
                "host", c.getHost());
        // progId (String, static)
        createReadonlyString(connFolder, "Source/" + c.getId() + "/progId",
                "progId", c.getProgIdOrClsid());
        // connectionState — НЕ дублируем: Organizes-ссылка на ServerStatus/<connId>
        // (значение обновляется ServerStatusOpcUaService, значение уже в UA)
    }
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onTagConfigChanged(TagConfigChangedEvent e) {
        if (namespace == null) return;
        if (syncAllScheduled.compareAndSet(false, true)) {
            Thread.ofVirtual().name("ua-sync-all").start(() -> {
                try { Thread.sleep(300); } catch (InterruptedException ignored) { return; }
                syncAllScheduled.set(false);
                try { syncAll(); } catch (Exception ex) { log.warn("UA syncAll: {}", ex.getMessage()); }
            });
        }
    }

    private synchronized void syncAll() {
        if (namespace == null) return;

        syncHierarchyFolders();

        Map<Long, Tag> db = tagRepository.findAll().stream()
                .collect(Collectors.toMap(Tag::getId, t -> t));

        int removed = 0;
        for (Long id : new HashSet<>(tagNodes.keySet())) {
            if (!db.containsKey(id)) { removeTagNode(id); removed++; }
        }

        int failed = 0;
        for (Tag t : db.values()) {
            // Изоляция: один проблемный тег НЕ обрывает синхронизацию остальных.
            try {
                syncOneTag(t);
            } catch (Exception ex) {
                failed++;
                log.warn("UA syncAll tag '{}' (id={}): {}", t.getName(), t.getId(), ex.toString());
            }
        }

        syncSourceFolders();
        log.info("UA syncAll: тегов в БД={} · узлов в кэше={} · удалено={} · ошибок={}",
                db.size(), tagNodes.size(), removed, failed);
    }

    /** Синхронизация одного тега: узел, _status, simulation-properties, аларм. */
    private void syncOneTag(Tag t) throws UaException {
        // В2: сервер снят с публикации в UA — узел не создаём, существующий снимаем.
        // removeTagNode() заодно убирает _status, simulation-property и аларм.
        if (!uaPublished(t)) {
            if (tagNodes.containsKey(t.getId())) {
                removeTagNode(t.getId());
                log.info("UA: тег '{}' снят с публикации (publish_ua=false у сервера)", t.getName());
            }
            return;
        }

        UaVariableNode n = tagNodes.get(t.getId());
        if (n == null) {
            createTagNode(targetFolderFor(t), t);
            n = tagNodes.get(t.getId());          // ФИКС: узел создан — берём ссылку
        } else {
            n.setBrowseName(new QualifiedName(namespace.getNamespaceIndex(), t.getName()));
            n.setDisplayName(LocalizedText.english(t.getName()));
            n.setMinimumSamplingInterval(samplingResolver.resolve(t));
            n.setDataType(getOpcUaDataType(t.getDataType() != null ? t.getDataType().name() : null));
            applyRegistryValue(n, t.getId());
            // привязка к иерархии изменилась → переносим узел
            UaFolderNode target = targetFolderFor(t);
            NodeId was = tagParentFolder.get(t.getId());
            if (was == null || !was.equals(target.getNodeId())) {
                removeTagNode(t.getId());
                createTagNode(target, t);
                n = tagNodes.get(t.getId());
                log.info("UA: тег '{}' → папка '{}'", t.getName(), target.getBrowseName().getName());
            }
        }
        if (n == null) return;

        boolean needStatus = Boolean.TRUE.equals(t.getUseDefaultValue());
        boolean hasStatus = statusNodes.containsKey(t.getId());
        if (needStatus && !hasStatus) createStatusNode(t, targetFolderFor(t));
        else if (!needStatus && hasStatus) removeStatusNode(t.getId());
        else if (needStatus && hasStatus) {
            UaVariableNode sn = statusNodes.get(t.getId());
            sn.setBrowseName(new QualifiedName(namespace.getNamespaceIndex(),
                    t.getName() + TagRegistry.STATUS_SUFFIX));
            sn.setDisplayName(LocalizedText.english(t.getName() + TagRegistry.STATUS_SUFFIX));
        }

        if (Boolean.TRUE.equals(t.getSimulated()) && !simulationProps.containsKey(t.getId())) {
            createSimulationProperties(t);
        } else if (!Boolean.TRUE.equals(t.getSimulated()) && simulationProps.containsKey(t.getId())) {
            simulationProps.remove(t.getId()).values().forEach(this::removeNodeIfPresent);
        }

        // removeAlarm() не снимает узел из NodeManager → пересоздание даёт
        // NODE_ID_COLLISION. Создаём только при отсутствии.
        NodeId alarmId = new NodeId(namespace.getNamespaceIndex(), "Alarms/" + t.getId());
        boolean alarmExists = namespace.getNodeManager().getNode(alarmId).isPresent();
        boolean wantAlarm = TagAttributesConfig.parse(t.getAttributes()).effectiveAlarmEnabled();
        if (wantAlarm && !alarmExists) {
            try {
                NodeId created = alarmConditionService.createAlarmForTag(
                        server, namespace, t, targetFolderFor(t));
                if (created != null) {
                    n.addReference(new Reference(n.getNodeId(), NodeIds.HasCondition,
                            created.expanded(), true));
                }
            } catch (Exception ex) {
                log.warn("UA alarm({}): {}", t.getName(), ex.toString());
            }
        } else if (!wantAlarm && alarmExists) {
            try { alarmConditionService.removeAlarm(t.getId()); } catch (Exception ignore) { }
            removeNodeIfPresent(alarmId);
        }
    }

    // ==================================================================
    // Синхронизация иерархии в AddressSpace без перезапуска
    // ==================================================================

    /** Идемпотентный доступ к Tags/Unassigned (создан в buildAddressSpace). */
    private UaFolderNode unassignedFolder() {
        if (unassignedFolder != null) return unassignedFolder;
        NodeId id = new NodeId(namespace.getNamespaceIndex(),
                tagsFolder.getBrowseName().getName() + "/Unassigned");
        var existing = namespace.getNodeManager().getNode(id).orElse(null);
        unassignedFolder = (existing instanceof UaFolderNode f)
                ? f : folder(tagsFolder, "Unassigned");
        return unassignedFolder;
    }
    /** Куда тег должен лежать по текущей конфигурации. */
    private UaFolderNode targetFolderFor(Tag t) {
        if (t.getHierarchyNode() == null) return unassignedFolder();
        return hierarchyFolders.getOrDefault(t.getHierarchyNode().getId(), unassignedFolder());
    }
    /**
     * В2: публикация тега в OPC UA разрешена на уровне подключения.
     * CALC-теги (connection == null) публикуются всегда.
     * null трактуем как «публиковать» — безопасный дефолт для старых строк.
     */
    private boolean uaPublished(Tag t) {
        OpcDaConnection c = t.getConnection();
        return c == null || !Boolean.FALSE.equals(c.getPublishUa());
    }
    /** Папки узлов иерархии: создать новые (+stat-узлы), переименовать, удалить. */
    private void syncHierarchyFolders() {
        List<HierarchyNode> all = hierarchyRepository.findAll();
        Map<Long, HierarchyNode> byId = new HashMap<>();
        for (HierarchyNode n : all) byId.put(n.getId(), n);

        for (Long id : new HashSet<>(hierarchyFolders.keySet())) {
            if (byId.containsKey(id)) continue;
            for (String stat : STAT_NAMES) {
                UaVariableNode sn = statNodes.remove(id + "." + stat);
                if (sn != null) removeWithRef(hierarchyFolders.get(id), sn.getNodeId());
            }
            UaFolderNode f = hierarchyFolders.remove(id);
            if (f != null) removeWithRef(tagsFolder, f.getNodeId());
            log.info("UA: папка иерархии id={} удалена", id);
        }

        List<HierarchyNode> ordered = new ArrayList<>(all);
        ordered.sort(Comparator.comparingInt(n -> hierarchyDepth(n, byId)));

        for (HierarchyNode n : ordered) {
            Long parentId = n.getParent() != null ? n.getParent().getId() : 0L;
            UaFolderNode parent = parentId == 0L
                    ? tagsFolder
                    : hierarchyFolders.getOrDefault(parentId, tagsFolder);
            String browse = n.getName() + " (ID:" + n.getId() + ")";

            UaFolderNode f = hierarchyFolders.get(n.getId());
            if (f == null) {
                f = folder(parent, browse);
                hierarchyFolders.put(n.getId(), f);
                log.info("UA: создана папка '{}' под '{}'", browse, parent.getBrowseName().getName());
            } else if (!browse.equals(f.getBrowseName().getName())) {
                f.setBrowseName(new QualifiedName(namespace.getNamespaceIndex(), browse));
                f.setDisplayName(LocalizedText.english(browse));
            }

            if (!statNodes.containsKey(n.getId() + ".TotalTags")) {
                for (String stat : STAT_NAMES) createStatVariable(f, n.getId(), stat);
            }
        }
    }

    /**
     * Снимает папку узла, все её папки-потомки и их stat-узлы.
     * Узлы тегов не трогаем: их перенесёт reparentMovedTags() — он вызывает
     * removeTagNode()/createTagNode(), а NodeId тега ("Tags/&lt;id&gt;") не меняется.
     */
    private void dropFolderSubtree(Long rootId, Map<Long, HierarchyNode> byId) {
        Set<Long> affected = new HashSet<>();
        affected.add(rootId);
        boolean grew = true;
        while (grew) {
            grew = false;
            for (HierarchyNode n : byId.values()) {
                Long p = n.getParent() != null ? n.getParent().getId() : null;
                if (p != null && affected.contains(p) && affected.add(n.getId())) grew = true;
            }
        }
        for (Long id : affected) {
            for (String stat : STAT_NAMES) {
                UaVariableNode sn = statNodes.remove(id + "." + stat);
                if (sn != null) removeNodeIfPresent(sn.getNodeId());
            }
            UaFolderNode f = hierarchyFolders.remove(id);
            folderParentId.remove(id);
            if (f != null) removeNodeIfPresent(f.getNodeId());
        }
    }

    /**
     * Stat-узлы узла иерархии — тем же штатным методом, что и при build(),
     * поэтому NodeId совпадают с созданными при старте ("Stats/<id>/<name>").
     * Guard по ключу карты: createStatVariable не идемпотентен.
     */
    private void ensureStatNodes(Long hierarchyNodeId, UaFolderNode folder) {
        if (statNodes.containsKey(hierarchyNodeId + ".TotalTags")) return;
        for (String stat : STAT_NAMES) {
            createStatVariable(folder, hierarchyNodeId, stat);
        }
    }



    private int hierarchyDepth(HierarchyNode n, Map<Long, HierarchyNode> byId) {
        int d = 0;
        Set<Long> seen = new HashSet<>();
        HierarchyNode p = n.getParent();
        while (p != null && d < 64) {
            if (!seen.add(p.getId())) break;
            d++;
            HierarchyNode cur = byId.get(p.getId());
            p = cur != null ? cur.getParent() : null;
        }
        return d;
    }

    /**
     * Перенос узлов тегов в папки, соответствующие текущей привязке.
     * NodeId тега ("Tags/&lt;id&gt;") не меняется, поэтому registered nodes
     * и HistoryRead у клиента продолжают работать по тому же идентификатору.
     */
    private void reparentMovedTags() {
        for (Tag t : tagRepository.findAll()) {
            if (!tagNodes.containsKey(t.getId())) continue;
            UaFolderNode target = targetFolderFor(t);
            NodeId was = tagParentFolder.get(t.getId());
            if (was != null && was.equals(target.getNodeId())) continue;
            try {
                removeTagNode(t.getId());
                createTagNode(target, t);
                log.info("UA: тег '{}' → папка '{}'", t.getName(), target.getBrowseName().getName());
            } catch (Exception ex) {
                log.warn("UA reparent({}): {}", t.getName(), ex.getMessage());
            }
        }
    }
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onConnectionConfigChanged(com.opcproxy.opcda.async.ConnectionConfigChangedEvent e) {
        if (namespace == null) return;
        if (syncAllScheduled.compareAndSet(false, true)) {
            Thread.ofVirtual().name("ua-sync-sources").start(() -> {
                try { Thread.sleep(300); } catch (InterruptedException ignored) { return; }
                syncAllScheduled.set(false);
                try { syncSourceFolders(); } catch (Exception ex) { log.warn("UA syncSources: {}", ex.getMessage()); }
            });
        }
    }
    private void syncSourceFolders() {
        Map<Long, OpcDaConnection> db = opcDaConnectionRepository.findAll().stream()
                .collect(Collectors.toMap(OpcDaConnection::getId, c -> c));
        new HashSet<>(sourceFolders.keySet()).stream()
                .filter(id -> !db.containsKey(id))
                .forEach(this::removeSourceFolder);
        db.values().forEach(c -> {
            if (!sourceFolders.containsKey(c.getId())) createSourceFolder(c);
            else {
                UaFolderNode f = sourceFolders.get(c.getId());
                if (!f.getBrowseName().getName().equals(c.getName())) {
                    removeSourceFolder(c.getId());
                    createSourceFolder(c);
                }
            }
        });
    }

    private void removeSourceFolder(Long connId) {
        UaFolderNode f = sourceFolders.remove(connId);
        if (f == null) return;
        try {
            // Мы точно знаем NodeId дочерних узлов из createSourceFolder.
            // (ExpandedNodeId.local() отсутствует в Milo 1.2.0-RC1; toNodeId(NamespaceTable)
            //  требует NamespaceTable — лишняя зависимость ради 2 узлов.)
            removeNodeIfPresent(new NodeId(namespace.getNamespaceIndex(), "Source/" + connId + "/host"));
            removeNodeIfPresent(new NodeId(namespace.getNamespaceIndex(), "Source/" + connId + "/progId"));
            removeNodeIfPresent(f.getNodeId());
        } catch (Exception ex) {
            log.debug("removeSourceFolder({}): {}", connId, ex.getMessage());
        }
    }

    private void removeNodeIfPresent(NodeId id) {
        if (id == null || namespace == null) return;
        try {
            var node = namespace.getNodeManager().getNode(id).orElse(null);
            if (node != null) namespace.getNodeManager().removeNode(node);
        } catch (Exception ex) {
            log.warn("removeNodeIfPresent({}): {}", id, ex.toString());
        }
    }
    /** Папка по NodeId (для снятия Organizes-ссылки при удалении). */
    private UaFolderNode folderByNodeId(NodeId id) {
        if (id == null || namespace == null) return null;
        var n = namespace.getNodeManager().getNode(id).orElse(null);
        return n instanceof UaFolderNode f ? f : null;
    }



    /**
     * Снять узел ВМЕСТЕ с Organizes-ссылкой родителя — иначе Browse продолжает
     * его возвращать (тот же порядок, что в ServerStatusOpcUaService).
     */
    private void removeWithRef(UaFolderNode parent, NodeId childId) {
        if (childId == null || namespace == null) return;
        if (parent != null) {
            try {
                parent.removeReference(new Reference(parent.getNodeId(), NodeIds.Organizes,
                        childId.expanded(), true));
            } catch (Exception ex) {
                log.warn("UA: не снята ссылка {} → {}: {}", parent.getNodeId(), childId, ex.toString());
            }
        }
        var node = namespace.getNodeManager().getNode(childId).orElse(null);
        try {
            if (node != null) namespace.getNodeManager().removeNode(node);
        } catch (Exception ex) {
            log.warn("UA: removeNode({}) не удался: {}", childId, ex.toString());
        }
        if (namespace.getNodeManager().getNode(childId).isPresent()) {
            log.warn("UA: узел {} ОСТАЛСЯ в NodeManager — клиент продолжит его видеть", childId);
        }
    }

    private void removeTagNode(Long tagId) {
        NodeId parentId = tagParentFolder.remove(tagId);
        if (namespace != null) {
            historyIndex.unregister(new NodeId(namespace.getNamespaceIndex(), "Tags/" + tagId));
        }
        Map<String, NodeId> props = simulationProps.remove(tagId);
        if (props != null) props.values().forEach(this::removeNodeIfPresent);

        UaVariableNode n = tagNodes.remove(tagId);
        NodeId nodeId = n != null ? n.getNodeId()
                : new NodeId(namespace.getNamespaceIndex(), "Tags/" + tagId);
        removeWithRef(folderByNodeId(parentId), nodeId);

        removeStatusNode(tagId);
        try { alarmConditionService.removeAlarm(tagId); }
        catch (Exception ex) { log.warn("removeAlarm({}): {}", tagId, ex.toString()); }
    }
    /**
     * Тип тега изменился (автокоррекция или правка в карточке) — атрибут DataType
     * узла UA неизменяем на живом узле, поэтому пересоздаём. NodeId = "Tags/<id>"
     * сохраняется, registered nodes клиента продолжают работать.
     */
    private void rebuildIfTypeChanged() {
        for (Tag t : tagRepository.findAll()) {
            if (!tagNodes.containsKey(t.getId())) continue;
            var was = tagDataType.get(t.getId());
            if (was == t.getDataType()) continue;      // enum: сравнение по идентичности
            UaFolderNode parent = targetFolderFor(t);
            try {
                removeTagNode(t.getId());
                createTagNode(parent, t);
                log.info("UA: тег '{}' пересоздан — DataType {} → {}",
                        t.getName(), was, t.getDataType());
            } catch (Exception ex) {
                log.warn("UA rebuild type({}): {}", t.getName(), ex.getMessage());
            }
        }
    }
    private void removeStatusNode(Long tagId) {
        UaVariableNode sn = statusNodes.remove(tagId);
        NodeId parentId = statusParentFolder.remove(tagId);
        NodeId id = sn != null ? sn.getNodeId()
                : (namespace == null ? null
                : new NodeId(namespace.getNamespaceIndex(), "Tags/" + tagId + TagRegistry.STATUS_SUFFIX));
        removeWithRef(folderByNodeId(parentId), id);
    }
    private void createReadonlyString(UaFolderNode parent, String nodeIdSuffix,
                                      String browseName, String initialValue) {
        NodeId nodeId = new NodeId(namespace.getNamespaceIndex(), nodeIdSuffix);
        UaVariableNode node = new UaVariableNode.UaVariableNodeBuilder(namespace.getNodeContext())
                .setNodeId(nodeId)
                .setBrowseName(new QualifiedName(namespace.getNamespaceIndex(), browseName))
                .setDisplayName(LocalizedText.english(browseName))
                .setDataType(NodeIds.String)
                .setTypeDefinition(NodeIds.BaseDataVariableType)
                .setAccessLevel(EnumSet.of(AccessLevel.CurrentRead))
                .setUserAccessLevel(EnumSet.of(AccessLevel.CurrentRead))
                .build();
        node.setMinimumSamplingInterval(0.0);
        node.setValue(new DataValue(new Variant(initialValue), StatusCode.GOOD, new DateTime(Instant.now())));
        namespace.getNodeManager().addNode(node);
        parent.addOrganizes(node);
    }

    private void buildHierarchyNode(UaFolderNode parent, HierarchyNode node,
                                    Map<Long, List<HierarchyNode>> childrenMap,
                                    Map<Long, List<Tag>> tagsByNode) throws UaException {
        UaFolderNode currentFolder = folder(parent, node.getName() + " (ID:" + node.getId() + ")");
        hierarchyFolders.put(node.getId(), currentFolder);            // ← P0-1: кэш
        createStatVariable(currentFolder, node.getId(), "TotalTags");
        createStatVariable(currentFolder, node.getId(), "GoodTags");
        createStatVariable(currentFolder, node.getId(), "BadTags");
        createStatVariable(currentFolder, node.getId(), "ActiveAlarms");
        for (HierarchyNode child : childrenMap.getOrDefault(node.getId(), List.of())) {
            buildHierarchyNode(currentFolder, child, childrenMap, tagsByNode);
        }
        for (Tag tag : tagsByNode.getOrDefault(node.getId(), List.of())) {
            createTagNode(currentFolder, tag);
        }
    }


    private void createStatVariable(UaFolderNode folder, Long hierarchyNodeId, String statName) {
        NodeId nodeId = new NodeId(namespace.getNamespaceIndex(), "Stats/" + hierarchyNodeId + "/" + statName);
        UaVariableNode node = new UaVariableNode.UaVariableNodeBuilder(namespace.getNodeContext())
                .setNodeId(nodeId)
                .setBrowseName(new QualifiedName(namespace.getNamespaceIndex(), statName))
                .setDisplayName(LocalizedText.english(statName))
                .setDataType(NodeIds.Int32)
                .setTypeDefinition(NodeIds.BaseDataVariableType)
                .setAccessLevel(EnumSet.of(AccessLevel.CurrentRead))
                .setUserAccessLevel(EnumSet.of(AccessLevel.CurrentRead))
                .build();

        node.setMinimumSamplingInterval(1000.0);

        NodeStatsDto stats = assetStatsService.getStats(hierarchyNodeId);
        int val = switch (statName) {
            case "TotalTags" -> stats.totalTags();
            case "GoodTags" -> stats.goodTags();
            case "BadTags" -> stats.badTags();
            case "ActiveAlarms" -> stats.activeAlarms();
            default -> 0;
        };

        node.setValue(new DataValue(new Variant(val), StatusCode.GOOD, new DateTime(Instant.now())));
        namespace.getNodeManager().addNode(node);
        folder.addOrganizes(node);

        statNodes.put(hierarchyNodeId + "." + statName, node);
    }

    @EventListener
    public void onAssetStatsUpdated(AssetStatsUpdatedEvent event) {
        if (namespace == null) return;
        NodeStatsDto stats = event.stats();
        Long nodeId = event.nodeId();

        updateStat(nodeId, "TotalTags", stats.totalTags());
        updateStat(nodeId, "GoodTags", stats.goodTags());
        updateStat(nodeId, "BadTags", stats.badTags());
        updateStat(nodeId, "ActiveAlarms", stats.activeAlarms());
    }

    private void updateStat(Long hierarchyNodeId, String statName, int value) {
        UaVariableNode node = statNodes.get(hierarchyNodeId + "." + statName);
        if (node != null) {
            node.setValue(new DataValue(new Variant(value), StatusCode.GOOD, new DateTime(Instant.now())));
        }
    }

    // --- Далее старые методы для узлов, но createTagNode теперь принимает parentFolder ---

    private UaFolderNode folder(String name) {
        return folder(null, name);
    }

    private UaFolderNode folder(UaFolderNode parent, String name) {
        NodeId id = new NodeId(namespace.getNamespaceIndex(), (parent == null ? "" : parent.getBrowseName().getName() + "/") + name);
        UaFolderNode f = new UaFolderNode(namespace.getNodeContext(), id,
                new QualifiedName(namespace.getNamespaceIndex(), name),
                LocalizedText.english(name));
        namespace.getNodeManager().addNode(f);
        if (parent == null) {
            f.addReference(new Reference(id, NodeIds.Organizes, NodeIds.ObjectsFolder.expanded(), false));
        } else {
            parent.addOrganizes(f);
        }
        return f;
    }
    private void createTagNode(UaFolderNode parentFolder, Tag tag) throws UaException {
        NodeId nodeId = new NodeId(namespace.getNamespaceIndex(), "Tags/" + tag.getId());
        if (namespace.getNodeManager().getNode(nodeId).isPresent()) {
            log.warn("UA: NodeId {} уже существует — снимаю остаток перед созданием '{}'",
                    nodeId, tag.getName());
            removeWithRef(folderByNodeId(tagParentFolder.get(tag.getId())), nodeId);
        }
        UaVariableNode node = new UaVariableNode.UaVariableNodeBuilder(namespace.getNodeContext())
                .setNodeId(nodeId)
                .setBrowseName(new QualifiedName(namespace.getNamespaceIndex(), tag.getName()))
                .setDisplayName(LocalizedText.english(tag.getName()))
                .setDataType(getOpcUaDataType(tag.getDataType() != null ? tag.getDataType().name() : null))
                .setTypeDefinition(NodeIds.BaseDataVariableType)
                .setAccessLevel(EnumSet.of(AccessLevel.CurrentRead))
                .setUserAccessLevel(EnumSet.of(AccessLevel.CurrentRead))
                .build();
        node.setMinimumSamplingInterval(samplingResolver.resolve(tag));
        node.setValue(new DataValue(new Variant(null), StatusCode.BAD, new DateTime(Instant.now())));
        // D-DESC: UA-атрибут Description из Tag.description (импорт/ручная правка)
        if (tag.getDescription() != null && !tag.getDescription().isBlank()) {
            node.setDescription(LocalizedText.english(tag.getDescription()));
        }
        if (Boolean.TRUE.equals(tag.getHistorize())) {
            node.setAccessLevel(org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ubyte(5));
            node.setUserAccessLevel(org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ubyte(5));
            node.setHistorizing(true);
            historyIndex.register(node.getNodeId(), tag.getId());
        }
        namespace.getNodeManager().addNode(node);
        parentFolder.addOrganizes(node);
        tagNodes.put(tag.getId(), node);
        if (tag.getAttributes() != null && !tag.getAttributes().isBlank()) {
            NodeId alarmNodeId = alarmConditionService.createAlarmForTag(this.server, this.namespace, tag, parentFolder);
            if (alarmNodeId != null) {
                node.addReference(new Reference(
                        node.getNodeId(),
                        NodeIds.HasCondition,
                        alarmNodeId.expanded(),
                        true
                ));
            }
        }
        if (Boolean.TRUE.equals(tag.getUseDefaultValue())) {
            // ФИКС: _status создаётся в ТОЙ ЖЕ папке, что и родительский тег
            // (сигнатура createStatusNode(Tag, UaFolderNode) — патч размещения).
            createStatusNode(tag, parentFolder);
        }
        applyRegistryValue(node, tag.getId());
        if (Boolean.TRUE.equals(tag.getSimulated())) {
            createSimulationProperties(tag);
        }
        tagParentFolder.put(tag.getId(), parentFolder.getNodeId());
        if (namespace.getNodeManager().getNode(nodeId).isEmpty()) {
            log.warn("UA: тег '{}' ({}) НЕ добавлен в NodeManager — в дереве его не будет",
                    tag.getName(), nodeId);
        } else {
            log.info("UA: узел '{}' создан в папке '{}' (NodeId {})",
                    tag.getName(), parentFolder.getBrowseName().getName(), nodeId);
        }
    }
    private void createSimulationProperties(Tag tag) {
        Long id = tag.getId();
        Map<String, NodeId> props = new ConcurrentHashMap<>();
        SimulationConfig cfg = SimulationConfig.parse(tag.getSimulationConfig());

        props.put("Simulation", createPropertyNode(id, "Simulation", "Simulation",
                NodeIds.Boolean, new Variant(true), StatusCode.GOOD));
        props.put("SimulationMode", createPropertyNode(id, "SimulationMode", "SimulationMode",
                NodeIds.String, new Variant(cfg.mode().name()), StatusCode.GOOD));
        props.put("UnderlyingQuality", createPropertyNode(id, "UnderlyingQuality", "UnderlyingQuality",
                NodeIds.String, new Variant("Bad"), StatusCode.GOOD));
        props.put("UnderlyingValue", createPropertyNode(id, "UnderlyingValue", "UnderlyingValue",
                NodeIds.BaseDataType, new Variant(null), StatusCode.BAD));

        simulationProps.put(id, props);
    }

    private NodeId createPropertyNode(Long tagId, String suffix, String browseName,
                                      NodeId dataType, Variant initialValue, StatusCode sc) {
        NodeId nodeId = new NodeId(namespace.getNamespaceIndex(),
                "Tags/" + tagId + "/" + suffix);
        UaVariableNode node = new UaVariableNode.UaVariableNodeBuilder(namespace.getNodeContext())
                .setNodeId(nodeId)
                .setBrowseName(new QualifiedName(namespace.getNamespaceIndex(), browseName))
                .setDisplayName(LocalizedText.english(browseName))
                .setDataType(dataType)
                .setTypeDefinition(NodeIds.PropertyType)
                .setAccessLevel(EnumSet.of(AccessLevel.CurrentRead))
                .setUserAccessLevel(EnumSet.of(AccessLevel.CurrentRead))
                .build();
        node.setMinimumSamplingInterval(0.0);
        node.setValue(new DataValue(initialValue, sc, new DateTime(Instant.now())));
        namespace.getNodeManager().addNode(node);

        // P0-22: HasProperty (forward) — UaNode.addProperty() package-private
        // в Milo 1.2.0-RC1. Явная Organizes-ссылка (addReference) уже используется
        // в folder(); HasProperty через тот же API.
        UaVariableNode parent = tagNodes.get(tagId);
        if (parent != null) {
            parent.addReference(new Reference(
                    parent.getNodeId(),
                    NodeIds.HasProperty,
                    node.getNodeId().expanded(),
                    true));
        }
        return nodeId;
    }
    private NodeId getOpcUaDataType(String javaDataType) {
        if (javaDataType == null) return NodeIds.BaseDataType;
        return switch (javaDataType.toUpperCase(Locale.ROOT)) {
            case "BOOLEAN" -> NodeIds.Boolean;
            case "BYTE" -> NodeIds.Byte;
            case "SBYTE" -> NodeIds.SByte;
            case "INT16" -> NodeIds.Int16;
            case "UINT16" -> NodeIds.UInt16;
            case "INT32" -> NodeIds.Int32;
            case "UINT32" -> NodeIds.UInt32;
            case "FLOAT" -> NodeIds.Float;
            case "DOUBLE" -> NodeIds.Double;
            case "STRING" -> NodeIds.String;
            case "DATETIME" -> NodeIds.DateTime;
            default -> NodeIds.BaseDataType;
        };
    }
    /**
     * Создание UA-узла для виртуального _status тега (Boolean).
     */
    /**
     * Создание UA-узла для виртуального _status тега (Boolean).
     * Узел добавляется в ту же папку, где лежит родительский тег.
     */
    private void createStatusNode(Tag tag, UaFolderNode parentFolder) {
        String statusName = tag.getName() + TagRegistry.STATUS_SUFFIX;
        NodeId statusNodeId = new NodeId(namespace.getNamespaceIndex(),
                "Tags/" + tag.getId() + TagRegistry.STATUS_SUFFIX);
        UaVariableNode statusNode = new UaVariableNode.UaVariableNodeBuilder(namespace.getNodeContext())
                .setNodeId(statusNodeId)
                .setBrowseName(new QualifiedName(namespace.getNamespaceIndex(), statusName))
                .setDisplayName(LocalizedText.english(statusName))
                .setDataType(NodeIds.Boolean)
                .setTypeDefinition(NodeIds.BaseDataVariableType)
                .setAccessLevel(EnumSet.of(AccessLevel.CurrentRead))
                .setUserAccessLevel(EnumSet.of(AccessLevel.CurrentRead))
                .build();
        statusNode.setMinimumSamplingInterval(opcUaConfig.getStatusSamplingIntervalMs());
        statusNode.setValue(new DataValue(
                new Variant(false),
                StatusCode.GOOD,
                new DateTime(Instant.now())));
        namespace.getNodeManager().addNode(statusNode);
        parentFolder.addOrganizes(statusNode);
        statusNodes.put(tag.getId(), statusNode);
        statusParentFolder.put(tag.getId(), parentFolder.getNodeId());
        // Применяем текущее значение из реестра
        applyStatusRegistryValue(statusNode, tag.getName());
    }

    private void applyRegistryValue(UaVariableNode node, Long tagId) {
        // ФИКС-2: тег не нужен — только NodeId узла (ищем id обратным lookup'ом
        // не требуется: значение берём из реестра по ключу узла)
        if (tagId == null) return;
        tagRegistry.getTagValue(tagId).ifPresent(tv -> {
            Instant now = Instant.now();
            DateTime source = tv.getTimestamp() != null
                    ? new DateTime(tv.getTimestamp()) : new DateTime(now);
            node.setValue(new DataValue(
                    new Variant(toUaValue(node.getDataType(), tv.getValue())),
                    statusCodeFor(tv.getQuality()), source, new DateTime(now)));
        });
    }
    // ------------------------------------------------------------------
    // Живые значения
    // ------------------------------------------------------------------

    /**
     * ФИКС-1: tagOf() удалён (метода не существовало — ошибка компиляции).
     * Тип для конвертации берём из САМОГО УЗЛА (node.getDataType()), а не из БД:
     * - без запроса к БД на каждое обновление (десятки тегов × 1 Гц);
     * - без NPE при отсутствующем теге;
     * - DataType узла уже синхронизирован с тегом в create/ensure.
     */
    @EventListener
    public void onTagValueUpdated(com.opcproxy.tags.TagValueUpdatedEvent event) {
        if (namespace == null) return;

        // _status: tagId теперь = id родителя (TagRegistry прокидывает), без SELECT
        if (event.getTagName() != null && TagRegistry.isStatusTag(event.getTagName())) {
            UaVariableNode statusNode = statusNodes.get(event.getTagId());
            if (statusNode != null) {
                Instant now = Instant.now();
                DateTime source = event.getSourceTimestamp() != null
                        ? new DateTime(event.getSourceTimestamp()) : new DateTime(now);
                statusNode.setValue(new DataValue(
                        new Variant(event.getValue()),
                        StatusCode.GOOD,
                        source,
                        new DateTime(now)));
            }

            return;
        }

        Instant now = Instant.now();
        DateTime source = event.getSourceTimestamp() != null
                ? new DateTime(event.getSourceTimestamp()) : new DateTime(now);
        UaVariableNode node = tagNodes.get(event.getTagId());
        if (node == null) return;
        node.setValue(new DataValue(
                new Variant(toUaValue(node.getDataType(), event.getValue())),
                statusCodeFor(event.getQuality()), source, new DateTime(now)));
        if (event.getTagId() != null) {
            tagRegistry.getTagValue(event.getTagId()).ifPresent(tv -> {
                TagValueSnapshot snap = tv.snapshot();
                if (snap.simulated()) {
                    updateSimulationProperties(event.getTagId(), snap);
                }
            });
        }
    }
    private void updateSimulationProperties(Long tagId, TagValueSnapshot snap) {
        Map<String, NodeId> props = simulationProps.get(tagId);
        if (props == null) return;
        setPropValue(props.get("UnderlyingQuality"), NodeIds.String,
                new Variant(snap.underlyingQuality()),
                statusCodeFor(snap.underlyingQuality()));
        setPropValue(props.get("UnderlyingValue"), NodeIds.BaseDataType,
                // snap.underlyingValue() — com.opcproxy.core.Variant;
                // Milo Variant.of(Object) нужен его Serializable-значение, иначе
                // обернёт наш Variant как объект-в-объект.
                Variant.of(snap.underlyingValue().getValue()),
                statusCodeFor(snap.underlyingQuality()));
    }

    private void setPropValue(NodeId propNodeId, NodeId dataType, Variant value, StatusCode sc) {
        if (propNodeId == null) return;
        var n = namespace.getNodeManager().getNode(propNodeId).orElse(null);
        if (n instanceof UaVariableNode v) {
            v.setValue(new DataValue(value, sc, new DateTime(Instant.now())));
        }
    }
    /**
     * ФИКС DateTime: Java-времена → Milo DateTime, ЕСЛИ узел объявлен DateTime.
     * D-DT: DateTime(long) в Milo 1.2 — 100-нс от 1601. Все Java-значения
     * передаём через Date/Instant-конструкторы; Long из реестра — epoch millis.
     */
    private Object toUaValue(NodeId nodeDataType, Object raw) {
        if (raw == null || nodeDataType == null) return raw;
        if (NodeIds.DateTime.equals(nodeDataType)) {
            if (raw instanceof java.util.Date d) return new DateTime(d);
            if (raw instanceof java.util.Calendar c) return new DateTime(c.getTime());
            if (raw instanceof java.time.Instant i) return new DateTime(i);
            // Variant.resolveValue(Instant) → Long (epoch millis)
            if (raw instanceof Long l) return new DateTime(java.time.Instant.ofEpochMilli(l));
            if (raw instanceof String s) {
                try {
                    return new DateTime(java.time.Instant.parse(s));
                } catch (Exception ignore) { /* не ISO — нормализатор ниже */ }
            }
            // FILETIME / java-millis / OLE-double / ISO-строка → Instant
            if (raw instanceof Number || raw instanceof String) {
                java.time.Instant i = com.opcproxy.opcda.DaValueNormalizer.toInstant(raw);
                if (i != null) return new DateTime(i);
            }
        }
        return raw;
    }
    /**
     * P-D: маппинг через {@link Quality} — единая точка правды.
     * Старый код: `startsWith("Good")` → GOOD; `startsWith("Uncertain")` → UNCERTAIN;
     * иначе → BAD. Новый — тот же результат, но через enum (без опечаток).
     */
    private StatusCode statusCodeFor(String quality) {
        // P0-22: различаем подкод Uncertain_Substituted — клиент видит «substitute value»
        if (quality != null && quality.startsWith("Uncertain_Substituted")) {
            return new StatusCode(StatusCodes.Uncertain_SubstituteValue);
        }
        return switch (Quality.of(quality).level()) {
            case GOOD -> StatusCode.GOOD;
            case UNCERTAIN -> new StatusCode(STATUS_UNCERTAIN);
            case BAD -> new StatusCode(STATUS_BAD);
        };
    }
    /**
     * Применение значения виртуального _status из реестра.
     */
    private void applyStatusRegistryValue(UaVariableNode node, String parentTagName) {
        String statusName = parentTagName + TagRegistry.STATUS_SUFFIX;
        tagRegistry.getTagValueByName(statusName).ifPresent(tv -> {
            Instant now = Instant.now();
            DateTime source = tv.getTimestamp() != null
                    ? new DateTime(tv.getTimestamp()) : new DateTime(now);
            node.setValue(new DataValue(
                    new Variant(tv.getValue()),
                    StatusCode.GOOD,
                    source,
                    new DateTime(now)));
        });
    }
}