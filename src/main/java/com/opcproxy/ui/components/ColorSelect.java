package com.opcproxy.ui.components;

import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.data.renderer.ComponentRenderer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Выбор цвета аларма (мини-ТЗ п.2). Палитра промышленных цветов (ISA-101/EEMUA 191):
 * значение — hex-строка, пишется в TagAttributesConfig. Превью выбранного цвета —
 * слева в поле; в выпадающем списке — цветная точка + название.
 *
 * <p>Произвольный hex (из CSV/старых конфигов) не теряется: select() добавляет
 * его в список как есть.
 */
public class ColorSelect extends ComboBox<String> {

    private static final Map<String, String> PALETTE = new LinkedHashMap<>();
    static {
        PALETTE.put("#b71c1c", "Критический (тёмно-красный)");
        PALETTE.put("#e53935", "Красный (авария)");
        PALETTE.put("#fb8c00", "Оранжевый");
        PALETTE.put("#fdd835", "Жёлтый (предупреждение)");
        PALETTE.put("#43a047", "Зелёный (норма)");
        PALETTE.put("#00897b", "Бирюзовый");
        PALETTE.put("#1e88e5", "Синий (нижняя авария)");
        PALETTE.put("#0d47a1", "Тёмно-синий");
        PALETTE.put("#8e24aa", "Фиолетовый");
        PALETTE.put("#757575", "Серый (нейтральный)");
    }

    private final Span preview = new Span();

    public ColorSelect(String label) {
        setLabel(label);
        setItems(new ArrayList<>(PALETTE.keySet()));
        setItemLabelGenerator(hex -> PALETTE.getOrDefault(hex, hex));
        setRenderer(new ComponentRenderer<>(hex -> {
            HorizontalLayout row = new HorizontalLayout(dot(hex, 12),
                    new Span(PALETTE.getOrDefault(hex, hex)));
            row.setPadding(false);
            row.setSpacing(true);
            row.setAlignItems(FlexComponent.Alignment.CENTER);
            return row;
        }));
        setClearButtonVisible(true);
        setWidthFull();
        preview.getStyle()
                .set("width", "12px").set("height", "12px")
                .set("border-radius", "50%").set("display", "inline-block")
                .set("border", "1px solid var(--lumo-contrast-30pct)")
                .set("background", "transparent");
        setPrefixComponent(preview);
        addValueChangeListener(e ->
                preview.getStyle().set("background", e.getValue() != null ? e.getValue() : "transparent"));
    }

    /** Безопасная установка значения: неизвестный hex добавляется в список. */
    public void select(String hex) {
        if (hex == null || hex.isBlank()) { clear(); return; }
        String v = hex.toLowerCase();
        if (!PALETTE.containsKey(v)) {
            List<String> items = new ArrayList<>(PALETTE.keySet());
            items.add(v);
            setItems(items);
        }
        setValue(v);
    }

    private static Span dot(String hex, int size) {
        Span s = new Span();
        s.getStyle().set("background", hex)
                .set("width", size + "px").set("height", size + "px")
                .set("border-radius", "50%").set("display", "inline-block")
                .set("flex-shrink", "0");
        return s;
    }
}