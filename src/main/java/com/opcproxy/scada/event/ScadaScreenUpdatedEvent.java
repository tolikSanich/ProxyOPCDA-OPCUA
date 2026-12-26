package com.opcproxy.scada.event;

/**
 * Мнемосхема изменена/удалена. Публикуется в транзакции,
 * потребители — AFTER_COMMIT (fallbackExecution=true).
 *
 * @param code    код экрана
 * @param deleted true — экран удалён
 * @param version версия ПОСЛЕ коммита
 */
public record ScadaScreenUpdatedEvent(String code, boolean deleted, long version) {
}