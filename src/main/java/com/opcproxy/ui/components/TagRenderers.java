package com.opcproxy.ui.components;

import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.ui.live.TagLiveStateStore;
import com.vaadin.flow.data.renderer.LitRenderer;

/**
 * Рендереры «горячих» ячеек таблицы тегов.
 *
 * <p>Главная причина подлагивания прежней версии — {@code addComponentColumn}
 * для значения, качества и статуса: на каждую видимую строку создавался
 * серверный {@code Span} (а для статуса ещё и {@code HorizontalLayout} с
 * иконками), и всё это пересоздавалось при каждой перерисовке. На 138 строках
 * это сотни StateNode и несколько килобайт JSON на каждый такт.
 *
 * <p>{@link LitRenderer} рисует ячейку шаблоном на клиенте: серверу нужно
 * отправить только значения свойств (строки/числа), DOM строится в браузере.
 * Перерисовка одной строки = {@code dataProvider.refreshItem(tag)} = 1 запись
 * в diff-протоколе вместо создания/уничтожения компонентов.
 *
 * <p>Стиль — inline, а не классами: {@code <td>} живёт в shadow DOM грида, и
 * достать до него из глобального styles.css можно только через {@code ::part},
 * что для колонок неудобно. Inline-стили в шаблоне работают всегда и не
 * зависят от того, подключена ли тема.
 */
public final class TagRenderers {

    /** 1×1 прозрачный GIF — чтобы <img> не показывал «битую картинку». */
    private static final String BLANK =
            "data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7";

    private static final String VALUE_TEMPLATE = """
            <div style="display:flex;align-items:center;gap:6px;min-width:0" title="${item.tip}">
              <span style="font:600 12px/16px var(--lumo-font-family);color:${item.qc};\\
            font-variant-numeric:tabular-nums;white-space:nowrap;overflow:hidden;\\
            text-overflow:ellipsis">${item.v}</span>
              <img src="${item.sp}" alt="" style="width:58px;height:16px;flex:none;opacity:.8">
            </div>""";

    private static final String QUALITY_TEMPLATE = """
            <span title="${item.tip}" style="display:inline-block;max-width:100%;\\
            overflow:hidden;text-overflow:ellipsis;padding:0 7px;border-radius:999px;\\
            font:700 10px/17px var(--lumo-font-family);letter-spacing:.02em;\\
            background:${item.qbg};color:${item.qfg}">${item.q}</span>""";

    private static final String MARKS_TEMPLATE = """
            <div style="display:flex;gap:3px;align-items:center;flex-wrap:nowrap;overflow:hidden">
              <span style="font:700 9px/13px var(--lumo-font-family);letter-spacing:.04em;\\
            color:var(--lumo-tertiary-text-color)">${item.m}</span>
              <span style="display:${item.ad};font:700 9px/13px var(--lumo-font-family);\\
            padding:0 4px;border-radius:3px;background:${item.ac};color:#fff">${item.a}</span>
            </div>""";

    private TagRenderers() {
    }

    /** Значение + спарклайн; цвет значения повторяет качество. */
    public static LitRenderer<Tag> value(TagLiveStateStore live) {
        return LitRenderer.<Tag>of(VALUE_TEMPLATE)
                .withProperty("v", t -> text(live, t, "—"))
                .withProperty("qc", t -> color(live, t))
                .withProperty("sp", t -> spark(live, t))
                .withProperty("tip", t -> tip(live, t));
    }

    /** Пилюля качества (Good / Uncertain / Bad / Нет данных). */
    public static LitRenderer<Tag> quality(TagLiveStateStore live) {
        return LitRenderer.<Tag>of(QUALITY_TEMPLATE)
                .withProperty("q", t -> quality(live, t))
                .withProperty("qbg", t -> bg(live, t))
                .withProperty("qfg", t -> color(live, t))
                .withProperty("tip", t -> tip(live, t));
    }

    /** Метки состояния (SIM/DEF) и активный порог аларма. */
    public static LitRenderer<Tag> marks(TagLiveStateStore live) {
        return LitRenderer.<Tag>of(MARKS_TEMPLATE)
                .withProperty("m", t -> marks(live, t))
                .withProperty("a", t -> alarmText(live, t))
                .withProperty("ac", t -> alarmColor(live, t))
                .withProperty("ad", t -> alarmText(live, t) == null ? "none" : "inline-block");
    }

    /** Текст «Обновлено HH:mm:ss» — обычная колонка, отдельный рендерер не нужен. */
    public static String ts(TagLiveStateStore live, Tag t) {
        var s = live.state(t == null ? null : t.getId());
        return s == null ? "—" : s.ts();
    }

    // ------------------------------------------------------------------

    private static TagLiveStateStore.State st(TagLiveStateStore live, Tag t) {
        return live.state(t == null ? null : t.getId());
    }

    private static String text(TagLiveStateStore live, Tag t, String fallback) {
        var s = st(live, t);
        return s == null ? fallback : s.value();
    }

    private static String quality(TagLiveStateStore live, Tag t) {
        var s = st(live, t);
        return s == null ? "Нет данных" : s.quality();
    }

    private static String color(TagLiveStateStore live, Tag t) {
        var s = st(live, t);
        return s == null ? TagLiveStateStore.MUTED_COLOR : s.qualityFg();
    }

    private static String bg(TagLiveStateStore live, Tag t) {
        var s = st(live, t);
        return s == null ? "var(--lumo-contrast-10pct)" : s.qualityBg();
    }

    private static String marks(TagLiveStateStore live, Tag t) {
        var s = st(live, t);
        return s == null || s.marks() == null ? "" : s.marks();
    }

    private static String alarmText(TagLiveStateStore live, Tag t) {
        var s = st(live, t);
        if (s == null || s.alarmText() == null || "норма".equals(s.alarmText())) {
            return null;
        }
        return s.alarmText();
    }

    private static String alarmColor(TagLiveStateStore live, Tag t) {
        var s = st(live, t);
        return s == null ? "var(--lumo-contrast-50pct)" : s.alarmColor();
    }

    private static String spark(TagLiveStateStore live, Tag t) {
        var s = st(live, t);
        return s == null || s.spark() == null ? BLANK : s.spark();
    }

    private static String tip(TagLiveStateStore live, Tag t) {
        var s = st(live, t);
        if (s == null) {
            return "нет данных";
        }
        return "Качество: " + s.qualityHint()
                + (s.ts() == null || s.ts().isEmpty() ? "" : " · обновлено " + s.ts())
                + (s.alarmText() == null ? "" : " · аларм: " + s.alarmText());
    }
}
