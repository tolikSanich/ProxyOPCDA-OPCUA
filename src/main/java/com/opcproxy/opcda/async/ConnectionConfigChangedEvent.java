package com.opcproxy.opcda.async;

/**
 * Событие изменения КОНФИГУРАЦИИ подключения (ТЗ §11.2.2).
 * Публикуется синхронно в транзакции, обрабатывается AFTER_COMMIT —
 * lifecycle-сервис видит уже закоммиченные данные.
 */
public record ConnectionConfigChangedEvent(
        Long connectionId,
        ChangeType type,
        boolean enabled
) {

    /** RECONNECT — добавлен к ТЗ: существующий tryConnect() при живом клиенте — no-op,
     *  честный reconnect требует принудительного disconnect+connect. */
    public enum ChangeType { CREATED, UPDATED, DELETED, ENABLED, DISABLED, RECONNECT }
}