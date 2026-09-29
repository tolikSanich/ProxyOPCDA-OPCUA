package com.opcproxy.opcua;

import com.opcproxy.config.OpcUaConfig;
import com.opcproxy.opcda.async.TagConfigChangedEvent;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.repository.OpcDaConnectionRepository;
import com.opcproxy.persistence.repository.TagRepository;
import com.opcproxy.tags.TagRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.milo.opcua.sdk.core.AccessLevel;
import org.eclipse.milo.opcua.sdk.core.Reference;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.SessionListener;
import org.eclipse.milo.opcua.sdk.server.nodes.UaFolderNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.types.builtin.*;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Address Space шлюза. Этап 7 (ТЗ 4.2 §5.3, T-34):
 *  - NodeId тега = ns;"Tags/"+tagId (стабилен при переименовании);
 *  - папка источника = ns;"Sources/"+connectionId, DisplayName = имя сервера;
 *    дерево строится Organizes-ссылками от ObjectsFolder — стандартная иерархия
 *    AddressSpace по Part 5 (reference.opcfoundation.org/specs/OPC-10000-5/8.2);
 *  - ДИНАМИКА: TagConfigChangedEvent(AFTER_COMMIT) => ensure/remove узлов без
 *    рестарта — динамическое изменение AddressSpace при конфигурационных
 *    изменениях легитимно (Best Practices, OPC-11030/8);
 *  - отключённый тег НЕ удаляется: узел остаётся и держит Bad_Disabled
 *    (ТЗ 4.2 §5.1); узел удаляется ТОЛЬКО при DELETE тега;
 *  - значения: семантика Value обязана соответствовать DataType узла (Part 3,
 *    OPC-10000-3/3) => Date/Calendar/Instant конвертируются в Milo DateTime.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AddressSpaceBuilder {

    private static final long STATUS_UNCERTAIN = 0x4000_0000L;
    private static final long STATUS_BAD = 0x8000_0000L;

    private final TagRegistry tagRegistry;
    private final TagRepository tagRepository;
    private final OpcDaConnectionRepository connectionRepository;
    private final OpcUaConfig opcUaConfig;
    private final SamplingIntervalResolver samplingResolver;
    private final ServerStatusOpcUaService serverStatusService;

    private volatile boolean built = false;
    private CustomNamespace namespace;
    private UaFolderNode tagsFolder;
    private UaFolderNode sourcesFolder;

    private final Map<Long, NodeId> tagIdToNodeIdMap = new ConcurrentHashMap<>();
    /** tagId -> папка Sources/<connId> (для снятия ссылки при удалении узла). */
    private final Map<Long, NodeId> tagConnFolderMap = new ConcurrentHashMap<>();

    public void build(OpcUaServer server) {
        if (built) {
            log.warn("Address Space already built, skipping duplicate invocation");
            return;
        }
        built = true;
        namespace = new CustomNamespace(server, opcUaConfig.getNamespaceUri());
        namespace.startup();
        buildAddressSpace();
        serverStatusService.init(namespace);           // ТЗ 4.2 §5.2
        server.getSessionManager().addSessionListener(new SessionListener() {
            @Override public void onSessionCreated(org.eclipse.milo.opcua.sdk.server.Session s) {
                log.info("UA session created: id={}, app='{}'", s.getSessionId(), s.getSessionName());
            }
            @Override public void onSessionClosed(org.eclipse.milo.opcua.sdk.server.Session s) {
                log.info("UA session closed: id={}", s.getSessionId());
            }
        });
        log.info("✅ AddressSpaceBuilder initialized (dynamic, T-34)");
    }

    private void buildAddressSpace() {
        tagsFolder = folder("Tags");
        sourcesFolder = folder("Sources");

        List<Tag> tags = tagRepository.findAllEnabledWithConnection();
        for (Tag tag : tags) {
            createTagNode(tag);
        }
        log.info("Address Space built. Enabled tags: {}, namespace index={}",
                tags.size(), namespace.getNamespaceIndex());
    }

    private UaFolderNode folder(String name) {
        NodeId id = new NodeId(namespace.getNamespaceIndex(), name);
        UaFolderNode f = new UaFolderNode(namespace.getNodeContext(), id,
                new QualifiedName(namespace.getNamespaceIndex(), name),
                LocalizedText.english(name));
        namespace.getNodeManager().addNode(f);
        // Обратная Organizes-ссылка от ObjectsFolder — паттерн Milo (Part 5:
        // иерархия AddressSpace организуется Organizes-ссылками, FolderType)
        f.addReference(new Reference(id, NodeIds.Organizes,
                NodeIds.ObjectsFolder.expanded(), false));
        return f;
    }

    // ------------------------------------------------------------------
    // Создание/обновление/удаление узлов тегов
    // ------------------------------------------------------------------

    private void createTagNode(Tag tag) {
        NodeId nodeId = new NodeId(namespace.getNamespaceIndex(), "Tags/" + tag.getId());
        UaVariableNode node = new UaVariableNode.UaVariableNodeBuilder(namespace.getNodeContext())
                .setNodeId(nodeId)
                .setBrowseName(new QualifiedName(namespace.getNamespaceIndex(), tag.getName()))
                .setDisplayName(LocalizedText.english(tag.getName()))
                .setDataType(getOpcUaDataType(
                        tag.getDataType() != null ? tag.getDataType().name() : null))  // null-safe
                .setTypeDefinition(NodeIds.BaseDataVariableType)
                .setAccessLevel(EnumSet.of(AccessLevel.CurrentRead))
                .setUserAccessLevel(EnumSet.of(AccessLevel.CurrentRead))
                .build();
        node.setMinimumSamplingInterval(samplingResolver.resolve(tag));
        node.setValue(new DataValue(new Variant(null), StatusCode.BAD, new DateTime(Instant.now())));
        namespace.getNodeManager().addNode(node);
        tagsFolder.addOrganizes(node);
        tagIdToNodeIdMap.put(tag.getId(), nodeId);

        if (tag.getConnection() != null) {
            UaFolderNode connFolder = connFolder(tag.getConnection().getId(),
                    tag.getConnection().getName());
            connFolder.addOrganizes(node);
            tagConnFolderMap.put(tag.getId(), connFolder.getNodeId());
        }
        applyRegistryValue(node);   // события могли прийти ДО создания узла
    }

    private UaFolderNode connFolder(Long connId, String connName) {
        NodeId id = new NodeId(namespace.getNamespaceIndex(), "Sources/" + connId);
        return (UaFolderNode) namespace.getNodeManager().getNode(id)
                .orElseGet(() -> {
                    UaFolderNode f = new UaFolderNode(namespace.getNodeContext(), id,
                            new QualifiedName(namespace.getNamespaceIndex(), connName),
                            LocalizedText.english(connName));
                    namespace.getNodeManager().addNode(f);
                    sourcesFolder.addOrganizes(f);
                    return f;
                });
    }

    /** T-34: реакция на CRUD тегов. AFTER_COMMIT — данные уже в БД. */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onTagConfigChanged(TagConfigChangedEvent event) {
        if (namespace == null) return;                 // UA-сервер ещё не стартовал
        try {
            if (event.tagId() != null) {
                syncTag(event.tagId());
            } else {
                syncAll();                             // агрегированное событие (saveAll)
            }
        } catch (Exception e) {
            log.warn("AddressSpace sync failed: {}", e.getMessage());
        }
    }

    private void syncTag(Long tagId) {
        tagRepository.findById(tagId).ifPresentOrElse(
                this::ensureTagNode,
                () -> removeTagNode(tagId));           // тег удалён из БД
    }

    /**
     * Массовая синхронизация (saveAll-события: автоимпорт, bulk enable/disable).
     * ФИКС §5.1: узел удаляется ТОЛЬКО если тега больше нет в БД.
     * Тег стал disabled — узел остаётся (значение Bad_Disabled придёт событием
     * значения из TagRegistry; findById здесь не нужен — достаточно existsById
     * по уже известным узлам).
     */
    private void syncAll() {
        Set<Long> alive = new HashSet<>();
        for (Tag tag : tagRepository.findAllEnabledWithConnection()) {
            ensureTagNode(tag);
            alive.add(tag.getId());
        }
        // Существующие узлы, чьи теги есть в БД, но disabled — сохраняем (ТЗ §5.1)
        for (Long id : new HashSet<>(tagIdToNodeIdMap.keySet())) {
            if (!alive.contains(id) && tagRepository.existsById(id)) {
                alive.add(id);                          // узел живёт, держит Bad_Disabled
            }
        }
        for (Long id : new HashSet<>(tagIdToNodeIdMap.keySet())) {
            if (!alive.contains(id)) removeTagNode(id);
        }
    }

    private void ensureTagNode(Tag tag) {
        NodeId nodeId = tagIdToNodeIdMap.get(tag.getId());
        if (nodeId == null) {
            createTagNode(tag);
            return;
        }
        var node = (UaVariableNode) namespace.getNodeManager().getNode(nodeId).orElse(null);
        if (node != null) {
            // Переименование: NodeId стабилен, меняются имена (ТЗ 4.2 §5.3)
            node.setDisplayName(LocalizedText.english(tag.getName()));
            node.setBrowseName(new QualifiedName(namespace.getNamespaceIndex(), tag.getName()));
            node.setDataType(getOpcUaDataType(
                    tag.getDataType() != null ? tag.getDataType().name() : null));
            node.setMinimumSamplingInterval(samplingResolver.resolve(tag));  // период тоже мог смениться
        }
    }

    private void removeTagNode(Long tagId) {
        NodeId nodeId = tagIdToNodeIdMap.remove(tagId);
        if (nodeId == null) return;
        var node = namespace.getNodeManager().getNode(nodeId).orElse(null);
        if (node != null) {
            tagsFolder.removeReference(new Reference(tagsFolder.getNodeId(),
                    NodeIds.Organizes, nodeId.expanded(), true));
            NodeId connFolderId = tagConnFolderMap.remove(tagId);
            if (connFolderId != null) {
                var folder = namespace.getNodeManager().getNode(connFolderId).orElse(null);
                if (folder != null) {
                    folder.removeReference(new Reference(connFolderId,
                            NodeIds.Organizes, nodeId.expanded(), true));
                }
            }
            namespace.getNodeManager().removeNode(node);
            log.debug("UA node removed for deleted tag {}", tagId);
        }
    }

    // ------------------------------------------------------------------
    // Живые значения
    // ------------------------------------------------------------------

    /**
     * ФИКС-1: tagOf() удалён (метода не существовало — ошибка компиляции).
     * Тип для конвертации берём из САМОГО УЗЛА (node.getDataType()), а не из БД:
     *  - без запроса к БД на каждое обновление (десятки тегов × 1 Гц);
     *  - без NPE при отсутствующем теге;
     *  - DataType узла уже синхронизирован с тегом в create/ensure.
     */
    @EventListener
    public void onTagValueUpdated(com.opcproxy.tags.TagValueUpdatedEvent event) {
        if (namespace == null) return;                 // UA-сервер ещё не стартовал
        NodeId nodeId = tagIdToNodeIdMap.get(event.getTagId());
        if (nodeId == null) return;
        var node = (UaVariableNode) namespace.getNodeManager().getNode(nodeId).orElse(null);
        if (node == null) return;

        Instant now = Instant.now();
        DateTime source = event.getSourceTimestamp() != null
                ? new DateTime(event.getSourceTimestamp()) : new DateTime(now);
        node.setValue(new DataValue(
                new Variant(toUaValue(node.getDataType(), event.getValue())),
                statusCodeFor(event.getQuality()), source, new DateTime(now)));
    }

    private void applyRegistryValue(UaVariableNode node) {
        // ФИКС-2: тег не нужен — только NodeId узла (ищем id обратным lookup'ом
        // не требуется: значение берём из реестра по ключу узла)
        Long tagId = tagIdOf(node.getNodeId());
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

    /** "Tags/<id>" -> id (для applyRegistryValue; null для чужих NodeId). */
    private Long tagIdOf(NodeId nodeId) {
        Object ident = nodeId.getIdentifier();
        if (ident instanceof String s && s.startsWith("Tags/")) {
            try { return Long.parseLong(s.substring(5)); }
            catch (NumberFormatException ignore) { return null; }
        }
        return null;
    }

    private StatusCode statusCodeFor(String quality) {
        if (quality != null && quality.startsWith("Good")) return StatusCode.GOOD;
        if (quality != null && quality.startsWith("Uncertain")) return new StatusCode(STATUS_UNCERTAIN);
        return new StatusCode(STATUS_BAD);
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
        }
        return raw;
    }

    private NodeId getOpcUaDataType(String javaDataType) {
        if (javaDataType == null) return NodeIds.BaseDataType;
        return switch (javaDataType.toUpperCase(Locale.ROOT)) {
            case "BOOLEAN"  -> NodeIds.Boolean;
            case "BYTE"     -> NodeIds.Byte;
            case "SBYTE"    -> NodeIds.SByte;
            case "INT16"    -> NodeIds.Int16;
            case "UINT16"   -> NodeIds.UInt16;
            case "INT32"    -> NodeIds.Int32;
            case "UINT32"   -> NodeIds.UInt32;
            case "FLOAT"    -> NodeIds.Float;
            case "DOUBLE"   -> NodeIds.Double;
            case "STRING"   -> NodeIds.String;
            case "DATETIME" -> NodeIds.DateTime;
            default         -> NodeIds.BaseDataType;
        };
    }
}