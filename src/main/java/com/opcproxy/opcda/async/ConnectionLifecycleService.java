package com.opcproxy.opcda.async;

import com.opcproxy.opcda.ConnectionState;
import com.opcproxy.opcda.OpcDaConnectionManager;
import com.opcproxy.persistence.repository.OpcDaConnectionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Асинхронный координатор (ТЗ §11.2.3): единственная точка, реагирующая на
 * изменение КОНФИГУРАЦИИ подключений. AFTER_COMMIT — данные уже в БД.
 *
 * РЕСТАВРАЦИЯ после битого мержа: сюда попал метод delete() с несуществующими
 * полями BindingRepository/tagService (не компилировалось). Удаление подключения
 * живёт в ConnectionService.delete — D1-фикс (каскад тегов) применён ТАМ (Fix 3).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ConnectionLifecycleService {

    private final OpcDaConnectionManager connectionManager;
    private final OpcDaConnectionRepository connectionRepository;
    private final OpcDaExecutorService executor;
    private final ApplicationEventPublisher eventPublisher;

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onConfigChanged(ConnectionConfigChangedEvent event) {
        Long id = event.connectionId();
        log.info("Lifecycle: {} для подключения {}", event.type(), id);
        switch (event.type()) {
            // UPDATED требует rebind: tryConnect() при живом клиенте — no-op
            case CREATED, ENABLED -> {
                // Явное включение пользователем = намерение подключиться.
                // Force Disconnect — отдельный флаг и переживает enabled:
                // без сброса ENABLED уходил в tryConnect и молча отменялся
                // ("forceDisconnected active (pre-lock)"), UI не показывал причины.
                if (connectionManager.isForceDisconnected(id)) {
                    log.info("Lifecycle: подключение {} включено — снимаю Force Disconnect", id);
                    connectionManager.toggleForceDisconnect(id);
                }
                scheduleConnect(id, false);
            }
            case UPDATED, RECONNECT -> scheduleConnect(id, true);
            case DISABLED, DELETED -> scheduleDisconnect(id);
        }
    }

    private void scheduleConnect(Long id, boolean forceRebind) {
        executor.submitExclusive(id, forceRebind ? "reconnect" : "connect", () -> {
            var conn = connectionRepository.findById(id).orElse(null);
            if (conn == null) return false;
            if (!Boolean.TRUE.equals(conn.getEnabled())) return false;
            if (forceRebind) {
                connectionManager.disconnect(id);   // сброс старой сессии/подписки
            }
            boolean ok = connectionManager.tryConnect(conn);
            if (!ok) {
                // T-17: честный RECONNECTING (не затирает событие из tryConnect)
                eventPublisher.publishEvent(new ConnectionStateChangedEvent(
                        id, conn.getName(),
                        ConnectionState.CONNECTING, ConnectionState.RECONNECTING,
                        "Не удалось подключиться к " + conn.getHost()
                                + " — повтор по расписанию (backoff)"));
            }
            return ok;
        });
    }

    private void scheduleDisconnect(Long id) {
        executor.submitBackground(id, "disconnect", () -> {
            connectionManager.disconnect(id);
            return null;
        });
    }
}