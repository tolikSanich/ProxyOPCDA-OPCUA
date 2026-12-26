package com.opcproxy.persistence.audit;

/**
 * Событие аудита (ТЗ §5.10.5). Разрывает цикл Interceptor ↔ JPA Repository.
 *
 * <p>MINI-ТЗ §4.4: {@code correlationId} объединяет массовую операцию,
 * {@code source} — origin (UI/REST/IMPORT/SYSTEM), {@code entityName} — имя
 * объекта на момент действия.
 *
 * <p>Три конструктора:
 * <ul>
 *   <li>канонический (10 аргументов) — полный контроль, использует AuditInterceptor;</li>
 *   <li>8 аргументов — с явным correlationId; source и entityName разрешаются
 *       из AuditContext/сущности (ACK алармов, CSV-импорт);</li>
 *   <li>7 аргументов — совместимость со старыми вызовами (CertificateService).</li>
 * </ul>
 *
 * <p>Разрешение source происходит в потоке запроса (при создании события),
 * а не в async-flusher'е — там ThreadLocal уже пуст.
 */
public record AuditEvent(
        Long entityId,
        String entityType,
        String action,
        String oldValue,
        String newValue,
        String actor,
        Object entity,
        String correlationId,
        String source,
        String entityName
) {

    /**
     * С явным correlationId (массовая операция).
     * correlationId=null → берётся из AuditContext; source — из контекста запроса;
     * entityName — из Auditable.auditName(), если сущность передана.
     */
    public AuditEvent(Long entityId, String entityType, String action,
                      String oldValue, String newValue, String actor,
                      Object entity, String correlationId) {
        this(entityId, entityType, action, oldValue, newValue, actor, entity,
                correlationId != null ? correlationId : AuditContext.correlationId(),
                AuditContext.currentSource(),
                entity instanceof Auditable a ? a.auditName() : null);
    }

    /** Совместимость: старые 7-аргументные вызовы (без контекста операции). */
    public AuditEvent(Long entityId, String entityType, String action,
                      String oldValue, String newValue, String actor, Object entity) {
        this(entityId, entityType, action, oldValue, newValue, actor, entity, null);
    }
}