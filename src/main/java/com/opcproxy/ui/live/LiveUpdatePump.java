package com.opcproxy.ui.live;

import com.vaadin.flow.component.UI;
import com.vaadin.flow.shared.Registration;
import com.vaadin.flow.shared.communication.PushMode;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Копнитель изменений в один пакет обновлений UI.
 *
 * <p>Тик ВСЕГДА вызывает onDrain: дифф дешёвый (TagLiveStateStore), а гейт
 * по dirty отсекал обновления значений — markDirty звался только на config-события.
 *
 * <p>ФИКС: снятие поллинга — {@code setPollInterval(-1)}, не {@code 0}.
 * Vaadin принимает положительный интервал либо -1; ноль бросает
 * IllegalArgumentException("must be positive"), причём из фонового потока
 * исключение вылетает уже внутри ui.access, мимо try/catch, и уходит клиенту
 * как «Uncaught (in promise)».
 */
@Slf4j
public final class LiveUpdatePump {

    /** Общий планировщик на все открытые UI: один daemon-поток. */
    private static final ScheduledExecutorService TIMER =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "opc-ui-pump");
                t.setDaemon(true);
                return t;
            });

    private final UI ui;
    private final Runnable onDrain;
    private final long coalesceMs;
    private final AtomicBoolean dirty = new AtomicBoolean();
    /** Проход в полёте: не копим задачи в очереди ui.access, если UI занят. */
    private final AtomicBoolean inFlight = new AtomicBoolean();

    @Getter
    private final boolean pushEnabled;

    private volatile ScheduledFuture<?> task;
    private volatile Registration pollReg;
    private volatile boolean detached;

    private LiveUpdatePump(UI ui, long coalesceMs, Runnable onDrain) {
        this.ui = ui;
        this.coalesceMs = Math.max(50, coalesceMs);
        this.onDrain = onDrain;
        this.pushEnabled = ui.getPushConfiguration().getPushMode() != PushMode.DISABLED;
    }

    public static LiveUpdatePump start(UI ui, long coalesceMs, Runnable onDrain) {
        LiveUpdatePump pump = new LiveUpdatePump(ui, coalesceMs, onDrain);
        pump.begin();
        return pump;
    }

    private void begin() {
        if (pushEnabled) {
            task = TIMER.scheduleWithFixedDelay(this::drainQuietly,
                    coalesceMs, coalesceMs, TimeUnit.MILLISECONDS);
        } else {
            int interval = (int) Math.max(500, coalesceMs * 2);
            ui.setPollInterval(interval);
            pollReg = ui.addPollListener(e -> drainQuietly());
            log.debug("LiveUpdatePump: push выключен, poll {} мс", interval);
        }
    }

    /** Немедленный прогон (config-события). Для значений не обязателен. */
    public void markDirty() {
        dirty.set(true);
    }

    public void drainNow() {
        drainQuietly();
    }

    private void drainQuietly() {
        if (detached) {
            return;
        }
        if (!ui.isAttached() || ui.isClosing()) {
            stop();
            return;
        }
        // ФИКС: scheduleWithFixedDelay не ждёт завершения ui.access. Если
        // onDrain тяжелее интервала, задачи копятся в очереди сессии и
        // выполняются лавиной при следующем захвате лока.
        if (!inFlight.compareAndSet(false, true)) {
            return;
        }
        try {
            ui.access(() -> {
                try {
                    if (!detached && ui.isAttached() && !ui.isClosing()) {
                        onDrain.run();
                    }
                } finally {
                    inFlight.set(false);
                }
            });
        } catch (Exception e) {
            inFlight.set(false);
            // UI отсоединён между проверкой и access — гасимся без шума
            stop();
        }
    }

    public void stop() {
        detached = true;
        ScheduledFuture<?> t = task;
        task = null;
        if (t != null) {
            t.cancel(false);
        }
        Registration r = pollReg;
        pollReg = null;
        if (r != null) {
            try {
                r.remove();
            } catch (Exception ignore) {
                // UI уже отсоединён — слушатель умрёт вместе с ним
            }
        }
        if (ui.isAttached() && !ui.isClosing()) {
            try {
                // ФИКС: -1 = выключить поллинг. 0 → IllegalArgumentException.
                ui.access(() -> ui.setPollInterval(-1));
            } catch (Exception ignore) {
                // UI закрыт между проверкой и access — не важно
            }
        }
    }
}