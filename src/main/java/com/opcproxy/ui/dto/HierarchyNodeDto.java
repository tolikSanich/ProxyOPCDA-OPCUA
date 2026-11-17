package com.opcproxy.ui.dto;

import com.opcproxy.persistence.entity.HierarchyNode;
import com.opcproxy.persistence.enums.HierarchyNodeType;

public record HierarchyNodeDto(
        Long id,
        Long parentId,
        String name,
        String node,       // P0-21: техническое имя для MQTT-топика
        String description,
        HierarchyNodeType nodeType,
        Integer sortOrder,
        String path,       // "Завод 1 / Установка А / Пожар" (по name)
        String pathByNode  // "plant1/unitA/fire" (по node) — для mqttTopicOverride
) {
    public static HierarchyNodeDto of(HierarchyNode n, String path, String pathByNode) {
        return new HierarchyNodeDto(
                n.getId(),
                n.getParent() != null ? n.getParent().getId() : null,
                n.getName(),
                n.getNode(),
                n.getDescription(),
                n.getNodeType(),
                n.getSortOrder(),
                path,
                pathByNode
        );
    }
}