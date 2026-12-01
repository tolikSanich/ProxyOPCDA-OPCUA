package com.opcproxy.ui.components;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.HasStyle;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.dom.Element;

/**
 * Компактная «ключ — значение» сетка для карточки тега.
 *
 * <p>Заменяет набор {@code FormLayout.addFormItem(new Span(...), "Ключ")}: та
 * конструкция создаёт на каждое поле по три серверных компонента (FormLayout,
 * Label, Span) и держит их в state tree. Для карточки из 25 полей это ~75
 * узлов, пересоздаваемых при каждом выборе строки — отсюда «задержка» при
 * клике по таблице. Здесь текстовые строки — это вообще не компоненты
 * (сырые DOM-узлы), поэтому карточка открывается мгновенно.
 *
 * <p>Внешний вид задаётся классами {@code opc-kv*} из styles.css, но сетка
 * читается и без файла темы: порядок колонок держится на inline-стилях.
 */
public final class KvGrid extends Div implements HasStyle {

    /** Ключи выровнены в узкую колонку — так карточка занимает вдвое меньше места. */
    private static final String ROW_STYLE =
            "display:grid;grid-template-columns:minmax(90px,38%) 1fr;gap:2px 10px;"
                    + "align-items:baseline;padding:1px 0;min-width:0";

    public KvGrid() {
        getElement().setAttribute("class", "opc-kv");
        getElement().getStyle().set("min-width", "0");
    }

    /** Текстовая строка: два DOM-узла, ноль серверных компонентов. */
    public KvGrid row(String key, String value) {
        return row(key, value, false);
    }

    /** Моноширинное числовое/техническое значение (ID, NodeId, ItemID, период). */
    public KvGrid monoRow(String key, String value) {
        return row(key, value, true);
    }

    private KvGrid row(String key, String rawValue, boolean mono) {
        String value = shorten(rawValue);
        Element r = new Element("div");
        r.setAttribute("class", "opc-kv__r");
        r.setAttribute("style", ROW_STYLE);
        Element k = new Element("div");
        k.setAttribute("class", "opc-kv__k");
        k.setText(key == null ? "" : key);
        Element v = new Element("div");
        boolean empty = value == null || value.isEmpty() || "—".equals(value);
        v.setAttribute("class", "opc-kv__v" + (empty ? " opc-kv__v--muted" : "")
                + (mono ? " opc-kv__v--mono" : ""));
        v.setText(empty ? "—" : value);
        if (value != null && !value.isEmpty()) {
            v.setAttribute("title", value);
        }
        r.appendChild(k);
        r.appendChild(v);
        getElement().appendChild(r);
        return this;
    }

    /**
     * Строка, где значение — компонент (пилюля качества, спарклайн, кнопка).
     * Только для них мы платим серверными компонентами; их в карточке единицы.
     */
    public KvGrid row(String key, Component value) {
        Div r = new Div();
        r.getElement().setAttribute("class", "opc-kv__r");
        r.getElement().setAttribute("style", ROW_STYLE);
        Div k = new Div();
        k.getElement().setAttribute("class", "opc-kv__k");
        k.setText(key == null ? "" : key);
        Div v = new Div();
        v.getElement().setAttribute("class", "opc-kv__v");
        v.getElement().getStyle().set("min-width", "0");
        v.add(value);
        r.add(k, v);
        add(r);
        return this;
    }

    /** Разделитель групп (в плотной карточке заменяет заголовок подсекции). */
    public KvGrid divider() {
        Element d = new Element("div");
        d.setAttribute("class", "opc-kv__sep");
        d.setAttribute("style", "height:1px;background:var(--lumo-contrast-10pct);"
                + "margin:6px 0 -2px");
        getElement().appendChild(d);
        return this;
    }

    public KvGrid clearRows() {
        getElement().removeAllChildren();
        return this;
    }

    /** Обновить значение существующей строки на месте (для живых полей карточки). */
    public void update(int rowIndex, String value) {
        if (rowIndex < 0 || rowIndex >= getElement().getChildCount()) {
            return;
        }
        Element r = getElement().getChild(rowIndex);
        if (r.getChildCount() < 2) {
            return;
        }
        String v = shorten(value);
        Element cell = r.getChild(1);
        cell.setText(v == null || v.isEmpty() ? "—" : v);
        cell.setAttribute("title", v == null ? "" : v);
    }

    public int rowCount() {
        return getElement().getChildCount();
    }

    private static String shorten(String s) {
        if (s == null) {
            return null;
        }
        String t = s.trim();
        return t.length() > 240 ? t.substring(0, 240) + "…" : t;
    }
}
