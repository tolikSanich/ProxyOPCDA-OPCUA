package com.opcproxy.ui.views;

import com.opcproxy.alarm.AlarmEventService;
import com.opcproxy.alarm.AlarmEventService.Event;
import com.opcproxy.alarm.AlarmProperties;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.repository.TagRepository;
import com.opcproxy.ui.MainLayout;
import com.opcproxy.ui.dto.HierarchyNodeDto;
import com.opcproxy.ui.services.HierarchyService;
import com.vaadin.flow.component.AttachEvent;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.DetachEvent;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.combobox.MultiSelectComboBox;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.grid.GridVariant;
import com.vaadin.flow.component.grid.contextmenu.GridContextMenu;
import com.vaadin.flow.component.grid.contextmenu.GridMenuItem;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.H2;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.FlexLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.router.PageTitle;
import com.vaadin.flow.router.Route;
import com.vaadin.flow.spring.security.AuthenticationContext;
import com.vaadin.flow.spring.security.VaadinAwareSecurityContextHolderStrategy;
import jakarta.annotation.security.PermitAll;



import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** H-6: журнал алармов — фильтры, квитирование, выгрузка, live-хвост. */
@PageTitle("Журнал алармов")
@Route(value = "alarms", layout = MainLayout.class)
@PermitAll
public class AlarmJournalView extends VerticalLayout {
    private static final long UNASSIGNED_ID = -1L;
    /** Строки, реально показанные в гриде (с учётом фильтра иерархии). */
    private List<Event> shown = List.of();
    /** Фильтр по структуре завода (п.4). */
    private final ComboBox<HierarchyNodeDto> hierarchyBox = new ComboBox<>("Иерархия");

    private final transient HierarchyService hierarchy;

    private Map<Long, String> nodePathById = Map.of();
    private Map<Long, List<Long>> childrenOf = Map.of();
    private Map<String, Long> nodeIdByTagName = Map.of();

    private static final DateTimeFormatter TS =
            DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss").withZone(ZoneId.systemDefault());

    private enum Preset {
        H1("1 час", Duration.ofHours(1)),
        H8("Смена · 8 ч", Duration.ofHours(8)),
        D1("Сутки", Duration.ofHours(24)),
        D7("Неделя", Duration.ofDays(7)),
        D30("Месяц", Duration.ofDays(30));
        final String label; final Duration span;
        Preset(String l, Duration s) { label = l; span = s; }
    }
    private final Checkbox onlyFiredCb = new Checkbox("Только срабатывания");
    private final transient AlarmEventService service;
    private final transient TagRepository tags;
    private final transient AlarmProperties props;
    private final transient AuthenticationContext auth;

    private final ComboBox<Preset> periodBox = new ComboBox<>("Период");
    private final MultiSelectComboBox<Tag> tagBox = new MultiSelectComboBox<>("Теги");
    private final MultiSelectComboBox<String> levelBox = new MultiSelectComboBox<>("Уровни");
    private final Checkbox unackedCb = new Checkbox("Только неквитированные");
    private final Checkbox liveCb = new Checkbox("Live");
    private final IntegerFieldHolder liveSec = new IntegerFieldHolder();

    private final Grid<Event> grid = new Grid<>();
    /** Шапка и панель фильтров: скрываются/переключаются при встраивании. */
    private Component headerBar;
    private Component toolBar;
    private boolean embedded;

    private final Span stats = new Span();
    private List<Event> rows = List.of();
    private ScheduledExecutorService tail;

    /** Небольшая обёртка, чтобы не тянуть лишний импорт в поле. */
    private static final class IntegerFieldHolder extends com.vaadin.flow.component.textfield.IntegerField {
        IntegerFieldHolder() {
            setMin(2); setMax(60); setValue(5); setWidth("80px");
        }
    }

