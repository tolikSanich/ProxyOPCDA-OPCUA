package com.opcproxy.ui.components;

import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.ui.live.TagLiveStateStore;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.details.Details;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.Icon;
import com.vaadin.flow.component.icon.VaadinIcon;

/**
 * Мелочи внешности, общие для «Структуры завода» и MasterDetail.
 *
 * <p>Держим в одном месте по двум причинам: (1) компактность достигается
 * переопределением Lumo-токенов в пределах одного экрана — раньше это было
 * копией метода {@code compact()} в двух классах; (2) имена CSS-классов должны
 * совпадать со styles.css, а два класса-источника неминуемо разъезжаются.
 */
public final class UiKit {

    private UiKit() {
    }

    /**
     * Компактный режим экрана: уменьшаем метрики Lumo локально, не трогая
     * остальное приложение. Токены задаются прямо на элементе, поэтому экран
     * компактен даже до подключения темы.
     */
    public static void compact(Component c) {
        c.getElement().getStyle()
                .set("--lumo-size-xs", "18px")
                .set("--lumo-size-s", "21px")
                .set("--lumo-size-m", "26px")
                .set("--lumo-size-l", "30px")
                .set("--lumo-font-size-xs", "11px")
                .set("--lumo-font-size-s", "12px")
                .set("--lumo-font-size-m", "13px")
                .set("--lumo-space-xs", "2px")
                .set("--lumo-space-s", "5px")
                .set("--lumo-space-m", "8px")
                .set("--lumo-border-radius-m", "6px");
    }

    /** Панель-карточка: тонкая рамка, свой заголовок, внутренний скролл. */
    public static void pane(Component c, String modifier) {
        c.getElement().getClassList().add("opc-pane");
        if (modifier != null && !modifier.isEmpty()) {
            c.getElement().getClassList().add("opc-pane--" + modifier);
        }
    }

    /** Кнопка-иконка тулбара (компактная, третичная, с подсказкой). */
    public static Button iconBtn(VaadinIcon icon, String tooltip, ButtonVariant... extra) {
        Button b = new Button(new Icon(icon));
        b.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        for (ButtonVariant v : extra) {
            if (v != null) {
                b.addThemeVariants(v);
            }
        }
        b.getElement().getStyle().set("width", "26px").set("min-width", "26px")
                .set("height", "24px").set("padding", "0");
        if (tooltip != null) {
            b.setTooltipText(tooltip);
        }
        return b;
    }

    /** Кнопка с текстом в тулбаре. */
    public static Button textBtn(String text, VaadinIcon icon, ButtonVariant... extra) {
        Button b = new Button(text, icon == null ? null : new Icon(icon));
        b.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        for (ButtonVariant v : extra) {
            if (v != null) {
                b.addThemeVariants(v);
            }
        }
        b.getElement().getStyle().set("height", "24px").set("font-size", "11px");
        return b;
    }

    /**
     * Секция карточки. {@code opened=false} для нижних секций — меньше узлов
     * при первом рендере и нет скачка вёрстки при выборе тега.
     */
    public static Details section(String title, Component body, boolean opened) {
        Span summary = new Span(title);
        summary.getElement().getClassList().add("opc-sec__t");
        Details d = new Details();
        d.setSummaryComponent(summary);
        d.setContent(body);
        d.setOpened(opened);
        d.getElement().getClassList().add("opc-sec");
        d.setWidthFull();
        return d;
    }

    /**
     * Часть имени строки грида (окрашивает строку целиком, а не каждую ячейку):
     * дешевле per-cell классов и уже стилизуется темой приложения.
     */
    public static String rowPart(TagLiveStateStore live, Tag t) {
        if (t != null && Boolean.FALSE.equals(t.getEnabled())) {
            return "row-off";
        }
        var s = live == null || t == null ? null : live.state(t.getId());
        if (s == null) {
            return null;
        }
        boolean alarm = s.alarmText() != null && !"норма".equals(s.alarmText());
        if (alarm) {
            return "row-alarm";
        }
        return switch (s.rank()) {
            case TagLiveStateStore.RANK_BAD -> "row-error";
            case TagLiveStateStore.RANK_UNCERTAIN -> "row-warning";
            default -> null;
        };
    }

    /** Подпись-«микроразметка» для заголовков колонок/секций. */
    public static Span micro(String text) {
        Span s = new Span(text);
        s.getElement().getClassList().add("opc-micro");
        return s;
    }
}
