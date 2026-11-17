package com.opcproxy.tags;

/**
 * Снимок статистики по одному узлу иерархии.
 */
public record NodeStatsDto(
        int totalTags,
        int goodTags,
        int badTags,
        int activeAlarms
) {
    public static final NodeStatsDto EMPTY = new NodeStatsDto(0, 0, 0, 0);
}