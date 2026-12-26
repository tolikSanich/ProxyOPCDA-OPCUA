package com.opcproxy.ui.views.scada;

import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.Span;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Легенда индикации. Категории приходят ИЗ ДАННЫХ (HierarchyNodeType.CATEGORY),
 * а не из фиксированного enum: новая категория не требует правки кода.
 *
 * <p>Палитра по умолчанию — ISA-101/EEMUA 191: приглушённый фон, насыщенный
 * цвет только для отклонений. Legacy-цвета iFIX доступны в инспекторе фигуры.
 */
public class ScadaLegendPanel extends Div {

    private static final Map<String, String> CATEGORY_COLORS = new LinkedHashMap<>();

    static {
        CATEGORY_COLORS.put("fire", "#e53935");
        CATEGORY_COLORS.put("gas_2", "#e53935");
        CATEGORY_COLORS.put("gas_1", "#fdd835");
        CATEGORY_COLORS.put("fault", "#fb8c00");
        CATEGORY_COLORS.put("repair", "#8e24aa");
        CATEGORY_COLORS.put("auto_off", "#1e88e5");
    }

    public ScadaLegendPanel() {
        getStyle().set("position", "absolute").set("top", "10px").set("right", "10px")
                .set("z-index", "20").set("padding", "10px 12px")
                .set("border-radius", "10px").set("background", "rgba(21,27,34,.94)")
                .set("border", "1px solid #2b3540").set("min-width", "210px")
                .set("box-shadow", "0 10px 26px rgba(0,0,0,.4)");
        setVisible(false);
    }

    /** Пересборка по фактическим категориям структуры + активным из них. */
    public void rebuild(Collection<String> known, Collection<String> active) {
        removeAll();
        Span title = new Span("ЛЕГЕНДА");
        title.getStyle().set("font", "700 11px var(--lumo-font-family)")
                .set("color", "#eceff1").set("letter-spacing", ".6px")
                .set("display", "block").set("margin-bottom", "6px");
        add(title);

        row("#43a047", "Норма", false, false);
        row("#fdd835", "Предупреждение (H / L)", false, false);
        row("#e53935", "Авария (HH / LL)", true, true);
        row("#8e24aa", "Потеря качества", false, false);
        row("#1e88e5", "Автоматика отключена", true, false);
        row("#cfd8dc", "Нет данных / привязка не найдена", false, true);

        if (known != null && !known.isEmpty()) {
            Span cap = new Span("Категории объекта");
            cap.getStyle().set("font", "700 10px var(--lumo-font-family)")
                    .set("color", "#90a4ae").set("display", "block")
                    .set("margin", "8px 0 4px");
            add(cap);
            for (String code : known) {
                boolean on = active != null && active.contains(code);
                row(CATEGORY_COLORS.getOrDefault(code, "#78909c"),
                        code + (on ? " · АКТИВНА" : ""), on, false);
            }
        }
    }

    private void row(String color, String label, boolean blink, boolean hatch) {
        Span box = new Span();
        box.getStyle().set("display", "inline-block").set("width", "14px")
                .set("height", "14px").set("border-radius", "3px")
                .set("background", hatch
                        ? "repeating-linear-gradient(45deg,#cfd8dc 0 3px,#78909c 3px 6px)"
                        : color)
                .set("border", blink ? "1px dashed #fff" : "1px solid #37474f")
                .set("flex", "0 0 auto");
        Span text = new Span(label);
        text.getStyle().set("font-size", "11px").set("color", "#cfd8dc");
        Div r = new Div(box, text);
        r.getStyle().set("display", "flex").set("align-items", "center")
                .set("gap", "8px").set("padding", "2px 0");
        add(r);
    }
}