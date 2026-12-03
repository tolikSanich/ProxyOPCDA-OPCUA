package com.opcproxy.ui.views.plant;

import com.opcproxy.persistence.entity.OpcDaConnection;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.tags.TagAttributesConfig;
import com.opcproxy.ui.components.KvGrid;
import com.opcproxy.ui.components.UiKit;
import com.opcproxy.ui.live.TagLiveStateStore;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.details.Details;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.dom.Element;

import java.util.Collection;
import java.util.function.Function;

/**
 * Правая панель «Структуры завода»: карточка выбранного тега.
 *
 * <p>Три вещи, из-за которых карточка раньше «догоняла»:
 * <ul>
 *   <li>{@code renderCard()} пересобирал все секции и при выборе строки, и при
 *       каждом такте поллинга — теперь перестройка только по смене тега, а
 *       живые поля (значение, качество, время, аларм) обновляются на месте;</li>
 *   <li>значения читаются из {@link TagLiveStateStore}, а не из реестра: нет
 *       разбора JSON атрибутов в момент отрисовки;</li>
 *   <li>секции «Сервер», «UA и MQTT» свёрнуты: меньше узлов при первом рендере
 *       и нет скачка вёрстки под скроллом.</li>
 * </ul>
 */
public final class TagCardPanel extends Div {

    /** Команды карточки; canEdit спрашиваем у экрана (там SecurityContext). */
    public interface Actions {
        boolean canEdit();

        void edit(Tag tag);

        void trend(Tag tag);

        void history(Tag tag);

        void setEnabled(Tag tag, boolean enabled);
    }
    private final Span frozenBadge = new Span();
    private final Span title = new Span();
    private final Span subtitle = new Span();
    private final Span value = new Span("—");
    private final Span quality = new Span("Нет данных");
    private final Span updated = new Span("—");
    private final Span alarm = new Span();
    private final Div liveRow = new Div();
    private final Div body = new Div();
    private final Div actionsRow = new Div();
    private final Span hint = new Span(
            "Клик по строке таблицы показывает все поля тега: источник, формулу, MQTT, алармы.\n"
                    + "Двойной клик по строке — живой тренд, без запроса к БД.");

    private final TagLiveStateStore live;
    private Actions actions = new Actions() {
        @Override
        public boolean canEdit() {
            return false;
        }

        @Override
        public void edit(Tag tag) {
        }

        @Override
        public void trend(Tag tag) {
        }

        @Override
        public void history(Tag tag) {
        }

        @Override
        public void setEnabled(Tag tag, boolean enabled) {
        }
    };

    private Function<Tag, String> pathResolver = t -> "";
    private Function<OpcDaConnection, String> serverStatus = c -> "—";
    /** Строка «что под имитацией» (реальный DA + качество) — известна только экрану. */
    private Function<Tag, String> simResolver = t -> null;

    private Tag shown;
    private long shownStamp = -1L;

    public TagCardPanel(TagLiveStateStore live) {
        this.live = live;
        getElement().getClassList().add("opc-card");
        setWidthFull();
        getStyle().set("display", "flex").set("flex-direction", "column").set("min-height", "0");
        title.getElement().getClassList().add("opc-card__t");
        subtitle.getElement().getClassList().add("opc-card__p");
        value.getElement().getClassList().add("opc-card__v");
        quality.getElement().getClassList().add("opc-pill");
        updated.getElement().getClassList().add("opc-card__ts");
        alarm.getElement().getClassList().add("opc-card__alarm");
        frozenBadge.getElement().getClassList().add("opc-card__frozen");
        frozenBadge.setText("❄ Заморожен");
        frozenBadge.setVisible(false);
        hint.getElement().getClassList().add("opc-card__hint");
        hint.getStyle().set("white-space", "pre-line");
        // п.3.1: сначала место привязки (subtitle), затем имя тега (title)
        Div head = new Div(subtitle, title);
        head.getStyle().set("padding", "7px 8px 2px").set("flex", "none");
        liveRow.getElement().getClassList().add("opc-card__live");
        liveRow.getStyle()
                .set("display", "flex").set("align-items", "baseline").set("gap", "8px")
                .set("flex-wrap", "wrap").set("padding", "2px 8px 5px").set("flex", "none");
        liveRow.add(frozenBadge, value, quality, alarm, updated);
        body.getStyle().set("overflow-y", "auto").set("min-height", "0")
                .set("flex", "1 1 auto").set("padding", "0 8px 6px");
        actionsRow.getStyle().set("display", "flex").set("gap", "4px").set("flex-wrap", "wrap")
                .set("padding", "5px 6px")
                .set("border-top", "1px solid var(--lumo-contrast-10pct)").set("flex", "none");
        add(head, liveRow, body, actionsRow);
        showPlaceholder();
    }

