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
        double backgroundScale,
        boolean backgroundLocked
) {
    public ScadaScreenDto {
        if (shapes == null) shapes = List.of();
        if (backgroundColor == null || backgroundColor.isBlank()) backgroundColor = "#C0C0C0";
        if (width <= 0) width = 1920;
        if (height <= 0) height = 1080;
        if (backgroundScale <= 0) backgroundScale = 1;
    }

    public ScadaScreenDto withShapes(List<ScadaShapeDto> s) {
        return new ScadaScreenDto(id, code, title, sortOrder, width, height,
                backgroundColor, backgroundImage, version, s,
                backgroundX, backgroundY, backgroundScale, backgroundLocked);
    }

    public ScadaScreenDto withBackgroundColor(String color) {
        return new ScadaScreenDto(id, code, title, sortOrder, width, height,
                color, backgroundImage, version, shapes,
                backgroundX, backgroundY, backgroundScale, backgroundLocked);
    }

    /** Новая подложка: смена файла сбрасывает трансформацию. */
    public ScadaScreenDto withBackgroundImage(String name) {
        boolean reset = name == null || !name.equals(backgroundImage);
        return new ScadaScreenDto(id, code, title, sortOrder, width, height,
                backgroundColor, name, version, shapes,
                reset ? 0 : backgroundX, reset ? 0 : backgroundY,
                reset ? 1 : backgroundScale, backgroundLocked);
    }

    public ScadaScreenDto withBackgroundLocked(boolean value) {
        return new ScadaScreenDto(id, code, title, sortOrder, width, height,
                backgroundColor, backgroundImage, version, shapes,
                backgroundX, backgroundY, backgroundScale, value);
    }

    public ScadaScreenDto withBackgroundScale(double scale) {
        return new ScadaScreenDto(id, code, title, sortOrder, width, height,
                backgroundColor, backgroundImage, version, shapes,
                backgroundX, backgroundY, Math.max(0.2, Math.min(6, scale)), backgroundLocked);
    }

    /**
     * Перенос подложки вместе с ПРИВЯЗАННЫМИ к ней фигурами.
     *
     * <p>«Фиксировать» = привязать объект к подложке/контейнеру: только
     * locked-фигуры едут за чертежом. Незакреплённые остаются на рабочих
     * координатах — их положение относительно экрана не меняется.
     */
    public ScadaScreenDto shifted(double dx, double dy) {
        List<ScadaShapeDto> moved = shapes.stream()
                .map(s -> s.locked() ? s.shifted(dx, dy) : s)
                .toList();
        return new ScadaScreenDto(id, code, title, sortOrder, width, height,
                backgroundColor, backgroundImage, version, moved,
                backgroundX + dx, backgroundY + dy, backgroundScale, backgroundLocked);
    }
}