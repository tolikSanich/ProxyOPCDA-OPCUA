package com.opcproxy.persistence.audit;
/**
 * Поточный контекст текущей бизнес-операции.
 *
 * <p>Используется для связывания нескольких строк аудита в одну логическую
 * операцию (массовый импорт, массовое перемещение тегов). Interceptor читает
 * {@link #current()} при каждом onPersist/onFlushDirty/onRemove и записывает
 * correlationId в {@code audit_log.details} как JSON.
 *
 * <p>ThreadLocal — потому что Hibernate-Interceptor вызывается в том же потоке,
 * что и сервисная транзакция. Для ВТ-операций (импорт в фоне) контекст
 * устанавливается в начале задачи и снимается в finally.
 */
public final class AuditContext {
    private static final ThreadLocal<String> CORRELATION = new ThreadLocal<>();
    private AuditContext() {}
    public static void set(String correlationId) { CORRELATION.set(correlationId); }
    public static String current() { return CORRELATION.get(); }
    public static void clear() { CORRELATION.remove(); }
}