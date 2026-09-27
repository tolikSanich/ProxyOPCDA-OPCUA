package com.opcproxy.opcua;

import com.opcproxy.opcda.OpcDaConnectionManager;
import com.opcproxy.opcda.async.ConnectionConfigChangedEvent;
import com.opcproxy.opcda.async.ConnectionStateChangedEvent;
import com.opcproxy.persistence.entity.OpcDaConnection;
import com.opcproxy.persistence.repository.OpcDaConnectionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.milo.opcua.sdk.core.Reference;
import org.eclipse.milo.opcua.sdk.server.nodes.UaFolderNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.types.builtin.*;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;


/**
 * Публикация статусов DA-подключений в OPC UA (ТЗ 4.2 §3.5/§5, И-13, Q-13).
 *
 *  NodeId = ns;"ServerStatus/" + connectionId (стабилен при переименовании),
 *  DisplayName = имя подключения (обновляется при CREATED-событиях).
 *  Значение (String): CONNECTED|CONNECTING|RECONNECTING|DISCONNECTED|FAILED|DISABLED
 *  (словарь шире enum — И-03). Качество: Good/Uncertain/Bad.
 *  Единственная точка обновления — события (никаких точечных вызовов из сервисов).
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ServerStatusOpcUaService {

    private final OpcDaConnectionRepository connectionRepository;
    // НОВОЕ поле (+ в @RequiredArgsConstructor-конструктор):
    private final OpcDaConnectionManager connectionManager;

    private final Map<Long, NodeId> statusNodeIds = new ConcurrentHashMap<>();
    private volatile CustomNamespace namespace;
    private volatile UaFolderNode statusFolder;

    /** Вызывается из AddressSpaceBuilder.buildAddressSpace() после Sources/. */
    public synchronized void init(CustomNamespace ns) {
        this.namespace = ns;
        buildStatusFolder();
    }

    private void buildStatusFolder() {
        NodeId folderId = new NodeId(namespace.getNamespaceIndex(), "ServerStatus");
        statusFolder = new UaFolderNode(
                namespace.getNodeContext(), folderId,
                new QualifiedName(namespace.getNamespaceIndex(), "ServerStatus"),
                LocalizedText.english("ServerStatus"));
        namespace.getNodeManager().addNode(statusFolder);
        statusFolder.addReference(new Reference(folderId, NodeIds.Organizes,
                NodeIds.ObjectsFolder.expanded(), false));
        connectionRepository.findAll().forEach(this::createStatusNode);
    }

    private void createStatusNode(OpcDaConnection c) {
        if (namespace == null) return;
        NodeId id = new NodeId(namespace.getNamespaceIndex(), "ServerStatus/" + c.getId());
        if (statusNodeIds.containsKey(c.getId()) || namespace.getNodeManager().getNode(id).isPresent()) {
            return;
        }
        UaVariableNode node = new UaVariableNode.UaVariableNodeBuilder(namespace.getNodeContext())
                .setNodeId(id)
                .setBrowseName(new QualifiedName(namespace.getNamespaceIndex(), c.getName()))
                .setDisplayName(LocalizedText.english(c.getName()))
                .setDataType(NodeIds.String)
                .setTypeDefinition(NodeIds.BaseDataVariableType)
                .build();
        // Фикс C-1: Description — был пустой ("", "")
        node.setDescription(LocalizedText.english(
                "Статус DA-подключения: CONNECTED|CONNECTING|RECONNECTING|DISCONNECTED|FAILED|DISABLED"));
        // Фикс C-2: MinimumSamplingInterval — было -1 (не задан); статус событийный,
        // разрешаем клиенту опрашивать хоть каждые 1000 мс
        node.setMinimumSamplingInterval(1000.0);
        namespace.getNodeManager().addNode(node);
        statusFolder.addOrganizes(node);
        statusNodeIds.put(c.getId(), id);
        // ФИКС: было зашито publish(c.getId(), "DISCONNECTED") — при живой связи
        // узел залипал в DISCONNECTED до следующего события (гл. причина дефекта)
        publish(c.getId(), currentStateOf(c));
        log.debug("ServerStatus node created for '{}' (id={}, state={})",
                c.getName(), c.getId(), currentStateOf(c));
    }

    /** Источник №1: события жизненного цикла (CONNECTED/CONNECTING/RECONNECTING/DISCONNECTED/FAILED). */
    @EventListener
    public void onStateChanged(ConnectionStateChangedEvent e) {
        publish(e.connectionId(), e.newState().name());
    }

    /** Источник №2: config-события — DISABLED (нет в enum), CREATED (+узел), DELETED (−узел). */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onConfigChanged(ConnectionConfigChangedEvent e) {
        switch (e.type()) {
            case DISABLED -> publish(e.connectionId(), "DISABLED");
            case ENABLED, CREATED -> {
                connectionRepository.findById(e.connectionId()).ifPresent(this::createStatusNode);
                publish(e.connectionId(), "CONNECTING");
            }
            case DELETED -> removeStatusNode(e.connectionId());
            default -> { }
        }
    }
    /** Фактическое состояние подключения на момент опроса.
     *  Гонка старта: события CONNECTED прилетают ДО init() UA-сервера и теряются,
     *  поэтому начальное значение берём не константой, а из менеджера (getReportedState
     *  агрегирует connected + backoff-реконнект — Этап 3-фикс B). */
    private String currentStateOf(com.opcproxy.persistence.entity.OpcDaConnection c) {
        if (!Boolean.TRUE.equals(c.getEnabled())) return "DISABLED";
        return connectionManager.getReportedState(c.getId()).name();
    }
    /** Прямой вызов (резерв для UI/REST). */
    public void publishStatus(Long connectionId, String statusText) { publish(connectionId, statusText); }

    private void publish(Long connectionId, String status) {
        NodeId id = statusNodeIds.get(connectionId);
        if (id == null || namespace == null) return;
        var node = (UaVariableNode) namespace.getNodeManager().getNode(id).orElse(null);
        if (node == null) return;
        StatusCode sc = switch (status) {
            case "CONNECTED" -> StatusCode.GOOD;
            case "CONNECTING", "RECONNECTING" -> new StatusCode(0x4000_0000L);
            default -> new StatusCode(0x8000_0000L);
        };
        node.setValue(new DataValue(new Variant(status), sc, new DateTime(Instant.now())));
    }

    private void removeStatusNode(Long connectionId) {
        NodeId id = statusNodeIds.remove(connectionId);
        if (id == null || namespace == null) return;
        var node = namespace.getNodeManager().getNode(id).orElse(null);
        if (node == null) return;
        UaFolderNode folder = statusFolder;
        if (folder != null) {
            folder.removeReference(new Reference(folder.getNodeId(), NodeIds.Organizes,
                    node.getNodeId().expanded(), true));
        }
        namespace.getNodeManager().removeNode(node);
        log.debug("ServerStatus node removed for connection {}", connectionId);
    }
}