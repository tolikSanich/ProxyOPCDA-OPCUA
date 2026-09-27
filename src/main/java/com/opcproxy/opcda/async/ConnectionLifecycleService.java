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
 *  асинхронный координатор
 * Единственная точка, асинхронно реагирующая на изменение конфигурации
 * подключений (ТЗ §11.2.3).
 *
 * ВАЖНО (исправление эскиза ТЗ): @TransactionalEventListener(AFTER_COMMIT) вместо
 * @EventListener — событие публикуется ВНУТРИ транзакции save()/delete(), без
 * AFTER_COMMIT lifecycle прочитал бы устаревшие данные (для DELETED — живую запись).
 * fallbackExecution=true — событие работает и вне транзакции.
 * @Async НЕ нужен: слушатель лишь диспетчеризует в executor (быстро, <1 мс) —
 * двойная асинхронность эскиза ТЗ убрана.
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
            // UPDATED требует rebind: tryConnect() при живом клиенте — no-op,
            // поэтому сначала disconnect — подхватится НОВЫЙ host/CLSID/учётка.
            case CREATED, ENABLED   -> scheduleConnect(id, false);
            case UPDATED            -> scheduleConnect(id, true);
            case RECONNECT          -> scheduleConnect(id, true);
            case DISABLED, DELETED  -> scheduleDisconnect(id);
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
            // События CONNECTING/CONNECTED публикует сам OpcDaClient.
            // Здесь — только результат неудачи (для UI-уведомления).
            if (!ok) {
                eventPublisher.publishEvent(new ConnectionStateChangedEvent(
                        id, conn.getName(),
                        ConnectionState.CONNECTING, ConnectionState.DISCONNECTED,
                        "Не удалось подключиться к " + conn.getHost()));
            }
            return ok;
        });
    }

    private void scheduleDisconnect(Long id) {
        executor.submitBackground(id, "disconnect", () -> {
            connectionManager.disconnect(id);
            // DISCONNECTED публикует OpcDaClient (если клиент существовал).
            return null;
        });
    }
}