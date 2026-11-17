package com.opcproxy.opcua;

import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.tags.TagAttributesConfig;
import com.opcproxy.tags.TagValueUpdatedEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.conditions.ExclusiveLimitAlarm;
import org.eclipse.milo.opcua.sdk.server.nodes.UaObjectNode;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Service
@RequiredArgsConstructor
public class AlarmConditionService {

    // Кеш: tagId -> объект аларма
    private final Map<Long, ExclusiveLimitAlarm> activeAlarms = new ConcurrentHashMap<>();

    /**
     * Вызывается при старте AddressSpaceBuilder для каждого тега с уставками.
     */
    // Возвращаемый тип меняем на NodeId
    public NodeId createAlarmForTag(OpcUaServer server, CustomNamespace namespace, Tag tag, UaObjectNode parentFolder) throws UaException {
        TagAttributesConfig cfg = TagAttributesConfig.parse(tag.getAttributes());
        // Мастер-галочка выключена → UA-аларм не создаём
        if (!cfg.effectiveAlarmEnabled()) return null;
        if (cfg.highPreset() == null && cfg.lowPreset() == null) return null;
        this.conditionManager = server.getConditionManager();
        NodeId tagNodeId = new NodeId(namespace.getNamespaceIndex(), "Tags/" + tag.getId());
        NodeId alarmNodeId = new NodeId(namespace.getNamespaceIndex(), "Alarms/" + tag.getId());
        ExclusiveLimitAlarm alarm = ExclusiveLimitAlarm.create(
                namespace.getNodeContext(),
                builder -> builder
                        .nodeId(alarmNodeId)
                        .browseName(new QualifiedName(namespace.getNamespaceIndex(), tag.getName() + "_Alarm"))
                        .conditionSource(parentFolder)
                        .inputNode(tagNodeId)
                        .highLimit(cfg.highPreset() != null ? cfg.highPreset() : Double.MAX_VALUE)
                        .lowLimit(cfg.lowPreset() != null ? cfg.lowPreset() : -Double.MAX_VALUE)
        );
        conditionManager.register(alarm);
        activeAlarms.put(tag.getId(), alarm);
        log.info("Alarm created for tag '{}' (High: {}, Low: {})", tag.getName(), cfg.highPreset(), cfg.lowPreset());
        return alarmNodeId;
    }
    /**
     * Удалить аларм тега (вызывается из AddressSpaceBuilder.removeTagNode / syncAll).
     * Milo 1.2.0-RC1: ConditionManager.unregister(Condition) — публичный API.
     */
    public void removeAlarm(Long tagId) {
        ExclusiveLimitAlarm alarm = activeAlarms.remove(tagId);
        if (alarm == null) return;
        try {
            // ConditionManager доступен через server (передаётся в createAlarmForTag)
            // У нас нет ссылки на server — храним её при первом создании.
            if (conditionManager != null) {
                conditionManager.unregister(alarm);
            }
        } catch (Exception e) {
            log.debug("removeAlarm({}): {}", tagId, e.getMessage());
        }
    }

    // + поле + инициализация в createAlarmForTag:
    private volatile org.eclipse.milo.opcua.sdk.server.conditions.ConditionManager conditionManager;
    // в createAlarmForTag: this.conditionManager = server.getConditionManager();
    @EventListener
    public void onTagValueUpdated(TagValueUpdatedEvent event) {
        ExclusiveLimitAlarm alarm = activeAlarms.get(event.getTagId());
        if (alarm == null) return;

        Object val = event.getValue();
        if (val instanceof Number num) {
            alarm.evaluate(num.doubleValue());
        }
    }
}