package com.opcproxy.history;

import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Реестр historized‑узлов: связывает UA NodeId с tagId для HistoryRead. */
@Component
public class HistoryIndex {
    private final Map<NodeId, Long> byNode = new ConcurrentHashMap<>();

    public void register(NodeId nodeId, Long tagId) { byNode.put(nodeId, tagId); }
    public void unregister(NodeId nodeId) { byNode.remove(nodeId); }
    public Long tagId(NodeId nodeId) { return byNode.get(nodeId); }
}