package com.opcproxy.ui.components;

import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.combobox.ComboBoxVariant;
import com.vaadin.flow.component.combobox.MultiSelectComboBox;
import com.vaadin.flow.component.datepicker.DatePicker;
import com.vaadin.flow.component.datepicker.DatePickerVariant;
import com.vaadin.flow.component.datetimepicker.DateTimePicker;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.grid.GridVariant;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.*;
import com.vaadin.flow.component.timepicker.TimePicker;
import com.vaadin.flow.component.timepicker.TimePickerVariant;

/**
 * Централизованная фабрика UI-компонентов для соблюдения единого стиля (Lumo).
 */
public final class UiFormUtils {

    private UiFormUtils() {}

    // --- COMBOBOX ---

    public static <T> ComboBox<T> setupComboBox(ComboBox<T> comboBox, String label, String helperText) {
        comboBox.setLabel(label);
        comboBox.setWidthFull();
        if (helperText != null) comboBox.setHelperText(helperText);
        comboBox.setClearButtonVisible(true);
        comboBox.addThemeVariants(ComboBoxVariant.LUMO_SMALL);
        return comboBox;
    }

    public static <T> MultiSelectComboBox<T> setupMultiComboBox(MultiSelectComboBox<T> comboBox, String label, String helperText) {
        comboBox.setLabel(label);
        comboBox.setWidthFull();
        if (helperText != null) comboBox.setHelperText(helperText);
        comboBox.setClearButtonVisible(true);
        comboBox.setAutoExpand(MultiSelectComboBox.AutoExpandMode.BOTH);
//        comboBox.addThemeVariants(ComboBoxVariant.LUMO_SMALL);
        return comboBox;
    }

    // --- TEXT FIELDS ---

    public static TextField setupTextField(TextField textField, String label, String helperText, boolean isReadOnly) {
        textField.addThemeVariants(TextFieldVariant.LUMO_SMALL);
        textField.setLabel(label);
        if (helperText != null) textField.setHelperText(helperText);
        textField.setReadOnly(isReadOnly);
        textField.setWidthFull();
        textField.setClearButtonVisible(!isReadOnly);
        return textField;
    }

    public static TextArea setupTextArea(TextArea textArea, String label, String helperText, boolean isReadOnly) {
        textArea.addThemeVariants(TextAreaVariant.LUMO_SMALL);
        textArea.setLabel(label); // ФИКС: был баг с helperText
        if (helperText != null) textArea.setHelperText(helperText);
        textArea.setReadOnly(isReadOnly);
        textArea.setWidthFull();
        textArea.setClearButtonVisible(!isReadOnly);
        return textArea;
    }

    public static IntegerField setupIntegerField(IntegerField field, String label, String helperText, boolean isReadOnly) {
        field.addThemeVariants(TextFieldVariant.LUMO_SMALL);
        field.setStepButtonsVisible(true);
        field.setLabel(label); // ФИКС: был баг
        if (helperText != null) field.setHelperText(helperText);
        field.setReadOnly(isReadOnly);
        field.setWidthFull();
        field.setClearButtonVisible(!isReadOnly);
        return field;
    }

    public static NumberField setupNumberField(NumberField field, String label, String helperText, boolean isReadOnly) {
        field.addThemeVariants(TextFieldVariant.LUMO_SMALL);
        field.setStepButtonsVisible(true);
        field.setLabel(label); // ФИКС: был баг
        if (helperText != null) field.setHelperText(helperText);
        field.setReadOnly(isReadOnly);
        field.setWidthFull();
        field.setClearButtonVisible(!isReadOnly);
        return field;
    }

    // --- CHECKBOXES ---

    public static Checkbox setupCheckbox(Checkbox checkbox, String label, String helperText) {
        checkbox.setLabel(label); // ФИКС: был баг (перепутаны местами)
        if (helperText != null) checkbox.setHelperText(helperText);
        checkbox.setWidthFull();
        return checkbox;
    }

    // --- DATE / TIME PICKERS ---

    public static DateTimePicker setupDateTimePicker(DateTimePicker picker, String label, String helperText, boolean isReadOnly) {
        picker.setLabel(label);
        picker.setReadOnly(isReadOnly);
        if (helperText != null) picker.setHelperText(helperText);
        picker.setWidthFull();
        return picker;
    }

    public static DatePicker setupDatePicker(DatePicker picker, String label, String helperText, boolean isReadOnly) {
        picker.setLabel(label);
        picker.addThemeVariants(DatePickerVariant.LUMO_SMALL);
        picker.setReadOnly(isReadOnly);
        if (helperText != null) picker.setHelperText(helperText);
        picker.setWidthFull();
        return picker;
    }

    public static TimePicker setupTimePicker(TimePicker picker, String label, String helperText, boolean isReadOnly) {
        picker.setLabel(label);
        picker.addThemeVariants(TimePickerVariant.LUMO_SMALL);
        picker.setReadOnly(isReadOnly);
        if (helperText != null) picker.setHelperText(helperText);
        picker.setWidthFull();
        return picker;
    }

    // --- LAYOUTS ---

    /** Создает HorizontalLayout, который растягивает свои элементы равномерно. */
    public static HorizontalLayout setupHorizontalRow(com.vaadin.flow.component.Component... components) {
        HorizontalLayout row = new HorizontalLayout(components);
        row.setPadding(false);
        row.setSpacing(true);
        row.setWidthFull();
        row.setAlignItems(FlexComponent.Alignment.BASELINE);
        for (com.vaadin.flow.component.Component c : components) {
            row.setFlexGrow(1, c);
        }
        return row;
    }

    public static VerticalLayout setupVerticalLayout(VerticalLayout layout) {
        layout.setPadding(false);
        layout.setSpacing(true);
        layout.setWidthFull();
        return layout;
    }

    // --- GRID ---

    public static void setupGrid(Grid<?> grid) {
        grid.setWidthFull();
        // Не хардкодим 800px, чтобы грид тянулся в SplitLayout или на весь экран
        grid.setHeightFull();
        grid.addThemeVariants(GridVariant.LUMO_WRAP_CELL_CONTENT, GridVariant.LUMO_COMPACT);
        for (Grid.Column<?> column : grid.getColumns()) {
            column.setAutoWidth(true);
            column.setResizable(true);
            column.setSortable(true);
        }
    }

    // --- BUTTONS ---

    public static Button setupPrimaryButton(Button btn, String text) {
        btn.setText(text);
        btn.addThemeVariants(ButtonVariant.LUMO_PRIMARY, ButtonVariant.LUMO_SMALL);
        return btn;
    }

    public static Button setupTertiaryButton(Button btn, String text) {
        btn.setText(text);
        btn.addThemeVariants(ButtonVariant.LUMO_TERTIARY, ButtonVariant.LUMO_SMALL);
        return btn;
    }
}