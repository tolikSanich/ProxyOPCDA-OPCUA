package com.opcproxy.opcda.async;

/**
 * Событие изменения конфигурации тега (ТЗ §11.3.6).
 * Поллер слушает его и просыпается немедленно (parkNanos/unpark),
 * не дожидаясь окончания 1-секундного цикла.
 */
public record TagConfigChangedEvent(Long tagId, Long connectionId) {}