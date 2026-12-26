package com.opcproxy.scada.model;

/**
 * Примитив мнемосхемы. GROUP_BOX — контейнер с заголовком.
 *
 * <p>LINE и ARC описываются габаритом (x, y, width, height), а не полем points:
 * это даёт им те же восемь хэндлов растягивания, что и у прямоугольника.
 * LINE — отрезок из левого верхнего в правый нижний угол габарита;
 * ARC — полуэллипс, выпуклый вверх, вписанный в габарит.
 */
public enum ShapeType {
    RECT, CIRCLE, ELLIPSE, POLYGON, POLYLINE, LINE, ARC, TEXT, GROUP_BOX
}