    public AlarmJournalView(HierarchyService hierarchy, AlarmEventService service, TagRepository tags,
                            AlarmProperties props, AuthenticationContext auth) {
        this.hierarchy = hierarchy;
        this.service = service;
        this.tags = tags;
        this.props = props;
        this.auth = auth;
        setSizeFull();
        setPadding(false);
        setSpacing(false);
        getStyle().set("background", "linear-gradient(180deg,#f7f9fc,#eef2f7)");
        compact(this);
        reloadHierarchy();
        Component content = body();
        decorateGrid();
        headerBar = header();
        toolBar = toolbar();
        add(headerBar, toolBar, content);
        expand(content);
    }
    /** Компактная тема экрана (п.1): метрики Lumo уменьшаются в пределах вью. */
    private static void compact(Component c) {
        c.getElement().getStyle()
                .set("--lumo-size-xs", "18px")
                .set("--lumo-size-s", "22px")
                .set("--lumo-size-m", "28px")
                .set("--lumo-font-size-xs", "11px")
                .set("--lumo-font-size-s", "12px")
                .set("--lumo-font-size-m", "13px")
                .set("--lumo-space-xs", "3px")
                .set("--lumo-space-s", "6px")
                .set("--lumo-space-m", "10px");
    }
    /**
     * Режим встраивания в мнемосхему: градиентная шапка скрыта, фоны переведены
     * на токены темы. Без этого панель фильтров оставалась светлой в тёмной
     * теме, а её контролы сливались с фоном (п.2 мини-ТЗ).
     */
    public void setEmbeddedMode(boolean value) {
        this.embedded = value;
        if (headerBar != null) {
            headerBar.setVisible(!value);
        }
        getStyle().set("background", value
                ? "var(--lumo-base-color)"
                : "linear-gradient(180deg,#f7f9fc,#eef2f7)");
        getElement().getClassList().set("scada-journal", value);
        setPadding(false);
        setSpacing(false);
        if (value) {
            setSettingsVisible(false);
        } else if (toolBar != null) {
            toolBar.setVisible(true);
        }
    }
    /**
     * Панель настройки обновления и фильтрации над журналом.
     * Открывается кнопкой внешнего тулбара (право ADMIN, п.3 мини-ТЗ).
     */
    public void setSettingsVisible(boolean visible) {
        if (toolBar != null) {
            toolBar.setVisible(visible);
        }
    }

    public boolean isSettingsVisible() {
        return toolBar != null && toolBar.isVisible();
    }

    public boolean isEmbedded() {
        return embedded;
    }

    /** Число показанных строк — для подписи внешнего тулбара. */
    public int shownCount() {
        return shown.size();
    }

    public void refreshNow() {
        reload();
    }

    public void ackSelectedPublic() {
        ackSelected();
    }

    public void ackAllVisiblePublic() {
        ackVisible();
    }

    public void exportCsvPublic() {
        exportCsv();
    }


