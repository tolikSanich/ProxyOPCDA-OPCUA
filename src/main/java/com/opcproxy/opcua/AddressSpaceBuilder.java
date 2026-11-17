package com.opcproxy.opcua;

import com.opcproxy.config.OpcUaConfig;
import com.opcproxy.core.Quality;
import com.opcproxy.opcda.async.TagConfigChangedEvent;
import com.opcproxy.persistence.entity.HierarchyNode;
import com.opcproxy.persistence.entity.OpcDaConnection;
import com.opcproxy.persistence.entity.Tag;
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

    private static final long STATUS_UNCERTAIN = 0x4000_0000L;
    private static final long STATUS_BAD = 0x8000_0000L;
    private final AlarmConditionService alarmConditionService;
    private OpcUaServer server;
    private CustomNamespace namespace;

    /** P0-22: NodeId property-узлов симуляции: tagId → суффикс → NodeId. */
    private final Map<Long, Map<String, NodeId>> simulationProps = new ConcurrentHashMap<>();

    private final OpcDaConnectionRepository opcDaConnectionRepository;
    private final Map<Long, UaFolderNode> hierarchyFolders = new ConcurrentHashMap<>();
    private final Map<Long, UaFolderNode> sourceFolders = new ConcurrentHashMap<>();

    private final TagRegistry tagRegistry;
    private final TagRepository tagRepository;
    private final HierarchyNodeRepository hierarchyRepository;
    private final OpcUaConfig opcUaConfig;
    private final SamplingIntervalResolver samplingResolver;
    private final ServerStatusOpcUaService serverStatusService;
    private final AssetStatsService assetStatsService;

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
        this.server = server; // <-- Сохраняем сервер
        namespace = new CustomNamespace(server, opcUaConfig.getNamespaceUri());
        namespace.startup();
        buildAddressSpace();
        serverStatusService.init(namespace);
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
        Map<Long, Tag> db = tagRepository.findAll().stream()
                .collect(Collectors.toMap(Tag::getId, t -> t));

        // Удалить теги, которых больше нет
        new HashSet<>(tagNodes.keySet()).stream()
                .filter(id -> !db.containsKey(id))
                .forEach(this::removeTagNode);

        for (Tag t : db.values()) {
            UaVariableNode n = tagNodes.get(t.getId());
            if (n == null) {
                try {
                    UaFolderNode f = t.getHierarchyNode() != null
                            ? hierarchyFolders.getOrDefault(t.getHierarchyNode().getId(), tagsFolder)
                            : tagsFolder;
                    createTagNode(f, t);
                } catch (UaException ex) {
                    log.warn("syncAll createTagNode({}): {}", t.getName(), ex.getMessage());
                }
            } else {
                n.setBrowseName(new QualifiedName(namespace.getNamespaceIndex(), t.getName()));
                n.setDisplayName(LocalizedText.english(t.getName()));
                n.setMinimumSamplingInterval(samplingResolver.resolve(t));
                n.setDataType(getOpcUaDataType(t.getDataType() != null ? t.getDataType().name() : null));
                applyRegistryValue(n, t.getId());
            }

            // _status
            boolean needStatus = Boolean.TRUE.equals(t.getUseDefaultValue());
            boolean hasStatus = statusNodes.containsKey(t.getId());
            if (needStatus && !hasStatus) createStatusNode(t);
            else if (!needStatus && hasStatus) removeStatusNode(t.getId());
            else if (needStatus && hasStatus) {
                UaVariableNode sn = statusNodes.get(t.getId());
                sn.setBrowseName(new QualifiedName(namespace.getNamespaceIndex(),
                        t.getName() + TagRegistry.STATUS_SUFFIX));
                sn.setDisplayName(LocalizedText.english(t.getName() + TagRegistry.STATUS_SUFFIX));
            }
            // внутри цикла по тегам, после _status-блока:
            if (Boolean.TRUE.equals(t.getSimulated()) && !simulationProps.containsKey(t.getId())) {
                createSimulationProperties(t);
            } else if (!Boolean.TRUE.equals(t.getSimulated()) && simulationProps.containsKey(t.getId())) {
                Map<String, NodeId> props = simulationProps.remove(t.getId());
                props.values().forEach(this::removeNodeIfPresent);
            }
            try { alarmConditionService.removeAlarm(t.getId()); } catch (Exception ignore) { }
            if (TagAttributesConfig.parse(t.getAttributes()).effectiveAlarmEnabled()) {
                UaFolderNode af = t.getHierarchyNode() != null
                        ? hierarchyFolders.getOrDefault(t.getHierarchyNode().getId(), tagsFolder)
                        : tagsFolder;
                try {
                    NodeId alarmNodeId = alarmConditionService.createAlarmForTag(server, namespace, t, af);
                    if (alarmNodeId != null) {
                        n.addReference(new Reference(n.getNodeId(), NodeIds.HasCondition,
                                alarmNodeId.expanded(), true));
                    }
                } catch (UaException ex) {
                    log.warn("syncAll alarm({}): {}", t.getName(), ex.getMessage());
                }
            }
        }

        // Sources (P0-20): синхронизация папок серверов
        syncSourceFolders();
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
        try {
            namespace.getNodeManager().removeNode(id);
        } catch (Exception ex) {
            log.debug("removeNodeIfPresent({}): {}", id, ex.getMessage());
        }
    }

    private void removeTagNode(Long tagId) {
        Map<String, NodeId> props = simulationProps.remove(tagId);
        if (props != null) {
            props.values().forEach(this::removeNodeIfPresent);
        }
        UaVariableNode n = tagNodes.remove(tagId);
        if (n != null) {
            try { namespace.getNodeManager().removeNode(n.getNodeId()); }
            catch (Exception ex) { log.debug("removeTagNode({}): {}", tagId, ex.getMessage()); }
        }
        removeStatusNode(tagId);
        try { alarmConditionService.removeAlarm(tagId); }
        catch (Exception ex) { log.debug("removeAlarm({}): {}", tagId, ex.getMessage()); }
    }

    private void removeStatusNode(Long tagId) {
        UaVariableNode sn = statusNodes.remove(tagId);
        if (sn != null) {
            try { namespace.getNodeManager().removeNode(sn.getNodeId()); }
            catch (Exception ex) { log.debug("removeStatusNode({}): {}", tagId, ex.getMessage()); }
        }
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

//    private void buildHierarchyNode(UaFolderNode parent, HierarchyNode node, Map<Long, List<HierarchyNode>> childrenMap) throws UaException {
//        UaFolderNode currentFolder = folder(parent, node.getName() + " (ID:" + node.getId() + ")");
//
//        // Создаем статистические переменные
//        createStatVariable(currentFolder, node.getId(), "TotalTags");
//        createStatVariable(currentFolder, node.getId(), "GoodTags");
//        createStatVariable(currentFolder, node.getId(), "BadTags");
//        createStatVariable(currentFolder, node.getId(), "ActiveAlarms");
//
//        // Рекурсия по карте в памяти
//        List<HierarchyNode> children = childrenMap.getOrDefault(node.getId(), List.of());
//        for (HierarchyNode child : children) {
//            buildHierarchyNode(currentFolder, child, childrenMap);
//        }
//
//        // Теги, привязанные к этому узлу
//        List<Tag> tags = tagRepository.findAll().stream()
//                .filter(t -> t.getHierarchyNode() != null && t.getHierarchyNode().getId().equals(node.getId()))
//                .toList();
//        for (Tag tag : tags) {
//            createTagNode(currentFolder, tag);
//        }
//    }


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

        namespace.getNodeManager().addNode(node);
        parentFolder.addOrganizes(node);
        tagNodes.put(tag.getId(), node);

        // Создаем аларм, если у тега есть уставки
        if (tag.getAttributes() != null && !tag.getAttributes().isBlank()) {
            NodeId alarmNodeId = alarmConditionService.createAlarmForTag(this.server, this.namespace, tag, parentFolder);

            // ДОБАВИТЬ: создаем ссылку HasCondition от узла тега к узлу аларма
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
            createStatusNode(tag);
        }
        applyRegistryValue(node, tag.getId());
        if (Boolean.TRUE.equals(tag.getSimulated())) {
            createSimulationProperties(tag);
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
    private void createStatusNode(Tag tag) {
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
        tagsFolder.addOrganizes(statusNode);
        statusNodes.put(tag.getId(), statusNode);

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
     * ФИКС DateTime: Date/Calendar/Instant -> Milo DateTime, ЕСЛИ узел объявлен
     * DataType=DateTime. Value обязан соответствовать DataType узла (Part 3,
     * reference.opcfoundation.org/specs/OPC-10000-3/3) — иначе клиенты получают
     * нечитаемое значение.
     */
    private Object toUaValue(NodeId nodeDataType, Object raw) {
        if (raw == null || nodeDataType == null) return raw;
        if (NodeIds.DateTime.equals(nodeDataType)) {
            if (raw instanceof java.util.Date d) return new DateTime(d.getTime());
            if (raw instanceof java.util.Calendar c) return new DateTime(c.getTimeInMillis());
            if (raw instanceof java.time.Instant i) return new DateTime(java.util.Date.from(i));
            // P-A: getValue() на TagValue для Instant теперь возвращает Long (epoch ms),
            // т.к. Variant.resolveValue(Instant) → Long. Для DA-дат (Milo DateTime)
            // getValue() также возвращает Long. Обратная совместимость с UA.
            if (raw instanceof Long l) return new DateTime(l);
            if (raw instanceof String s) {
                try {
                    return new DateTime(java.util.Date.from(java.time.Instant.parse(s)));
                } catch (Exception ignore) { /* не ISO — отдаём как есть, как было */ }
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