package com.opcproxy.tags.chain;

/**
 * Маркер-интерфейс (порт {@code org.openscada.da.server.common.HiveServiceRegistry}).
 *
 * <p>В нашей архитектуре сервис-реестр <b>не используется</b>: persistence
 * chain-binders не нужна (см. план — binders живут в памяти, настройки
 * сохраняются через {@code Tag.attributes} JSON на Этапе 9).
 *
 * <p>Интерфейс оставлен как тип параметра конструктора
 * {@link BaseChainItemCommon} — для совместимости с
 * {@code LevelAlarmChainItem(HiveServiceRegistry)} из Этапа 8.
 * Передаём {@code null} → {@link BaseChainItemCommon#isPersistent()} = false.
 */
public interface HiveServiceRegistry {
}