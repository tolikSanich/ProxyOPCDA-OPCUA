package com.opcproxy.ui.components;

import com.vaadin.flow.component.customfield.CustomField;
import com.vaadin.flow.dom.Element;

/**
 * Q7: нативный выбор цвета <input type="color"> (вариант B).
 * Значение — hex "#rrggbb", пишется в TagAttributesConfig.
 * Корпоративные дефолты — в TagAttributesConfig.DEFAULT_*_COLOR (Q8, одно место).
 */
public class NativeColorField extends CustomField<String> {

    private final Element input = new Element("input");

    public NativeColorField(String label, String defaultHex) {
        input.setAttribute("type", "color");
        input.getStyle()
                .set("width", "100%")
                .set("height", "var(--lumo-size-m)")
                .set("padding", "0")
                .set("border", "1px solid var(--lumo-contrast-30pct)")
                .set("border-radius", "var(--lumo-border-radius-m)")
                .set("background", "transparent")
                .set("cursor", "pointer");
        getElement().appendChild(input);
        setLabel(label);
        setWidthFull();
        // синхронизация value из браузера по событию change
        input.addPropertyChangeListener("value", "change", e -> updateValue());
        setValue(defaultHex);
    }

    @Override
    protected String generateModelValue() {
        String v = input.getProperty("value");
        return v != null ? v.toLowerCase() : null;
    }

    @Override
    protected void setPresentationValue(String value) {
        input.setProperty("value", value != null ? value : "#000000");
    }
}