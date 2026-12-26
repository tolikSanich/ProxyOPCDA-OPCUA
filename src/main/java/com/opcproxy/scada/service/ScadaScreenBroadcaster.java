package com.opcproxy.scada.service;

import com.opcproxy.scada.event.ScadaScreenUpdatedEvent;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Мост Spring-события → Vaadin UI (паттерн TagConfigBroadcaster).
 *
 * <p>Vaadin-view не Spring-бин, поэтому {@code @EventListener} внутри
 * ScadaView не работает: подписка в onAttach, отписка в onDetach.
 *
 * <p>Мёртвый подписчик (закрытый UI) снимается при первой ошибке доставки —
 * утечка слушателей не копится.
 */
@Slf4j
@Service
public class ScadaScreenBroadcaster {

    private final Map<UUID, Consumer<ScadaScreenUpdatedEvent>> listeners =
            new ConcurrentHashMap<>();

    /**
     * Подписка экрана на изменения мнемосхем.
     *
     * @return Runnable отписки — вызвать в onDetach
     */
    public Runnable subscribe(Consumer<ScadaScreenUpdatedEvent> listener) {
        UUID id = UUID.randomUUID();
        listeners.put(id, listener);
        return () -> listeners.remove(id);
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onScreenUpdated(ScadaScreenUpdatedEvent event) {
        listeners.forEach((id, l) -> {
            try {
                l.accept(event);
            } catch (Exception e) {
                log.debug("SCADA broadcast {}: {}", id, e.getMessage());
                listeners.remove(id);
            }
        });
    }
}