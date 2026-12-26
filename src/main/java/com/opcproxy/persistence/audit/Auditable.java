package com.opcproxy.persistence.audit;

/**
 * Маркер аудируемых сущностей (ТЗ §5.10.5).
 *
 * <p>{@link #auditName()} — имя на момент операции (AU-02): переименование
 * или удаление сущности не меняет уже записанное имя в журнале. Дефолт null —
 * сущности без имени (SystemSetting и т.п.) его не несут.
 */
public interface Auditable {
    Long getId();

    /** Имя объекта для журнала; null — у сущности нет человекочитаемого имени. */
    default String auditName() { return null; }
}