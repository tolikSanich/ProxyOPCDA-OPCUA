package com.opcproxy.ui.services;

import com.opcproxy.opcda.async.TagConfigChangedEvent;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.concurrent.ConcurrentHashMap;

/**
 * S-6: мост TagConfigChangedEvent(AFTER_COMMIT) -> Vaadin UI.
 * View по событию лишь СТАВИТ ФЛАГ; фактическая перезагрузка снапшота из БД
 * происходит в очередном poll-тике (не чаще 1 раза/с) — естественный debounce
 * для массовых операций (автоимпорт 7000 тегов = 1 перезагрузка, не 7000).
 */
@Slf4j
@Service
public class TagConfigBroadcaster {

    private final Map<UUID, Consumer<TagConfigChangedEvent>> listeners = new ConcurrentHashMap<>();

    /** @return Runnable отписки (вызвать в onDetach). */
    public Runnable subscribe(Consumer<TagConfigChangedEvent> listener) {
        UUID id = UUID.randomUUID();
        listeners.put(id, listener);
        return () -> listeners.remove(id);
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onTagConfigChanged(TagConfigChangedEvent event) {
        listeners.forEach((id, l) -> {
            try {
                l.accept(event);
            } catch (Exception e) {
                log.debug("TagConfig listener {} failed: {}", id, e.getMessage());
                listeners.remove(id);
            }
        });
    }
}