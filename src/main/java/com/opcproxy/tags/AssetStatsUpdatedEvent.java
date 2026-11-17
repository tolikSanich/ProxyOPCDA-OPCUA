package com.opcproxy.tags;

/** Событие обновления статистики по узлу иерархии. */
public record AssetStatsUpdatedEvent(Long nodeId, NodeStatsDto stats) {}