    /** Карты «узел → путь», «тег → узел» и список для фильтра иерархии. */
    private void reloadHierarchy() {
        List<HierarchyNodeDto> dtos = hierarchy.findAllDtos();
        Map<Long, String> paths = new HashMap<>();
        Map<Long, List<Long>> kids = new HashMap<>();
        for (HierarchyNodeDto d : dtos) {
            paths.put(d.id(), d.path());
            if (d.parentId() != null) {
                kids.computeIfAbsent(d.parentId(), k -> new ArrayList<>()).add(d.id());
            }
        }
        nodePathById = paths;
        childrenOf = kids;

        Map<String, Long> byName = new HashMap<>();
        for (Tag t : tags.findAll()) {
            byName.put(t.getName(),
                    t.getHierarchyNode() != null ? t.getHierarchyNode().getId() : null);
        }
        nodeIdByTagName = byName;

        List<HierarchyNodeDto> items = new ArrayList<>();
        items.add(new HierarchyNodeDto(UNASSIGNED_ID, null, "Непривязанные (unsigned)",
                "unsigned", "Теги без привязки к объекту", null, 999,
                "Непривязанные (unsigned)", "unsigned"));
        items.addAll(dtos);
        hierarchyBox.setItems(items);
        hierarchyBox.setItemLabelGenerator(d -> d.id() != null && d.id() == UNASSIGNED_ID
                ? "Непривязанные (unsigned)" : d.path());
        hierarchyBox.setPlaceholder("Все объекты");
        hierarchyBox.setClearButtonVisible(true);
        hierarchyBox.setWidth("240px");
        hierarchyBox.setTooltipText("Объект и все вложенные; «Непривязанные» — теги без привязки");
        hierarchyBox.addValueChangeListener(e -> showRows());
    }
    /**
     * Цели квитирования из контекстного меню: если ПКМ по строке, входящей
     * в множественное выделение, — квитится всё выделение, иначе одна строка.
     * Уже квитированные исключаются.
     */
    private List<Long> ackTargets(Event clicked) {
        Set<Event> sel = grid.getSelectedItems();
        List<Event> base = (sel.size() > 1 && sel.contains(clicked))
                ? new ArrayList<>(sel)
                : List.of(clicked);
        List<Long> ids = new ArrayList<>();
        for (Event e : base) {
            if (!e.ack() && e.getId() != null) {
                ids.add(e.id());
            }
        }
        return ids;
    }

    private void ackFromMenu(Event clicked) {
        List<Long> ids = ackTargets(clicked);
        if (ids.isEmpty()) {
            Notification.show("Выбранные события уже квитированы");
            return;
        }
        ackDialog(ids);
    }
    /** Путь объекта для тега события; без привязки — «Непривязанные». */
    private String pathOf(String tagName) {
        Long nid = nodeIdByTagName.get(tagName);
        if (nid == null) {
            return "Непривязанные";
        }
        return nodePathById.getOrDefault(nid, "Объект #" + nid);
    }

    /** Поддерево узла по карте детей, с защитой от цикла. */
    private Set<Long> subtree(Long rootId) {
        Set<Long> out = new LinkedHashSet<>();
        out.add(rootId);
        java.util.Deque<Long> stack = new java.util.ArrayDeque<>();
        stack.push(rootId);
        int guard = 0;
        while (!stack.isEmpty() && guard++ < 10_000) {
            Long cur = stack.pop();
            for (Long child : childrenOf.getOrDefault(cur, List.of())) {
                if (out.add(child)) {
                    stack.push(child);
                }
            }
        }
        return out;
    }

