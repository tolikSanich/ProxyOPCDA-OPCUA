package com.opcproxy.ui;

import com.vaadin.flow.component.UI;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * P2-11: реестр poll-подписчиков на UI. Баг: каждый view в onDetach делал
 * ui.setPollInterval(-1) — ПОСЛЕДНИЙ закрывшийся view гасил poll для тех,
 * кто ещё открыт (MasterDetail + Dashboard одновременно: уход с Dashboard
 * останавливал живые значения на MasterDetail).
 *
 * Контракт: acquire в onAttach, release в onDetach. Poll включается при
 * первом acquire и выключается только при обнулении счётчика. Vaadin
 * гарантирует DetachEvent при закрытии view/сессии — утечек нет: запись
 * удаляется из map при переходе счётчика в 0.
 */
public final class UiPollRegistry {

    private static final Map<UI, AtomicInteger> COUNTERS = new ConcurrentHashMap<>();

    private UiPollRegistry() {}

    /** Включить poll (если ещё не включён) и зарегистрировать подписчика. */
    public static void acquire(UI ui, int intervalMs) {
        if (ui == null) return;
        COUNTERS.computeIfAbsent(ui, k -> new AtomicInteger(0)).incrementAndGet();
        ui.setPollInterval(intervalMs);
    }

    /** Снять подписчика; poll гасим ТОЛЬКО когда подписчиков не осталось. */
    public static void release(UI ui) {
        if (ui == null) return;
        AtomicInteger c = COUNTERS.get(ui);
        if (c != null && c.decrementAndGet() <= 0) {
            COUNTERS.remove(ui);
            ui.setPollInterval(-1);
        }
    }
}