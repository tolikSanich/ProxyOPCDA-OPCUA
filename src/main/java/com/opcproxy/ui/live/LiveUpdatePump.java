package com.opcproxy.ui.live;

import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.page.Push;
import com.vaadin.flow.shared.Registration;
import lombok.extern.slf4j.Slf4j;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Копнитель «что-то изменилось» в один пакет обновлений UI.
 *
 * <p>Заменяет связку {@code ui.setPollInterval(1000) + refreshAll()}. Разница:
 * <ul>
 *   <li>источник (DA-поток, Broadcaster) только выставляет флаг — это
 *       несколько наносекунд и ноль DOM-операций;</li>
 *   <li>раз в {@code coalesceMs} флаг проверяется и, если он был, выполняется
 *       один {@code ui.access(...)}: все диффы уходят одним сообщением;</li>
 *   <li>при включённом {@link Push} (Vaadin Push) клиент видит изменения
 *       сразу — perceived latency ~0, вместо ожидания очередного тика опроса;</li>
 *   <li>если пуш не включён, тот же {@code Runnable} вызывается из poll-тика
 *       (режим совместимости: экран работает и без vaadin-push).</li>
 * </ul>
 *
 * <p>Ничего не обновлять — тоже результат: если diff пуст, onDrain всё равно
 * вызывается дёшево (см. {@link TagLiveStateStore#refresh}), и в DOM не летит
 * ни одного изменения. Раньше {@code refreshAll()} каждый такт сбрасывал
 * скролл и пересоздавал ячейки — отсюда «подлагивание» таблицы.
 */
@Slf4j
public final class LiveUpdatePump {

    /** Общий планировщик на все открытые UI: 1 поток, daemon, 8-10 событий/с. */
    private static final ScheduledExecutorService TIMER =
            Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "opc-ui-pump");
                    t.setDaemon(true);
                    return t;
                }
            });

    private final UI ui;
    private final Runnable onDrain;
    private final long coalesceMs;
    private final AtomicBoolean dirty = new AtomicBoolean();
    private final boolean pushEnabled;

    private volatile ScheduledFuture<?> task;
    private Registration pollReg;
    private volatile boolean detached;

    private LiveUpdatePump(UI ui, long coalesceMs, Runnable onDrain) {
        this.ui = ui;
        this.coalesceMs = coalesceMs;
        this.onDrain = onDrain;
        this.pushEnabled = ui.getPushConfiguration().getPushMode()
                != com.vaadin.flow.component.page.PushMode.DISABLED;
    }

    /**
     * @param coalesceMs минимальный интервал между пакетами обновлений
     *                   (250 мс = 4 обновления в секунду при непрерывном потоке,
     *                   но единичное изменение уходит почти сразу)
     */
    public static LiveUpdatePump start(UI ui, long coalesceMs, Runnable onDrain) {
        LiveUpdatePump pump = new LiveUpdatePump(ui, coalesceMs, onDrain);
        pump.begin();
        return pump;
    }

    private void begin() {
        if (pushEnabled) {
            task = TIMER.scheduleWithFixedDelay(this::drainQuietly, coalesceMs,
                    coalesceMs, TimeUnit.MILLISECONDS);
        } else {
            // Фолбэк: доставка через poll, интервал тот же + запас на RTT.
            long interval = Math.max(500, coalesceMs * 2);
            ui.setPollInterval((int) interval);
            pollReg = ui.addPollListener(e -> {
                if (dirty.compareAndSet(true, false)) {
                    onDrain.run();
                }
            });
            log.debug("LiveUpdatePump: push выключен, работаем через poll {} мс. "
                    + "Добавьте @Push (и vaadin-push) для мгновенного отображения.", interval);
        }
    }

    /** Вызывается из любого потока (Broadcaster, DA, транзакционный listener). */
    public void markDirty() {
        dirty.set(true);
    }

    /** Немедленно протащить накопленное в UI — используется после действий пользователя. */
    public void drainNow() {
        if (dirty.compareAndSet(true, false)) {
            onDrain.run();
        }
    }

    private void drainQuietly() {
        if (detached || !dirty.get()) {
            return;
        }
        dirty.set(false);
        if (!ui.isAttached() || ui.getSession() == null) {
            detached = true;
            stop();
            return;
        }
        try {
            // access() потокобезопасен и при PushMode.AUTOMATIC сам отправляет
            // накопленные изменения клиенту (push в конце доступа).
            ui.access(() -> {
                if (!detached) {
                    onDrain.run();
                }
            });
        } catch (IllegalStateException e) {
            // UI отсоединён во время доступа (UIDetachedException — его подкласс)
            detached = true;
            stop();
        } catch (Exception e) {
            log.warn("LiveUpdatePump drain: {}", e.toString());
        }
    }

    public boolean isPushEnabled() {
        return pushEnabled;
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
            r.remove();
        }
        try {
            ui.setPollInterval(0);
        } catch (Exception ignore) {
            // UI уже отсоединён — не важно
        }
    }
}