    /**
     * Единая точка показа строк: фильтр иерархии поверх загруженных rows.
     * Выделение восстанавливается по id — setItems() пересоздаёт data provider
     * и без этого сбрасывает галочки при каждом обновлении.
     */
    private void showRows() {
        Set<Long> selectedIds = new LinkedHashSet<>();
        for (Event e : grid.getSelectedItems()) {
            if (e.getId() != null) {
                selectedIds.add(e.id());
            }
        }

        HierarchyNodeDto sel = hierarchyBox.getValue();
        List<Event> visible;
        if (sel == null || sel.id() == null) {
            visible = rows;
        } else if (sel.id() == UNASSIGNED_ID) {
            visible = rows.stream()
                    .filter(e -> nodeIdByTagName.get(e.tagName()) == null)
                    .toList();
        } else {
            Set<Long> ids = subtree(sel.id());
            visible = rows.stream()
                    .filter(e -> {
                        Long nid = nodeIdByTagName.get(e.tagName());
                        return nid != null && ids.contains(nid);
                    })
                    .toList();
        }
        shown = visible;
        grid.setItems(visible);

        if (!selectedIds.isEmpty()) {
            for (Event e : visible) {
                if (e.getId() != null && selectedIds.contains(e.id())) {
                    grid.select(e);
                }
            }
        }
    }
    /**
     * Оформление грида после построения колонок:
     * компактная тема, изменяемая ширина всех колонок, колонки «Время квит.»
     * и «Иерархия», контекстное меню квитирования.
     */
    /**
     * Оформление грида после построения колонок:
     * компактная тема, изменяемая ширина всех колонок, колонки «Время квит.»
     * и «Иерархия», контекстное меню квитирования.
     */
    /**
     * Оформление грида после построения колонок: компактная тема с увеличенной
     * высотой строки под бейдж уровня, изменяемая ширина колонок, колонки
     * «Время квит.» и «Иерархия», контекстное меню квитирования по выделению.
     */
    private void decorateGrid() {
        grid.addThemeVariants(GridVariant.LUMO_COMPACT, GridVariant.LUMO_ROW_STRIPES);
        grid.getElement().getClassList().add("opc-grid");
        // п.7: отдельный класс — строки выше, бейдж уровня не срезается
        grid.getElement().getClassList().add("opc-grid--alarm");
        grid.setColumnReorderingAllowed(true);

        // п.2: ширину можно менять у любой колонки
        for (Grid.Column<Event> c : grid.getColumns()) {
            c.setResizable(true);
            c.setAutoWidth(false);
        }

        // п.5: время квитирования (форматтер этого экрана — TS)
        grid.addColumn((Event e) -> e.ackTs() != null ? TS.format(e.ackTs()) : "—")
                .setHeader("Время квит.").setWidth("150px").setFlexGrow(0)
                .setResizable(true).setSortable(true)
                .setComparator(Comparator.comparing(Event::ackTs,
                        Comparator.nullsLast(Comparator.naturalOrder())));

        // п.3: иерархия
        grid.addColumn((Event e) -> pathOf(e.tagName()))
                .setHeader("Иерархия").setWidth("240px").setFlexGrow(1)
                .setResizable(true).setSortable(true)
                .setComparator(Comparator.comparing((Event e) -> pathOf(e.tagName()),
                        Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)));

