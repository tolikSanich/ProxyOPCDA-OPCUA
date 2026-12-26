package com.opcproxy.ui.views.scada;

import com.opcproxy.ui.components.NativeColorField;
import com.vaadin.flow.component.ClickEvent;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.customfield.CustomField;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.VaadinIcon;

/**
 * Палитра фигуры: 16 стандартных промышленных цветов (классический набор
 * VGA/iFIX) одной строкой-сеткой + отдельный произвольный выбор.
 *
 * <p>Стандартные цвета закрывают легенду iFIX без раздумий: пожар — красный,
 * газ-1 — жёлтый, автоматика — синий, ремонт — малиновый, норма — зелёный.
 * Произвольный hex нужен для корпоративных палитр и открывается по кнопке,
 * чтобы не занимать место в компактной форме.
 *
 * <p>Значение "none" (без заливки/рамки) поддержано отдельной кнопкой:
 * для LINE/ARC заливка не имеет смысла, а валидатор экрана её допускает.
 */
public class ScadaColorField extends CustomField<String> {

    /** Классические 16 цветов: тёмная и светлая половины каждой пары. */
    private static final String[] STANDARD = {
            "#000000", "#808080", "#C0C0C0", "#FFFFFF",
            "#800000", "#FF0000", "#808000", "#FFFF00",
            "#008000", "#00FF00", "#008080", "#00FFFF",
            "#000080", "#0000FF", "#800080", "#FF00FF"
    };


    private static final String[] NAMES = {
            "Чёрный", "Серый", "Светло-серый", "Белый",
            "Тёмно-красный", "Красный (авария)", "Оливковый", "Жёлтый (предупреждение)",
            "Тёмно-зелёный", "Зелёный (норма)", "Тёмно-бирюзовый", "Бирюзовый",
            "Тёмно-синий", "Синий (автоматика)", "Пурпурный", "Малиновый (ремонт)"
    };

    private final Div swatches = new Div();
    private final NativeColorField custom;
    private final Button customToggle = new Button(VaadinIcon.PALETTE.create());
    private final Button noneBtn = new Button("∅", (ClickEvent<Button> e) -> pick("none"));
    private final Span preview = new Span();
    private String current;
    private boolean guard;

    public ScadaColorField(String label, String initial) {
        this.current = normalize(initial);
        this.custom = new NativeColorField("Свой цвет",
                isHex(this.current) ? this.current : "#00A000");

        setLabel(label);
        setWidthFull();
        getElement().getStyle().set("padding-top", "0");

        swatches.getStyle()
                .set("display", "grid")
                .set("grid-template-columns", "repeat(8, 1fr)")
                .set("gap", "3px")
                .set("flex", "1 1 auto")
                .set("min-width", "0");
        for (int i = 0; i < STANDARD.length; i++) {
            swatches.add(swatch(STANDARD[i], NAMES[i]));
        }

        preview.getStyle()
                .set("width", "22px").set("height", "22px").set("flex", "none")
                .set("border-radius", "5px")
                .set("border", "1px solid var(--lumo-contrast-30pct)");

        customToggle.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        customToggle.setTooltipText("Произвольный цвет (пипетка / hex)");
        customToggle.addClickListener(e -> {
            boolean show = !custom.isVisible();
            custom.setVisible(show);
            customToggle.removeThemeVariants(ButtonVariant.LUMO_PRIMARY);
            if (show) {
                customToggle.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
            }
        });

        noneBtn.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        noneBtn.setTooltipText("Без заливки / без рамки (none)");
        noneBtn.getStyle().set("font-weight", "700").set("min-width", "30px");

        custom.setWidthFull();
        custom.setVisible(false);
        custom.addValueChangeListener(e -> {
            if (!guard && e.getValue() != null) {
                pick(e.getValue());
            }
        });

        Div row = new Div(preview, swatches, customToggle, noneBtn);
        row.getStyle().set("display", "flex").set("align-items", "center")
                .set("gap", "6px").set("width", "100%");

        Div box = new Div(row, custom);
        box.getStyle().set("display", "flex").set("flex-direction", "column")
                .set("gap", "4px").set("width", "100%");
        add(box);
        paint();
    }

    private Button swatch(String hex, String name) {
        Button b = new Button();
        b.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        b.setTooltipText(name + " · " + hex);
        b.getElement().setAttribute("aria-label", name);
        b.getStyle()
                .set("background", hex)
                .set("min-width", "0").set("width", "100%")
                .set("height", "20px").set("padding", "0")
                .set("border", "1px solid var(--lumo-contrast-30pct)")
                .set("border-radius", "4px");
        b.addClickListener(e -> pick(hex));
        return b;
    }

    private void pick(String hex) {
        current = normalize(hex);
        guard = true;
        try {
            if (isHex(current)) {
                custom.setValue(current);
            }
        } finally {
            guard = false;
        }
        paint();
        setModelValue(current, true);
    }

    private void paint() {
        boolean none = "none".equals(current);
        preview.getStyle().set("background", none
                ? "repeating-linear-gradient(45deg,#eceff1 0 4px,#b0bec5 4px 8px)"
                : current);
        preview.getElement().setAttribute("title", none ? "без заливки" : current);
        noneBtn.removeThemeVariants(ButtonVariant.LUMO_PRIMARY);
        if (none) {
            noneBtn.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        }
    }

    @Override
    protected String generateModelValue() {
        return current;
    }

    @Override
    protected void setPresentationValue(String value) {
        current = normalize(value);
        guard = true;
        try {
            if (isHex(current)) {
                custom.setValue(current);
            }
        } finally {
            guard = false;
        }
        paint();
    }

    private static String normalize(String v) {
        if (v == null || v.isBlank()) {
            return "#000000";
        }
        String t = v.trim();
        return "none".equalsIgnoreCase(t) ? "none" : t.toLowerCase();
    }

    private static boolean isHex(String v) {
        return v != null && v.matches("#[0-9a-fA-F]{6}");
    }
}