    // ------------------------------------------------------------------
    // Настройка
    // ------------------------------------------------------------------

    public TagCardPanel actions(Actions a) {
        if (a != null) {
            this.actions = a;
        }
        return this;
    }

    public TagCardPanel pathResolver(Function<Tag, String> r) {
        if (r != null) {
            this.pathResolver = r;
        }
        return this;
    }

    public TagCardPanel serverStatus(Function<OpcDaConnection, String> r) {
        if (r != null) {
            this.serverStatus = r;
        }
        return this;
    }

    /**
     * Описание имитации для секции «UA и MQTT»: про Snapshot
     * (underlying value/quality) знает экран, карточка — нет.
     */
    public TagCardPanel simulation(Function<Tag, String> r) {
        if (r != null) {
            this.simResolver = r;
        }
        return this;
    }

    /** Текущий выбранный тег (экрану нужно для диалога правки). */
    public Tag shownTag() {
        return shown;
    }

    // ------------------------------------------------------------------
    // Рисование
    // ------------------------------------------------------------------

    public void showPlaceholder() {
        shown = null;
        shownStamp = -1L;
        getElement().getClassList().remove("opc-card--frozen");
        frozenBadge.setVisible(false);
        title.setText("Карточка тега");
        subtitle.setText("тег не выбран");
        value.setText("—");
        quality.setText("Нет данных");
        updated.setText("—");
        alarm.setText("");
        paintQuality(null);
        body.removeAll();
        body.add(hint);
        actionsRow.removeAll();
    }

    /** Полная перерисовка — только при смене выбранного тега. */
    public void render(Tag tag) {
        if (editorHolder.getParent().isPresent()) {
            detachEditor();
        }
        if (tag == null) {
            showPlaceholder();
            return;
        }
        shown = tag;
        body.removeAll();
        String path = nz(pathResolver.apply(tag));
        String name = tag.getName() == null ? "—" : tag.getName();
        // п.3.1: путь привязки сверху, имя — второй строкой
        subtitle.setText(path + " / " + name);
        title.setText(name);
        // п.3.3: замороженный тег подсвечивается в карточке
        boolean frozen = !Boolean.TRUE.equals(tag.getEnabled());
        getElement().getClassList().set("opc-card--frozen", frozen);
        frozenBadge.setVisible(frozen);

        var st = live.state(tag.getId());
        value.setText(st == null ? "—" : st.value());
        quality.setText(st == null ? "Нет данных" : st.quality());
        updated.setText(st == null ? "—" : st.ts());
        paintQuality(st);
        paintAlarm(st);
        body.add(sectionIdentity(tag));
        body.add(sectionServer(tag));
        body.add(sectionUaMqtt(tag));
        body.add(sectionAlarms(tag));
        renderActions(tag);
        shownStamp = st == null ? -1L : st.stamp();
    }

    /**
     * Обновление живых полей карточки. Если подпись состояния та же — ни одной
     * DOM-операции (раньше перерисовывались все секции).
     */
    public void updateLive() {
        if (shown == null) {
            return;
        }
        var st = live.state(shown.getId());
        long stamp = st == null ? -1L : st.stamp();
        if (stamp == shownStamp) {
            return;
        }
        shownStamp = stamp;
        value.setText(st == null ? "—" : st.value());
        quality.setText(st == null ? "Нет данных" : st.quality());
        updated.setText(st == null ? "—" : st.ts());
        paintQuality(st);
        paintAlarm(st);
    }

