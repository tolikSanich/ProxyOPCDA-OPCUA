package com.opcproxy.persistence.enums;

/**
 * Тип узла иерархии предприятия (Asset Model, OPC UA Part 31).
 *
 * <p>Используется в UI (иконка/цвет узла) и в {@code AssetStatsService}
 * (например, {@link #CATEGORY} — узел-категория «Пожар»/«Ремонт»/«Имитация»).
 *
 * <p>Иерархия неограниченной глубины (self-reference через {@code parent_id}),
 * но типичная цепочка:
 * <pre>PLANT → UNIT → SUBUNIT* → CATEGORY*</pre>
 */
public enum HierarchyNodeType {

    /** Завод / предприятие (корень). */
    PLANT,

    /** Установка (цех, линия). */
    UNIT,

    /** Подустановка (агрегат, узел). Может быть несколько уровней. */
    SUBUNIT,

    /** Категория (пожар, ремонт, загазованность, неисправность...). Лист. */
    CATEGORY
}