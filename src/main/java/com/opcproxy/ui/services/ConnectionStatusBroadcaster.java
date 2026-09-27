package com.opcproxy.ui.services;

import com.opcproxy.opcda.async.ConnectionStateChangedEvent;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Мост Spring-события → Vaadin UI (исправление эскиза ТЗ §11.4.2):
 * @EventListener на Vaadin-View НЕ работает — view не Spring-бин.
 * View регистрирует колбэк в onAttach, снимает в onDetach; broadcaster —
 * синглтон, рассылает всем живым подписчикам.
 */
@Slf4j
@Service
public class ConnectionStatusBroadcaster {

    private final Map<UUID, Consumer<ConnectionStateChangedEvent>> listeners =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** @return Runnable отписки (вызвать в onDetach). */
    public Runnable subscribe(Consumer<ConnectionStateChangedEvent> listener) {
        UUID id = UUID.randomUUID();
        listeners.put(id, listener);
        return () -> listeners.remove(id);
    }

    @EventListener
    public void onStateChanged(ConnectionStateChangedEvent event) {
        listeners.forEach((id, l) -> {
            try {
                l.accept(event);
            } catch (Exception e) {
                // мёртвый/закрытый UI — тихо отписываем, чтобы не копить утечку
                log.debug("Broadcast listener {} failed: {}", id, e.getMessage());
                listeners.remove(id);
            }
        });
    }
}