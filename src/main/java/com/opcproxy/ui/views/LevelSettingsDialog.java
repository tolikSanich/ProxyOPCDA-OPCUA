package com.opcproxy.ui.views;

import com.opcproxy.tags.TagAttributesConfig.LevelTuning;
import com.opcproxy.ui.components.NativeColorField;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.IntegerField;
import com.vaadin.flow.component.textfield.NumberField;

import java.util.function.Consumer;

/**
 * Диалог настройки уровня аларма (конфигурация диапазонов): уставка,
 * deadband по значению (ABSOLUTE / PERCENT_OF_EU_RANGE), задержки
 * активации/снятия и ЦВЕТ сработки уровня.
 * Поля deadband/задержек доступны только при включённой галочке.
 */
public class LevelSettingsDialog extends Dialog {

    public record Outcome(Double preset, LevelTuning tuning) {}

    private final NumberField presetField = new NumberField("Уставка");
    private final Checkbox deadbandCb = new Checkbox("Deadband значения (гистерезис)");
    private final NumberField deadbandField = new NumberField("Значение deadband");
    private final ComboBox<String> modeBox = new ComboBox<>("Режим deadband");
    private final Checkbox delaysCb = new Checkbox("Задержки");
    private final IntegerField activeDelayField = new IntegerField("Активация, с");
    private final IntegerField clearDelayField = new IntegerField("Снятие, с");
    private final NativeColorField colorField;

    public LevelSettingsDialog(String levelLabel, String defaultColorHex,
                               Double preset, LevelTuning tuning,
                               Consumer<Outcome> onOk) {
        setHeaderTitle("Настройка уровня: " + levelLabel);
        setWidth("440px");
        setCloseOnOutsideClick(false);

        LevelTuning t = tuning != null ? tuning : LevelTuning.DEFAULT;
        String initialColor = (t.color() != null && t.color().matches("#[0-9a-fA-F]{6}"))
                ? t.color() : defaultColorHex;
        colorField = new NativeColorField("Цвет сработки " + levelLabel, initialColor);

        Span dot = new Span();
        dot.getStyle().set("display", "inline-block").set("width", "12px").set("height", "12px")
                .set("border-radius", "50%").set("background", initialColor);

        presetField.setWidthFull();
        presetField.setValue(preset);
        deadbandField.setWidthFull();
        deadbandField.setMin(0);
        modeBox.setItems("ABSOLUTE", "PERCENT_OF_EU_RANGE");
        modeBox.setWidthFull();
        activeDelayField.setMin(0);
        activeDelayField.setWidthFull();
        clearDelayField.setMin(0);
        clearDelayField.setWidthFull();

        deadbandCb.setValue(Boolean.TRUE.equals(t.deadbandEnabled()));
        deadbandField.setValue(t.deadband());
        modeBox.setValue(t.mode());
        delaysCb.setValue(Boolean.TRUE.equals(t.delaysEnabled()));
        activeDelayField.setValue(t.activeDelayMs() != null ? t.activeDelayMs() / 1000 : 0);
        clearDelayField.setValue(t.clearDelayMs() != null ? t.clearDelayMs() / 1000 : 0);

        deadbandCb.addValueChangeListener(e -> updateEnabled());
        delaysCb.addValueChangeListener(e -> updateEnabled());
        updateEnabled();

        Button ok = new Button("Применить", e -> {
            if (Boolean.TRUE.equals(deadbandCb.getValue())
                    && (deadbandField.getValue() == null || deadbandField.getValue() < 0)) {
                Notification.show("Укажите значение deadband >= 0", 2500, Notification.Position.MIDDLE);
                return;
            }
            LevelTuning out = new LevelTuning(
                    deadbandCb.getValue(),
                    deadbandField.getValue(),
                    modeBox.getValue(),
                    delaysCb.getValue(),
                    activeDelayField.getValue() != null ? activeDelayField.getValue() * 1000 : 0,
                    clearDelayField.getValue() != null ? clearDelayField.getValue() * 1000 : 0,
                    colorField.getValue());
            onOk.accept(new Outcome(presetField.getValue(), out));
            close();
        });
        ok.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        Button cancel = new Button("Отмена", e -> close());
        cancel.addThemeVariants(ButtonVariant.LUMO_TERTIARY);

        VerticalLayout layout = new VerticalLayout(
                new HorizontalLayout(dot, new Span(levelLabel)),
                presetField, colorField, deadbandCb, deadbandField, modeBox,
                delaysCb, activeDelayField, clearDelayField);
        layout.setPadding(false);
        getFooter().add(cancel, ok);
        add(layout);
    }

    private void updateEnabled() {
        boolean db = Boolean.TRUE.equals(deadbandCb.getValue());
        deadbandField.setEnabled(db);
        modeBox.setEnabled(db);
        boolean dl = Boolean.TRUE.equals(delaysCb.getValue());
        activeDelayField.setEnabled(dl);
        clearDelayField.setEnabled(dl);
    }
}