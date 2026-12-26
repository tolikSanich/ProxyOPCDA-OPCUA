package com.opcproxy.ui.views.scada;

import com.opcproxy.scada.model.ScadaScreen;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.Span;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.function.Consumer;

/**
 * Верхняя панель переходов между мнемосхемами — как ряд кнопок iFIX
 * («ОБЩАЯ», «ДКС УПГД», …, активная выделена). Плюс часы объекта.
 *
 * <p>Кнопки пересобираются только при смене списка экранов; активность
 * переключается стилем, без пересоздания компонентов.
 */
public class ScadaScreenNavBar extends Div {

    private static final DateTimeFormatter CLOCK =
            DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss");

    private final Div buttons = new Div();
    private final Span clock = new Span();
    private Consumer<String> onOpen = code -> { };
    private String active;

    public ScadaScreenNavBar() {
        getElement().getClassList().add("scada-navbar");
        setWidthFull();
        getStyle().set("display", "flex").set("align-items", "center")
                .set("gap", "6px").set("padding", "6px 10px").set("flex", "none")
                .set("flex-wrap", "wrap")
                .set("background", "linear-gradient(118deg,#0b2545,#13315c 45%,#1565c0 100%)");

        buttons.getStyle().set("display", "flex").set("gap", "4px")
                .set("flex", "1 1 auto").set("flex-wrap", "wrap");
        clock.getStyle().set("font", "700 13px var(--lumo-font-family-mono,monospace)")
                .set("color", "#e3f2fd").set("white-space", "nowrap")
                .set("padding", "2px 10px").set("border-radius", "6px")
                .set("background", "rgba(255,255,255,.14)");
        tick();
        add(buttons, clock);
    }

    public ScadaScreenNavBar onOpen(Consumer<String> c) {
        this.onOpen = c == null ? code -> { } : c;
        return this;
    }

    public void setScreens(List<ScadaScreen> screens, String activeCode) {
        this.active = activeCode;
        buttons.removeAll();
        for (ScadaScreen s : screens) {
            Button b = new Button(shortTitle(s), e -> onOpen.accept(s.getCode()));
            b.addThemeVariants(ButtonVariant.LUMO_SMALL);
            b.setTooltipText(s.getTitle() + " · " + s.getCode());
            b.getElement().setAttribute("data-code", s.getCode());
            buttons.add(b);
        }
        paintActive();
    }

    public void setActive(String code) {
        this.active = code;
        paintActive();
    }

    /** Часы объекта — вызываются из насоса раз в секунду. */
    public void tick() {
        clock.setText(CLOCK.format(LocalDateTime.now()));
    }

    private void paintActive() {
        buttons.getChildren().forEach(c -> {
            if (!(c instanceof Button b)) {
                return;
            }
            boolean on = b.getElement().getAttribute("data-code") != null
                    && b.getElement().getAttribute("data-code").equals(active);
            b.removeThemeVariants(ButtonVariant.LUMO_PRIMARY, ButtonVariant.LUMO_TERTIARY);
            b.addThemeVariants(on ? ButtonVariant.LUMO_PRIMARY : ButtonVariant.LUMO_TERTIARY);
            b.getElement().getStyle()
                    .set("color", on ? "#0b2545" : "#e8f1fb")
                    .set("background", on ? "#80d8ff" : "rgba(255,255,255,.10)")
                    .set("font-weight", "700")
                    .set("font-size", "11px");
        });
    }

    /** Кнопки должны быть короткими: длинное название — в подсказке. */
    private static String shortTitle(ScadaScreen s) {
        String t = s.getTitle() == null ? s.getCode() : s.getTitle();
        return t.length() <= 18 ? t : t.substring(0, 17) + "…";
    }
}