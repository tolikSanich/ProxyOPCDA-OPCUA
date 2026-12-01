package com.opcproxy.persistence.audit;
/**
 * Событие аудита для асинхронной обработки.
 * ТЗ §5.10.5: Разрывает циклическую зависимость между Hibernate Interceptor и JPA Repository.
 */
public record AuditEvent(Long entityId, String entityType, String action,
                         String oldValue, String newValue,
                         String actor,
                         Object entity,
                         String correlationId) {
    /** Совместимость: старые вызовы без correlationId. */
    public AuditEvent(Long entityId, String entityType, String action,
                      String oldValue, String newValue,
                      String actor, Object entity) {
        this(entityId, entityType, action, oldValue, newValue, actor, entity, null);
    }
}