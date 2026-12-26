package com.opcproxy.scada.model;

/**
 * Примитив мнемосхемы. GROUP_BOX — отдельный тип (контейнер с заголовком),
 * а не флаг на RECT: меньше ветвлений в рендере и в инспекторе.
 */
public enum ShapeType {
    RECT, CIRCLE, ELLIPSE, POLYGON, POLYLINE, LINE, TEXT, GROUP_BOX
}