    /** Встроить редактор тега в карточку (без пересборки секций — возврат бесплатный). */
    /** Встроить редактор тега в карточку. Возврат — detachEditor(). */
    public void embedEditor(com.vaadin.flow.component.Component editor) {
        if (editor == null) {
            return;
        }
        if (editor.getParent() != null) {
            editor.getElement().removeFromParent();
        }
        editorHolder.removeAll();
        editorHolder.add(editor);
        body.setVisible(false);
        liveRow.setVisible(false);
        actionsRow.setVisible(false);
        if (editorHolder.getParent().isEmpty()) {
            // ФИКС: insertChild принимает Element..., а не Collection<Element>.
            // Прежний каст (Collection<Element>) editorHolder бросал
            // ClassCastException ДО вставки — редактор не открывался.
            getElement().insertChild(indexOf(liveRow) + 1, editorHolder.getElement());
        }
    }
    /** Убрать редактор и вернуть тело карточки. */
    public void detachEditor() {
        editorHolder.removeAll();
        if (editorHolder.getParent().isPresent()) {
            editorHolder.getElement().removeFromParent();
        }
        body.setVisible(true);
        liveRow.setVisible(true);
        actionsRow.setVisible(true);
    }


    private final Div editorHolder = new Div();

    // ------------------------------------------------------------------

    private void paintQuality(TagLiveStateStore.State st) {
        quality.getElement().getStyle()
                .set("background", st == null ? "var(--lumo-contrast-10pct)" : st.qualityBg())
                .set("color", st == null ? "var(--lumo-tertiary-text-color)" : st.qualityFg());
    }

    private void paintAlarm(TagLiveStateStore.State st) {
        boolean active = st != null && st.alarmText() != null
                && !"норма".equals(st.alarmText());
        alarm.setText(active ? "⚠ " + st.alarmText() : "");
        alarm.getElement().getStyle().set("color",
                active ? st.alarmColor() : "var(--lumo-tertiary-text-color)");
    }

    private void renderActions(Tag tag) {
        actionsRow.removeAll();
        boolean canEdit = actions.canEdit();
        Button edit = UiKit.textBtn("Редактировать", VaadinIcon.EDIT,
                canEdit ? ButtonVariant.LUMO_PRIMARY : null);
        edit.setEnabled(canEdit);
        edit.addClickListener(e -> actions.edit(tag));
        Button trend = UiKit.textBtn("Тренд", VaadinIcon.CHART_TIMELINE);
        trend.addClickListener(e -> actions.trend(tag));
        boolean historized = Boolean.TRUE.equals(tag.getHistorize());
        Button hist = UiKit.textBtn("История", VaadinIcon.CHART);
        hist.setEnabled(historized);
        hist.setTooltipText(historized ? "Ретроспектива из tag_history / UA HistoryRead"
                : "У тега выключена историзация");
        hist.addClickListener(e -> actions.history(tag));
        boolean on = Boolean.TRUE.equals(tag.getEnabled());
        Button toggle = UiKit.textBtn(on ? "Заморозить" : "Разморозить",
                on ? VaadinIcon.FROWN_O: VaadinIcon.CHECK_CIRCLE,
                on ? ButtonVariant.LUMO_ERROR : ButtonVariant.LUMO_SUCCESS);
        toggle.setEnabled(canEdit);
        toggle.addClickListener(e -> actions.setEnabled(tag, !on));
        actionsRow.add(edit, trend, hist, toggle);
    }

