package com.opcproxy.scada.model;

/**
 * Вычисленное состояние фигуры — то, что уходит в клиент дельтой.
 *
 * <p>soundPriority передаётся для прозрачности/отладки; итоговый звук
 * считает СЕРВЕР по всем фигурам экрана и кладёт в payload.sound —
 * иначе «тихая» дельта глушила бы сирену другой аварийной фигуры.
 *
 * <p>orphan=true: привязка не найдена. Звук подавлен, liveText="нет данных",
 * клиент рисует серую штриховку. Причина — в orphanReason.
 */
public record ShapeVisualState(
        String id,
        String fillColor,
        boolean fillBlink,
        String fillAltColor,
        String strokeColor,
        boolean strokeBlink,
        String strokeAltColor,
        String liveText,
        boolean orphan,
        String orphanReason,
        SoundType activeSound,
        int soundPriority
) {
    /** Значение soundPriority, когда звука нет. */
    public static final int NO_SOUND_PRIORITY = Integer.MAX_VALUE;
}