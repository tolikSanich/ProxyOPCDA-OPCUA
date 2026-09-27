package com.opcproxy.opcda.async;

import com.opcproxy.opcda.ConnectionState;

/**
 * Событие изменения СОСТОЯНИЯ подключения (ТЗ §11.2.2).
 * Единственный источник — OpcDaClient (кроме ошибок connect из lifecycle).
 * Потребители: UI (broadcaster), ServerStatusOpcUaService (Этап 7).
 */
public record ConnectionStateChangedEvent(
        Long connectionId,
        String connectionName,
        ConnectionState oldState,
        ConnectionState newState,
        String errorMessage // null при успехе
) {}