    private Details sectionIdentity(Tag tag) {
        KvGrid kv = new KvGrid();
        kv.monoRow("ID тега", String.valueOf(tag.getId()));
        kv.monoRow("NodeId (UA)", "ns=2;Tags/" + tag.getId());
        // п.3.2: полный browse-путь UA: Objects/Tags/<ветви>/<имя>.
        // Так путь показывают UA-клиенты (UaExpert) и Ignition ([provider]Path/Tag).
        String branch = nz(pathResolver.apply(tag)).replace(" / ", "/");
        String uaPath = "Objects/Tags/" + ("—".equals(branch) ? "" : branch + "/")
                + (tag.getName() == null ? "" : tag.getName());
        kv.monoRow("UA BrowsePath", uaPath);
        kv.row("Тип", tag.getDataType() == null ? "—" : tag.getDataType().name());
        kv.row("Источник", tag.getSourceType() == null ? "—" : tag.getSourceType().name());
        kv.row("Состояние", Boolean.TRUE.equals(tag.getEnabled()) ? "включён" : "❄ заморожен");
        kv.row("Описание", nz(tag.getDescription()));
        kv.row("Расположение", nz(pathResolver.apply(tag)));
        kv.monoRow("Период опроса", tag.getRefreshPeriodMs() + " мс");
        return UiKit.section("Тег и источник", kv, true);
    }

    private Details sectionServer(Tag tag) {
        KvGrid kv = new KvGrid();
        OpcDaConnection c = tag.getConnection();
        kv.row("Подключение", c == null ? "не применяется" : nz(c.getName()));
        kv.row("Хост", c == null ? "—" : nz(c.getHost()));
        kv.row("ProgID / CLSID", c == null ? "—" : nz(c.getProgIdOrClsid()));
        kv.row("Состояние сервера", c == null ? "—" : serverStatus.apply(c));
        kv.monoRow("ItemID", nz(tag.getSourceItemId()));
        kv.monoRow("Формула", nz(tag.getExpression()));
        return UiKit.section("Сервер", kv, false);
    }

    private Details sectionUaMqtt(Tag tag) {
        KvGrid kv = new KvGrid();
        kv.row("Публикация MQTT", Boolean.TRUE.equals(tag.getPublishMqtt()) ? "да" : "нет");
        kv.monoRow("MQTT override", nz(tag.getMqttTopicOverride()));
        kv.row("Историзация", Boolean.TRUE.equals(tag.getHistorize()) ? "да" : "нет");
        if (Boolean.TRUE.equals(tag.getSimulated())) {
            String extra = simResolver.apply(tag);
            kv.row("Имитация", extra == null || extra.isBlank() ? "да" : "да · " + extra);
        } else {
            kv.row("Имитация", "нет");
        }
        kv.monoRow("Default value", Boolean.TRUE.equals(tag.getUseDefaultValue())
                ? nz(tag.getDefaultValue()) : "выключено");
        return UiKit.section("UA и MQTT", kv, false);
    }

    private Details sectionAlarms(Tag tag) {
        TagAttributesConfig cfg;
        try {
            cfg = TagAttributesConfig.parse(tag.getAttributes());
        } catch (Exception e) {
            cfg = null;
        }
        boolean on = cfg != null && cfg.effectiveAlarmEnabled();
        KvGrid kv = new KvGrid();
        kv.row("Алармы", on ? "включены" : "выключены");
        kv.monoRow("HH", num(cfg == null ? null : cfg.highHighPreset()));
        kv.monoRow("H", num(cfg == null ? null : cfg.highPreset()));
        kv.monoRow("L", num(cfg == null ? null : cfg.lowPreset()));
        kv.monoRow("LL", num(cfg == null ? null : cfg.lowLowPreset()));
        var st = live.state(tag.getId());
        kv.row("Состояние", st == null || st.alarmText() == null ? "—" : st.alarmText());
        return UiKit.section("Алармы", kv, on);
    }

    private static String nz(String s) {
        String t = s == null ? "" : s.trim();
        return t.isEmpty() ? "—" : t;
    }

    private static String num(Double v) {
        return v == null ? "—" : String.format(java.util.Locale.ROOT, "%.3f", v)
                .replaceAll("\\.?0+$", "");
    }
}