        // п.6/п.8: меню работает по выделению, а не по одной строке
        boolean canAck = hasAnyRole("ADMIN", "OPERATOR");
        GridContextMenu<Event> menu = grid.addContextMenu();
        GridMenuItem<Event> ackItem = menu.addItem("Квитировать",
                ev -> ev.getItem().ifPresent(this::ackFromMenu));
        GridMenuItem<Event> ackAll = menu.addItem("Квитировать все видимые", ev -> ackVisible());
        menu.setDynamicContentHandler(e -> {
            if (e == null) {
                return false;
            }
            List<Long> ids = ackTargets(e);
            ackItem.setText(ids.size() > 1
                    ? "Квитировать (" + ids.size() + ")"
                    : "Квитировать");
            ackItem.setEnabled(canAck && !ids.isEmpty());
            ackAll.setEnabled(canAck);
            return true;
        });
    }
    private Component header() {
        H2 t = new H2("Журнал алармов");
        boolean canAck = hasAnyRole("ADMIN", "OPERATOR");
        t.getStyle().set("margin", "0").set("color", "#fff").set("font-size", "22px");
        Span s = new Span("Срабатывания и возвраты в норму · квитирование · выгрузка");
        s.getStyle().set("color", "rgba(255,255,255,.82)").set("font-size", "13px");
        VerticalLayout left = new VerticalLayout(t, s);
        left.setPadding(false); left.setSpacing(false);

        Button ackSel = new Button("Квитировать выбранные", VaadinIcon.CHECK_CIRCLE_O.create(), e -> ackSelected());
        ackSel.setVisible(canAck);

        Button ackAll = new Button("Квитировать все видимые", VaadinIcon.CHECK_CIRCLE.create(), e -> ackVisible());
        Button csv = new Button("CSV", VaadinIcon.FILE_TEXT_O.create(), e -> exportCsv());
        ackAll.setVisible(canAck);
        for (Button b : List.of(ackSel, ackAll, csv)) {
            b.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
            b.getElement().getStyle().set("color", "#fff");
        }
        FlexLayout right = new FlexLayout(ackSel, ackAll, csv);
        right.getStyle().set("gap", "8px");
        right.setAlignItems(FlexComponent.Alignment.CENTER);

        FlexLayout bar = new FlexLayout(left, right);
        bar.setFlexWrap(FlexLayout.FlexWrap.WRAP);
        bar.setAlignItems(FlexComponent.Alignment.CENTER);
        bar.setJustifyContentMode(FlexComponent.JustifyContentMode.BETWEEN);
        bar.getStyle().set("gap", "16px").set("width", "100%");

        Div d = new Div(bar);
        d.setWidthFull();
        d.getStyle().set("padding", "16px 20px")
                .set("background", "linear-gradient(118deg,#b71c1c 0%,#e53935 38%,#fb8c00 72%,#8e24aa 100%)")
                .set("box-shadow", "0 10px 30px rgba(183,28,28,.26)");
        return d;
    }

    private Component toolbar() {
        periodBox.setItems(Preset.values());
        periodBox.setItemLabelGenerator(p -> p.label);
        periodBox.setValue(Preset.H8);
        periodBox.setWidth("170px");
        periodBox.addValueChangeListener(e -> reload());
        tagBox.setWidth("300px");
        tagBox.setItemLabelGenerator(Tag::getName);
        tagBox.setPlaceholder("Все теги");
        tagBox.addValueChangeListener(e -> reload());
        levelBox.setItems("HH", "HIGH", "LOW", "LL");
        levelBox.setWidth("200px");
        levelBox.setPlaceholder("Все уровни");
        levelBox.addValueChangeListener(e -> reload());
        unackedCb.addValueChangeListener(e -> reload());
        liveCb.addValueChangeListener(e -> applyTail());
        Button refresh = new Button("Обновить", VaadinIcon.REFRESH.create(), e -> reload());
        refresh.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        // Цвет — токен темы, а не hardcoded #455a64: в тёмной теме надпись
        // иначе сливалась с фоном (п.2 мини-ТЗ).
        stats.getStyle().set("font-size", "12px")
                .set("color", "var(--lumo-secondary-text-color)");
        FlexLayout f = new FlexLayout(periodBox, tagBox, hierarchyBox, levelBox,
                unackedCb, onlyFiredCb, liveCb, liveSec, refresh, stats);
        onlyFiredCb.addValueChangeListener(e -> reload());
        f.setFlexWrap(FlexLayout.FlexWrap.WRAP);
        f.setAlignItems(FlexComponent.Alignment.BASELINE);
        f.getStyle().set("gap", "12px").set("padding", "10px 16px").set("width", "100%")
                .set("background", "var(--lumo-contrast-5pct)")
                .set("border-bottom", "1px solid var(--lumo-contrast-10pct)");
        f.getElement().getClassList().add("scada-journal-filters");
        return f;
    }

    private Component body() {
        grid.setSelectionMode(Grid.SelectionMode.MULTI);
        grid.addColumn(e -> TS.format(e.ts())).setHeader("Время").setWidth("180px").setFlexGrow(0);
        grid.addColumn(Event::tagName).setHeader("Тег").setFlexGrow(1);
        // «Уставка»: имя порога, а не серьёзность события
        grid.addComponentColumn(e -> {
            Span chip = new Span(e.level());
            String c = e.color() == null ? "#607d8b" : e.color();
            chip.getStyle().set("font-size", "11px").set("font-weight", "700")
                    .set("padding", "2px 8px").set("border-radius", "999px");
            if (e.active()) {
                chip.getStyle().set("color", "#fff").set("background", c);
            } else {
                chip.getStyle().set("color", c).set("background", "transparent")
                        .set("border", "1px solid " + c).set("opacity", ".8");
            }
            chip.getElement().setAttribute("title", "Порог" + num(e.preset()));
            return chip;
        }).setHeader("Уставка").setWidth("110px").setFlexGrow(0);
        // «Событие»: направление перехода. Цвета — токены темы (тёмная тема).
        grid.addComponentColumn(e -> {
            Span s = new Span(e.stateLabel());
            s.getStyle().set("font-weight", "600").set("white-space", "nowrap")
                    .set("color", e.active()
                            ? "var(--lumo-error-text-color)"
                            : "var(--lumo-success-text-color)");
            s.getElement().setAttribute("title", e.eventHint());
            return s;
        }).setHeader("Событие").setWidth("150px").setFlexGrow(0);
        grid.addColumn(e -> nz(e.quality())).setHeader("Качество")
                .setWidth("150px").setFlexGrow(0).setAutoWidth(true);
        grid.addComponentColumn(e -> {
            Span s = new Span(e.ack() ? "✓" : "—");
            s.getStyle().set("font-weight", "700")
                    .set("color", e.ack()
                            ? "var(--lumo-success-text-color)"
                            : "var(--lumo-warning-text-color)");
            s.getElement().setAttribute("title", e.ack()
                    ? (nz(e.ackBy()) + " · " + (e.ackTs() == null ? "" : TS.format(e.ackTs()))
                    + (nz(e.note()).isEmpty() ? "" : "\n" + e.note()))
                    : "Не квитировано");
            return s;
        }).setHeader("Квит.").setWidth("80px").setFlexGrow(0).setAutoWidth(true);
        grid.addColumn(e -> nz(e.ackBy())).setHeader("Кто")
                .setWidth("130px").setFlexGrow(0).setAutoWidth(true);
        grid.setEmptyStateText("Нет событий за выбранный период — расширьте период или снимите фильтры");
        grid.setSizeFull();
        grid.setPartNameGenerator(e -> e.active() && !e.ack() ? "alarm-row-hot" : null);
        VerticalLayout wrap = new VerticalLayout(grid);
        wrap.setPadding(false);
        wrap.setSpacing(false);
        wrap.setWidthFull();
        wrap.getStyle().set("min-height", "0").set("padding", "4px 6px");
        wrap.expand(grid);
        return wrap;
    }
    // ------------------------------------------------------------------

    private void reload() {
        Preset p = periodBox.getValue() == null ? Preset.H8 : periodBox.getValue();
        Instant to = Instant.now();
        Instant from = to.minus(p.span);
        Set<Long> ids = new LinkedHashSet<>();
        tagBox.getValue().forEach(t -> ids.add(t.getId()));
        Set<String> levels = new LinkedHashSet<>(levelBox.getValue());

        rows = service.query(from, to, ids, levels, Boolean.TRUE.equals(unackedCb.getValue()), props.getMaxRows());
        if (Boolean.TRUE.equals(onlyFiredCb.getValue())) {
            rows = rows.stream().filter(Event::active).toList();
        }
        showRows();
        stats.setText("Событий: " + rows.size()
                + " · неквитированных всего: " + service.unackedCount()
                + " · активных сейчас: " + service.activeNow());
    }

    private void ackSelected() {
        Set<Event> sel = grid.getSelectedItems();
        if (sel.isEmpty()) { Notification.show("Выберите события в таблице"); return; }
        ackDialog(sel.stream().map(Event::id).toList());
    }

    private void ackVisible() {
        // «Видимые» = показанные с учётом фильтра иерархии, а не все загруженные
        List<Long> ids = new ArrayList<>();
        for (Event e : shown) {
            if (!e.ack() && e.getId() != null) {
                ids.add(e.id());
            }
        }
        if (ids.isEmpty()) {
            Notification.show("Все видимые события уже квитированы");
            return;
        }
        ackDialog(ids);
    }

    private void ackDialog(List<Long> ids) {
        Dialog d = new Dialog();
        d.setHeaderTitle("Квитирование · " + ids.size() + " событий");
        TextField note = new TextField("Комментарий");
        note.setWidthFull();
        note.setPlaceholder("Например: проверено, датчик заменён");
        d.add(note);
        Button ok = new Button("Квитировать", e -> {
            String user = auth.getPrincipalName().orElse("operator");
            int n = service.ack(ids, user, note.getValue());
            Notification.show("Квитировано: " + n, 2500, Notification.Position.BOTTOM_END);
            d.close();
            reload();
        });
        ok.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        d.getFooter().add(new Button("Отмена", e -> d.close()), ok);
        d.open();
    }

    private void exportCsv() {
        if (rows.isEmpty()) { Notification.show("Нет событий для выгрузки"); return; }
        StringBuilder b = new StringBuilder("ts;tag;level;state;value;preset;quality;ack;ack_by;ack_ts;note\n");
        for (Event e : rows) {
            b.append(e.ts()).append(';').append(e.tagName()).append(';').append(e.level()).append(';')
                    .append(e.stateLabel()).append(';').append(num(e.value())).append(';')
                    .append(num(e.preset())).append(';').append(nz(e.quality())).append(';')
                    .append(e.ack()).append(';').append(nz(e.ackBy())).append(';')
                    .append(e.ackTs() == null ? "" : e.ackTs()).append(';')
                    .append(nz(e.note()).replace(';', ',')).append('\n');
        }
        String href = "data:text/csv;base64," + Base64.getEncoder()
                .encodeToString(b.toString().getBytes(StandardCharsets.UTF_8));
        UI.getCurrent().getPage().executeJs(
                "const a=document.createElement('a');a.href=$0;a.download=$1;"
                        + "document.body.appendChild(a);a.click();a.remove();",
                href, "alarm-journal.csv");
    }

    private void applyTail() {
        if (tail != null) { tail.shutdownNow(); tail = null; }
        if (!Boolean.TRUE.equals(liveCb.getValue())) return;
        UI ui = getUI().orElse(null);
        if (ui == null) return;
        int sec = Math.max(2, liveSec.getValue() == null ? 5 : liveSec.getValue());
        tail = Executors.newSingleThreadScheduledExecutor(r -> Thread.ofVirtual().name("alarm-tail").unstarted(r));
        tail.scheduleAtFixedRate(() -> {
            if (ui.isClosing()) return;
            ui.access(this::reload);
        }, sec, sec, TimeUnit.SECONDS);
    }

    @Override
    protected void onAttach(AttachEvent e) {
        super.onAttach(e);
        List<Tag> all = new ArrayList<>(tags.findAll());
        all.sort(Comparator.comparing(Tag::getName));
        tagBox.setItems(all);
        reload();
        applyTail();
    }

    @Override
    protected void onDetach(DetachEvent e) {
        if (tail != null) { tail.shutdownNow(); tail = null; }
        super.onDetach(e);
    }

    private static String num(Double v) {
        if (v == null) return "—";
        return v == Math.rint(v) && Math.abs(v) < 1e15
                ? String.valueOf(v.longValue()) : String.format(Locale.ROOT, "%.3f", v);
    }

    private static String nz(String s) { return s == null ? "" : s; }

    private boolean hasRole(String role) {
        var auth = new VaadinAwareSecurityContextHolderStrategy().getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated()) return false;
        return auth.getAuthorities().stream()
                .anyMatch(a -> a.getAuthority().equals("ROLE_" + role));
    }

    private boolean hasAnyRole(String... roles) {
        var auth = new VaadinAwareSecurityContextHolderStrategy().getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated()) return false;
        for (String role : roles) {
            if (auth.getAuthorities().stream()
                    .anyMatch(a -> Objects.equals(a.getAuthority(), "ROLE_" + role))) {
                return true;
            }
        }
        return false;
    }
}