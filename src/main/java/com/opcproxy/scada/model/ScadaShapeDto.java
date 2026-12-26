package com.opcproxy.scada.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * Фигура мнемосхемы.
 *
 * <p>primaryTagId задаёт ОДНОЗНАЧНО, чьё значение показывается в live-подписи
 * и кто считается «осиротевшим» при удалении тега.
 *
 * <p>locked=true — фигура зафиксирована: без переноса и растягивания,
 * ПКМ предлагает «Редактировать». Свойства доступны всегда (как в Figma/Inkscape).
 *
 * <p>Позиция в экспликации = label, название = tooltip. В экспликацию попадают
 * фигуры с непустым label и «объёмным» типом (не TEXT/LINE/POLYLINE) —
 * отдельный флаг не нужен, дорог и подписей в ведомости быть не должно.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record ScadaShapeDto(
        String id,
        ShapeType type,
        double x,
        double y,
        double width,
        double height,
        String points,
        String label,
        String tooltip,
        boolean showLiveValue,
        Long primaryTagId,
        String defaultFill,
        String defaultStroke,
        double strokeWidth,
        int zIndex,
        String navigateToScreenCode,
        List<ShapeBindingRuleDto> rules,
        boolean locked
) {
    public ScadaShapeDto {
        if (type == null) type = ShapeType.RECT;
        if (rules == null) rules = List.of();
        if (defaultFill == null || defaultFill.isBlank()) defaultFill = "#B0BEC5";
        if (defaultStroke == null || defaultStroke.isBlank()) defaultStroke = "#37474F";
        if (strokeWidth <= 0) strokeWidth = 1.0;
    }

    /** Тег для live-подписи: явный primary, иначе первый привязанный (легаси). */
    public Long effectivePrimaryTagId() {
        if (primaryTagId != null) {
            return primaryTagId;
        }
        for (ShapeBindingRuleDto r : rules) {
            if (r.tagId() != null) {
                return r.tagId();
            }
        }
        return null;
    }

    /** Показывать позицию в экспликации объекта. */
    public boolean inExplication() {
        if (label == null || label.isBlank()) {
            return false;
        }
        return type != ShapeType.TEXT && type != ShapeType.LINE && type != ShapeType.POLYLINE;
    }

    /** Копия с новой геометрией (перенос/растягивание). */
    public ScadaShapeDto withBounds(double nx, double ny, double nw, double nh) {
        return new ScadaShapeDto(id, type, nx, ny, nw, nh, points, label, tooltip,
                showLiveValue, primaryTagId, defaultFill, defaultStroke, strokeWidth,
                zIndex, navigateToScreenCode, rules, locked);
    }

    /** Копия с новым признаком фиксации. */
    public ScadaShapeDto withLocked(boolean value) {
        return new ScadaShapeDto(id, type, x, y, width, height, points, label, tooltip,
                showLiveValue, primaryTagId, defaultFill, defaultStroke, strokeWidth,
                zIndex, navigateToScreenCode, rules, value);
    }

    /** Копия со сдвигом (перенос подложки вместе с фигурами). */
    public ScadaShapeDto shifted(double dx, double dy) {
        return withBounds(x + dx, y + dy, width, height);
    }
}