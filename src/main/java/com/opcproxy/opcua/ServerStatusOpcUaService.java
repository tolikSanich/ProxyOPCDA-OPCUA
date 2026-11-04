package com.opcproxy.opcua;

import com.opcproxy.opcda.ConnectionState;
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
 * Публикация статусов DA-подключений в OPC UA (ТЗ 4.2 §3.5/§5, И-13; T-16/T-17).
 *
 * РЕСТАВРАЦИЯ после битого мержа: в класс попали фрагменты MqttPublisherService
 * (TagConf/tagConfigs/onTagValueUpdated — см. Fix 8) и OpcUaServerManager
 * (started/doStart) — код не компилировался. Восстановлена консолидированная
 * версия: Fix D (гейт DISABLED) + Fix F (дедуп + INFO-лог для отчёта приёмки)
 * + D3 (очистка дедупа при удалении узла).
 *
 *  NodeId = ns;"ServerStatus/" + connectionId (стабилен), DisplayName = имя.
 *  Значение (String): CONNECTED|CONNECTING|RECONNECTING|DISCONNECTED|FAILED|DISABLED.
 *  Конфигурационная воля (enabled=false в БД) главнее транспортных событий.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ServerStatusOpcUaService {

    private final OpcDaConnectionRepository connectionRepository;
    private final OpcDaConnectionManager connectionManager;

    private final Map<Long, NodeId> statusNodeIds = new ConcurrentHashMap<>();
    /** Fix F: последний опубликованный статус (дедуп: DISABLED приходит дважды — config + гейт). */
    private final Map<Long, String> lastPublished = new ConcurrentHashMap<>();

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
        node.setDescription(LocalizedText.english(
                "Статус DA-подключения: CONNECTED|CONNECTING|RECONNECTING|DISCONNECTED|FAILED|DISABLED"));
        node.setMinimumSamplingInterval(1000.0);
        namespace.getNodeManager().addNode(node);
        statusFolder.addOrganizes(node);
        statusNodeIds.put(c.getId(), id);
        // Начальное значение — фактическое состояние менеджера (не константа)
        publish(c.getId(), currentStateOf(c));
        log.debug("ServerStatus node created for '{}' (id={}, state={})",
                c.getName(), c.getId(), currentStateOf(c));
    }

    /**
     * Источник №1: события жизненного цикла.
     * Д-1 (лог 07.10 22:16:24→22:17:28): события CONNECTING/DISCONNECTED/RECONNECTING
     * от КАЖДОЙ неудачной backoff-попытки затирали FAILED — UA-узел флапал, а UI
     * (getReportedState) честно держал FAILED. Теперь: пока порог N не снят реальным
     * успехом, любые «деградационные» события публикуются как FAILED. CONNECTED
     * проходит всегда (успех снимает счётчик => isFailed уже false).
     * Fix D (DISABLED-гейт) сохранён без изменений.
     */
    @EventListener
    public void onStateChanged(ConnectionStateChangedEvent e) {
        if (isDisabledByConfig(e.connectionId())) {
            publish(e.connectionId(), "DISABLED");
            return;
        }
        String state = e.newState().name();
        if (!"CONNECTED".equals(state) && connectionManager.isFailed(e.connectionId())) {
            state = "FAILED";        // P-F: FAILED не затирается флапом попыток
        }
        publish(e.connectionId(), state);
    }

    /** Источник №2: config-события — DISABLED/создание/удаление узлов. */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onConfigChanged(ConnectionConfigChangedEvent e) {
        switch (e.type()) {
            case DISABLED -> publish(e.connectionId(), "DISABLED");
            case ENABLED, CREATED -> {
                connectionRepository.findById(e.connectionId()).ifPresent(this::createStatusNode);
                publish(e.connectionId(), "CONNECTING");
            }
            case DELETED -> removeStatusNode(e.connectionId());
            default -> { }   // UPDATED/RECONNECT — состояние скажут события подключения
        }
    }

    /** Fix D: истина — БД (config-слушатели работают после коммита). */
    private boolean isDisabledByConfig(Long id) {
        return connectionRepository.findById(id)
                .map(c -> !Boolean.TRUE.equals(c.getEnabled()))
                .orElse(true);
    }

    private String currentStateOf(OpcDaConnection c) {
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
        // Fix F: дедуп подряд идущих одинаковых статусов
        if (status.equals(lastPublished.get(connectionId))) return;
        lastPublished.put(connectionId, status);
        StatusCode sc = switch (status) {
            case "CONNECTED" -> StatusCode.GOOD;
            case "CONNECTING", "RECONNECTING" -> new StatusCode(0x4000_0000L);
            default -> new StatusCode(0x8000_0000L);
        };
        node.setValue(new DataValue(new Variant(status), sc, new DateTime(Instant.now())));
        // Доказательство T-16/T-17 прямо в логе — артефакт отчёта приёмки (§9)
        if ("CONNECTED".equals(status) || "FAILED".equals(status) || "DISABLED".equals(status)) {
            log.info("OPC UA ServerStatus[{}] = {}", connectionId, status);
        } else {
            log.debug("OPC UA ServerStatus[{}] = {}", connectionId, status);
        }
    }

    private void removeStatusNode(Long connectionId) {
        NodeId id = statusNodeIds.remove(connectionId);
        // D3: без очистки дедуп заглушит начальное значение ПЕРЕСОЗДАННОГО узла
        // (удалили id=5 -> создали новый id=5 -> publish(DISCONNECTED) был бы пропущен)
        lastPublished.remove(connectionId);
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