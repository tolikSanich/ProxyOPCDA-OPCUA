package com.opcproxy.ui.components;

import com.opcproxy.ui.live.TagLiveStateStore;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.Span;

import java.util.function.LongFunction;

/**
 * Диалог тренда тега поверх кольцевого буфера {@link TagLiveStateStore}.
 *
 * <p>Ключевое отличие от истории из БД: данные уже в памяти процесса, поэтому
 * диалог открывается и переключает диапазоны без запроса — 0 сетевых
 * round-trip и 0 ожидания. Для ретроспективы за сутки остаётся штатный
 * {@code HistoryChartDialog} (он ходит в tag_history / UA HistoryRead).
 *
 * <p>Сервер отдаёт только строку SVG (~1 мс), поэтому «задержки при открытии»
 * у этого диалога нет вообще, даже на медленном канале.
 */
public final class TrendDialog extends Dialog {

    private static final long[] WINDOWS = {60_000L, 5 * 60_000L, 15 * 60_000L, 0L};
    private static final String[] WINDOW_LABELS = {"1 мин", "5 мин", "15 мин", "всё"};

    private final TrendChart chart = new TrendChart();
    private final LongFunction<TagLiveStateStore.Trend> loader;
    private final Button[] rangeBtns = new Button[WINDOWS.length];
    private final Span head = new Span();
    private final Span stats = new Span();
    private int window = 1;

    /**
     * @param title  заголовок (имя тега)
     * @param unit   единицы для подписей оси Y (может быть "")
     * @param loader функция, отдающая тренд за выбранное окно (мс; 0 = всё)
     */
    public TrendDialog(String title, String unit,
                       LongFunction<TagLiveStateStore.Trend> loader) {
        this.head.setText(title == null ? "Тренд" : title);
        this.loader = loader;
        chart.setUnit(unit);

        getElement().getStyle().set("width", "min(720px, 94vw)");
        head.getElement().getStyle()
                .set("font-weight", "600")
                .set("font-size", "14px")
                .set("letter-spacing", "-0.01em");
        getHeader().add(head);

        Div toolbar = new Div();
        toolbar.getStyle()
                .set("display", "flex")
                .set("gap", "4px")
                .set("align-items", "center")
                .set("flex-wrap", "wrap")
                .set("margin-bottom", "6px");
        for (int i = 0; i < WINDOWS.length; i++) {
            final int idx = i;
            Button b = new Button(WINDOW_LABELS[i], e -> {
                window = idx;
                styleRanges();
                refresh();
            });
            b.addThemeVariants(ButtonVariant.LUMO_TERTIARY_INLINE, ButtonVariant.LUMO_SMALL);
            b.getElement().getStyle().set("font-size", "11px");
            toolbar.add(b);
            rangeBtns[i] = b;
        }
        Span hint = new Span("живой буфер · без запроса к БД");
        hint.getElement().getStyle()
                .set("margin-left", "auto")
                .set("font-size", "10px")
                .set("color", "var(--lumo-tertiary-text-color)");
        toolbar.add(hint);

        Div body = new Div();
        body.getStyle().set("min-width", "0");
        body.add(chart);
        add(toolbar, body);

        stats.getElement().getStyle()
                .set("font-size", "11px")
                .set("color", "var(--lumo-secondary-text-color)");
        getFooter().add(stats);
        Button close = new Button("Закрыть", e -> close());
        close.addThemeVariants(ButtonVariant.LUMO_SMALL);
        close.getElement().getStyle().set("margin-left", "auto");
        getFooter().add(close);

        setResizable(true);
        styleRanges();
        refresh();
    }

    /** Дополнительная кнопка в подвале: например «История за сутки (БД)». */
    public TrendDialog addFooterAction(Component c) {
        getFooter().add(c);
        return this;
    }

    /** Перечитать буфер и перерисовать график. Вызывается и из pump-тика. */
    public void refresh() {
        if (loader == null) {
            return;
        }
        TagLiveStateStore.Trend t = loader.apply(WINDOWS[window]);
        if (t == null || t.isEmpty()) {
            chart.setData(new long[0], new double[0]);
            stats.setText("мало данных: накопится за несколько секунд опроса");
            return;
        }
        chart.setData(t.timeMs(), t.values());
        stats.setText(chart.summaryText() + "  ·  точек " + t.values().length);
    }

    public TrendChart chart() {
        return chart;
    }

    private void styleRanges() {
        for (int i = 0; i < rangeBtns.length; i++) {
            Button b = rangeBtns[i];
            if (b == null) {
                continue;
            }
            boolean active = i == window;
            b.getElement().getStyle()
                    .set("border", active ? "1px solid var(--lumo-primary-color-50pct)"
                            : "1px solid var(--lumo-contrast-20pct)")
                    .set("background", active ? "var(--lumo-primary-color-10pct)" : "transparent")
                    .set("color", active ? "var(--lumo-primary-text-color)"
                            : "var(--lumo-secondary-text-color)")
                    .set("border-radius", "999px")
                    .set("padding", "1px 9px");
        }
    }
}
