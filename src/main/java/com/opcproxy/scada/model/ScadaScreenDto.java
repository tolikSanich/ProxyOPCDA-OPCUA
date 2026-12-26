package com.opcproxy.scada.model;

import java.util.List;

/** Экран целиком: то, что клиент получает один раз при загрузке. */
public record ScadaScreenDto(
        Long id,
        String code,
        String title,
        int sortOrder,
        int width,
        int height,
        String backgroundColor,
        String backgroundImage,
        long version,
        List<ScadaShapeDto> shapes,
        double backgroundX,
        double backgroundY,
        boolean backgroundLocked
) {
    public ScadaScreenDto {
        if (shapes == null) shapes = List.of();
        if (backgroundColor == null || backgroundColor.isBlank()) backgroundColor = "#C0C0C0";
        if (width <= 0) width = 1920;
        if (height <= 0) height = 1080;
    }

    /** Копия с другим набором фигур. */
    public ScadaScreenDto withShapes(List<ScadaShapeDto> s) {
        return new ScadaScreenDto(id, code, title, sortOrder, width, height,
                backgroundColor, backgroundImage, version, s,
                backgroundX, backgroundY, backgroundLocked);
    }

    /** Копия с другим цветом фона. */
    public ScadaScreenDto withBackgroundColor(String color) {
        return new ScadaScreenDto(id, code, title, sortOrder, width, height,
                color, backgroundImage, version, shapes,
                backgroundX, backgroundY, backgroundLocked);
    }

    /** Копия с другой подложкой (имя файла или null). */
    public ScadaScreenDto withBackgroundImage(String name) {
        return new ScadaScreenDto(id, code, title, sortOrder, width, height,
                backgroundColor, name, version, shapes,
                name == null ? 0 : backgroundX, name == null ? 0 : backgroundY,
                backgroundLocked);
    }

    /** Копия с новым признаком фиксации подложки. */
    public ScadaScreenDto withBackgroundLocked(boolean value) {
        return new ScadaScreenDto(id, code, title, sortOrder, width, height,
                backgroundColor, backgroundImage, version, shapes,
                backgroundX, backgroundY, value);
    }

    /**
     * Перенос подложки ВМЕСТЕ со всеми фигурами на один dx/dy —
     * «прикреплённые элементы» едут вместе с чертежом.
     */
    public ScadaScreenDto shifted(double dx, double dy) {
        List<ScadaShapeDto> moved = shapes.stream().map(s -> s.shifted(dx, dy)).toList();
        return new ScadaScreenDto(id, code, title, sortOrder, width, height,
                backgroundColor, backgroundImage, version, moved,
                backgroundX + dx, backgroundY + dy, backgroundLocked);
    }
}