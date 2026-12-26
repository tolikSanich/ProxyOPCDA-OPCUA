package com.opcproxy.ui.views;

import com.opcproxy.persistence.audit.AuditDiff;
import com.opcproxy.persistence.audit.AuditService;
import com.opcproxy.persistence.audit.AuditService.Filter;
import com.opcproxy.persistence.audit.AuditXlsxWriter;
import com.opcproxy.persistence.entity.AuditLog;
import com.opcproxy.ui.MainLayout;
import com.vaadin.flow.component.AttachEvent;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.datepicker.DatePicker;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.grid.GridVariant;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.H2;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.Icon;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.splitlayout.SplitLayout;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.data.provider.DataProvider;
import com.vaadin.flow.data.value.ValueChangeMode;
import com.vaadin.flow.router.BeforeEnterEvent;
import com.vaadin.flow.router.BeforeEnterObserver;
import com.vaadin.flow.router.PageTitle;
import com.vaadin.flow.router.Route;
import jakarta.annotation.security.RolesAllowed;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;

/**
 * Журнал аудита (ТЗ §5.9 «Audit», §5.10.5; мини-ТЗ §4.4).
 *
 * <p>Разбор сущности — таблица из пяти колонок, как требует оператор:
 * <ol start="0">
 *   <li>ID сущности;</li>
 *   <li>Название поля (русская подпись + технический ключ);</li>
 *   <li>Было;</li>
 *   <li>Стало;</li>
 *   <li>Дата и время записи.</li>
 * </ol>
 * Строки подсвечены по типу изменения (изменено / добавлено / удалено / без изменений).
 * Вложенные объекты раскрыты в точечные пути, поэтому каждое поле — отдельная строка.
 *
 * <p>Панель подробностей справа: журнал слева остаётся видимым и кликабельным.
 * Поиск по имени поля, фильтр «только изменённые», копирование отчёта,
 * выгрузка в Excel по одной сущности и по всему реестру.
 */
@PageTitle("Audit")
@Route(value = "audit", layout = MainLayout.class)
@RolesAllowed("ADMIN")
public class AuditView extends VerticalLayout implements BeforeEnterObserver {

    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss");
    private static final DateTimeFormatter TS_SHORT = DateTimeFormatter.ofPattern("dd.MM HH:mm:ss");
    private static final int EXPORT_LIMIT = 20_000;
    private static final String XLSX_MIME =
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";

    private static final String CSS = """
            .audit-view{--a-ink:#0f2137;--a-muted:#5d6f85;--a-line:#dbe3ee;
              --a-blue:#1565c0;--a-green:#2e7d32;--a-amber:#ef6c00;--a-red:#c62828}
            .audit-scroll{scrollbar-width:thin;scrollbar-color:#1565c0 rgba(21,101,192,.12)}
            .audit-scroll::-webkit-scrollbar{width:10px;height:10px}
            .audit-scroll::-webkit-scrollbar-track{background:rgba(21,101,192,.10);border-radius:8px}
            .audit-scroll::-webkit-scrollbar-thumb{border-radius:8px;border:2px solid transparent;
              background-clip:padding-box;background:linear-gradient(180deg,#1565c0,#8e24aa)}
            .audit-scroll::-webkit-scrollbar-thumb:hover{background-clip:padding-box;
              background:linear-gradient(180deg,#42a5f5,#ab47bc)}
            .audit-chip{display:inline-block;padding:1px 8px;border-radius:999px;
              font:700 10px/17px var(--lumo-font-family);white-space:nowrap;letter-spacing:.3px}
            .audit-empty{display:flex;flex-direction:column;align-items:center;justify-content:center;
              gap:10px;height:100%;color:#78909c;text-align:center;padding:24px}
            .audit-meta{display:grid;grid-template-columns:auto 1fr;gap:5px 12px;font-size:12px;
              padding:10px 12px;border-radius:10px;background:#f6f9fd;border:1px solid #e3ebf5}
            vaadin-grid.audit-grid::part(a-act-create){background:rgba(46,125,50,.07)}
            vaadin-grid.audit-grid::part(a-act-update){background:rgba(21,101,192,.055)}
            vaadin-grid.audit-grid::part(a-act-delete){background:rgba(198,40,40,.075)}
            vaadin-grid.audit-grid::part(a-act-ack){background:rgba(239,108,0,.075)}
            vaadin-grid.audit-diffgrid::part(d-changed){background:rgba(239,108,0,.10)}
            vaadin-grid.audit-diffgrid::part(d-added){background:rgba(46,125,50,.10)}
            vaadin-grid.audit-diffgrid::part(d-removed){background:rgba(198,40,40,.10)}
            vaadin-grid.audit-diffgrid::part(d-same){background:#fbfcfe}
            """;

    /** Строка таблицы разбора: пять колонок по требованию оператора. */
    private record DiffVm(String entityId, String field, String key,
                          String before, String after, String ts, AuditDiff.Kind kind) {}

    private final transient AuditService auditService;

    private final ComboBox<String> entityTypeBox = new ComboBox<>("Объект");
    private final ComboBox<String> actionBox = new ComboBox<>("Действие");
    private final ComboBox<String> actorBox = new ComboBox<>("Пользователь");
    private final ComboBox<String> sourceBox = new ComboBox<>("Источник");
    private final DatePicker fromDate = new DatePicker("С");
    private final DatePicker toDate = new DatePicker("По");
    private final Span totalLabel = new Span();
    private final Span scopeLabel = new Span();
    private final Button clearScopeBtn = new Button("Весь журнал", VaadinIcon.CLOSE_SMALL.create());
    private final Grid<AuditLog> grid = new Grid<>(AuditLog.class, false);
    private final DataProvider<AuditLog, Void> provider;

    private final Div content = new Div();
    private final Span detailTitle = new Span();
    private final Span detailSub = new Span();
    private final Checkbox onlyChanged = new Checkbox("Только изменённые");
    private final TextField fieldSearch = new TextField();
    private final Span diffSummary = new Span();
    private final Button copyBtn = new Button("Копировать", VaadinIcon.COPY.create());
    private final Button entityExcelBtn = new Button("Excel · сущность", VaadinIcon.FILE_TABLE.create());
    private final Button wholeOpBtn = new Button("Вся операция", VaadinIcon.LINK.create());
    private final Grid<DiffVm> diffGrid = new Grid<>(DiffVm.class, false);

    private Long scopeEntityId;
    private String scopeCorrelationId;
    private AuditLog shown;
    private List<AuditDiff.Row> shownDiff = List.of();

    public AuditView(AuditService auditService) {
        this.auditService = auditService;

        this.provider = DataProvider.fromCallbacks(
                query -> {
                    int limit = Math.max(1, query.getLimit());
                    var pageable = org.springframework.data.domain.PageRequest.of(
                            query.getOffset() / limit, limit,
                            org.springframework.data.domain.Sort.by(
                                    org.springframework.data.domain.Sort.Direction.DESC, "id"));
                    return auditService.search(filter(), pageable).stream();
                },
                query -> (int) auditService.count(filter()));

        addClassName("audit-view");
        addClassName("audit-scroll");
        setSizeFull();
        setPadding(false);
        setSpacing(false);
        getStyle().set("background",
                        "radial-gradient(1100px 380px at 8% -10%, rgba(21,101,192,.14), transparent 62%),"
                                + "radial-gradient(900px 340px at 96% 2%, rgba(142,36,170,.12), transparent 64%),"
                                + "linear-gradient(180deg,#f6f8fc,#eef2f8)")
                .set("overflow", "hidden");

        add(buildHeader());
        add(buildFilters());
        add(buildScopeRow());
        Component body = buildBody();
        add(body);
        expand(body);
    }

    @Override
    protected void onAttach(AttachEvent event) {
        super.onAttach(event);
        event.getUI().getPage().executeJs(
                "if(!document.getElementById('audit-css')){const s=document.createElement('style');"
                        + "s.id='audit-css';s.textContent=$0;document.head.appendChild(s);}", CSS);
    }

    // ------------------------------------------------------------------
    // Контекст перехода
    // ------------------------------------------------------------------

    @Override
    public void beforeEnter(BeforeEnterEvent event) {
        var params = event.getLocation().getQueryParameters().getParameters();
        String type = first(params.get("entityType"));
        String id = first(params.get("entityId"));
        scopeEntityId = null;
        scopeCorrelationId = null;
        if (type != null) entityTypeBox.setValue(type);
        if (id != null) {
            try {
                scopeEntityId = Long.valueOf(id.trim());
            } catch (NumberFormatException ex) {
                Notification.show("Некорректный entityId в адресе: " + id,
                        4000, Notification.Position.MIDDLE);
            }
        }
        refreshScope();
    }

    private static String first(List<String> values) {
        return values == null || values.isEmpty() ? null : values.get(0);
    }

    private Filter filter() {
        return new Filter(entityType(), scopeEntityId, action(), actor(),
                source(), scopeCorrelationId, fromTs(), toTs());
    }

    private void refreshScope() {
        String text;
        if (scopeCorrelationId != null) {
            text = "Вся операция · " + scopeCorrelationId;
        } else if (scopeEntityId != null) {
            text = "Только объект · " + nz(entityType()) + " #" + scopeEntityId;
        } else {
            text = "";
        }
        boolean scoped = !text.isEmpty();
        scopeLabel.setText(text);
        scopeLabel.setVisible(scoped);
        clearScopeBtn.setVisible(scoped);
        updateTotal();
        provider.refreshAll();
    }

    // ------------------------------------------------------------------
    // Шапка и фильтры
    // ------------------------------------------------------------------

    private Component buildHeader() {
        H2 title = new H2("Журнал аудита");
        title.getStyle().set("margin", "0").set("color", "#fff").set("font-size", "21px");
        Span sub = new Span("Кто, когда и что изменил · разбор сущности таблицей по полям");
        sub.getStyle().set("color", "rgba(255,255,255,.82)").set("font-size", "12px");
        VerticalLayout left = new VerticalLayout(title, sub);
        left.setPadding(false);
        left.setSpacing(false);

        totalLabel.getStyle().set("color", "#fff").set("font-weight", "700")
                .set("font-size", "13px").set("padding", "3px 12px")
                .set("border-radius", "999px").set("background", "rgba(255,255,255,.18)");

        Button excel = new Button("Excel · реестр", VaadinIcon.FILE_TABLE.create());
        excel.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        excel.setTooltipText("Выгрузить весь отфильтрованный журнал (до " + EXPORT_LIMIT + " записей)");
        excel.addClickListener(e -> exportRegistryExcel());

        Button refresh = new Button("Обновить", VaadinIcon.REFRESH.create());
        refresh.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        refresh.addClickListener(e -> {
            loadFilterDictionaries();
            updateTotal();
            provider.refreshAll();
        });
        for (Button b : List.of(excel, refresh)) {
            b.getElement().getStyle().set("color", "#fff");
        }

        HorizontalLayout right = new HorizontalLayout(totalLabel, excel, refresh);
        right.setAlignItems(FlexComponent.Alignment.CENTER);
        right.setSpacing(true);
        right.setPadding(false);

        HorizontalLayout bar = new HorizontalLayout(left, right);
        bar.setWidthFull();
        bar.setAlignItems(FlexComponent.Alignment.CENTER);
        bar.setJustifyContentMode(FlexComponent.JustifyContentMode.BETWEEN);
        bar.getStyle().set("padding", "14px 20px").set("flex", "none")
                .set("background", "linear-gradient(118deg,#0b2545 0%,#13315c 30%,"
                        + "#1565c0 58%,#6a1b9a 86%,#c2185b 100%)")
                .set("box-shadow", "0 8px 26px rgba(11,37,69,.26)");
        return bar;
    }

    private Component buildFilters() {
        for (ComboBox<String> box : List.of(entityTypeBox, actorBox)) {
            box.setAllowCustomValue(true);
            box.setClearButtonVisible(true);
        }
        actionBox.setClearButtonVisible(true);
        sourceBox.setClearButtonVisible(true);
        sourceBox.setTooltipText("UI / REST / IMPORT / SYSTEM");
        entityTypeBox.setWidth("150px");
        actionBox.setWidth("130px");
        actorBox.setWidth("150px");
        sourceBox.setWidth("130px");
        fromDate.setWidth("140px");
        toDate.setWidth("140px");
        loadFilterDictionaries();

        Runnable apply = () -> {
            updateTotal();
            provider.refreshAll();
        };
        entityTypeBox.addValueChangeListener(e -> apply.run());
        actionBox.addValueChangeListener(e -> apply.run());
        actorBox.addValueChangeListener(e -> apply.run());
        sourceBox.addValueChangeListener(e -> apply.run());
        fromDate.addValueChangeListener(e -> apply.run());
        toDate.addValueChangeListener(e -> apply.run());

        HorizontalLayout row = new HorizontalLayout(
                entityTypeBox, actionBox, actorBox, sourceBox, fromDate, toDate);
        row.setWidthFull();
        row.setPadding(false);
        row.setAlignItems(FlexComponent.Alignment.END);
        row.getStyle().set("gap", "10px").set("padding", "10px 16px 4px")
                .set("flex", "none").set("flex-wrap", "wrap");
        return row;
    }

    private Component buildScopeRow() {
        scopeLabel.getStyle().set("color", "#1565c0").set("font-weight", "700")
                .set("font-size", "12px").set("padding", "2px 10px")
                .set("border-radius", "999px").set("background", "rgba(21,101,192,.10)");
        scopeLabel.setVisible(false);
        clearScopeBtn.addThemeVariants(ButtonVariant.LUMO_TERTIARY_INLINE, ButtonVariant.LUMO_SMALL);
        clearScopeBtn.setVisible(false);
        clearScopeBtn.addClickListener(e -> {
            scopeEntityId = null;
            scopeCorrelationId = null;
            refreshScope();
        });
        HorizontalLayout row = new HorizontalLayout(scopeLabel, clearScopeBtn);
        row.setPadding(false);
        row.setSpacing(true);
        row.setAlignItems(FlexComponent.Alignment.CENTER);
        row.setWidthFull();
        row.getStyle().set("padding", "0 16px 6px").set("flex", "none");
        return row;
    }

    // ------------------------------------------------------------------
    // Тело: журнал слева, разбор справа
    // ------------------------------------------------------------------

    private Component buildBody() {
        buildGrid();
        Div left = new Div(grid);
        left.setSizeFull();
        left.getStyle().set("display", "flex").set("flex-direction", "column")
                .set("min-height", "0").set("background", "#fff")
                .set("border-radius", "14px").set("border", "1px solid #dbe3ee")
                .set("box-shadow", "0 10px 28px rgba(15,33,55,.08)").set("overflow", "hidden");
        grid.getStyle().set("flex", "1 1 auto").set("min-height", "0");

        Component right = buildDetailPanel();

        SplitLayout split = new SplitLayout(left, right);
        split.setSizeFull();
        split.setSplitterPosition(44);
        split.getStyle().set("padding", "0 16px 14px").set("min-height", "0");
        return split;
    }

    private void buildGrid() {
        grid.setSizeFull();
        grid.addClassName("audit-grid");
        grid.addThemeVariants(GridVariant.LUMO_COMPACT, GridVariant.LUMO_NO_BORDER);
        grid.setSelectionMode(Grid.SelectionMode.SINGLE);

        grid.addColumn(a -> a.getTimestamp() != null ? TS_SHORT.format(a.getTimestamp()) : "—")
                .setHeader("Время").setWidth("132px").setFlexGrow(0).setResizable(true);
        grid.addComponentColumn(a -> chip(nz(a.getActor()).isEmpty() ? "system" : a.getActor(),
                        "#37474f", "rgba(84,110,122,.12)"))
                .setHeader("Пользователь").setWidth("120px").setFlexGrow(0);
        grid.addComponentColumn(a -> sourceChip(a.getSource()))
                .setHeader("Источник").setWidth("96px").setFlexGrow(0);
        grid.addComponentColumn(a -> actionChip(a.getAction()))
                .setHeader("Действие").setWidth("104px").setFlexGrow(0);
        grid.addColumn(a -> {
            String base = nz(a.getEntityType())
                    + (a.getEntityId() != null ? " #" + a.getEntityId() : "");
            String name = a.getEntityName();
            return name == null || name.isBlank() ? base : base + " · " + name;
        }).setHeader("Объект").setFlexGrow(2).setResizable(true);
        grid.setPartNameGenerator(this::rowPart);
        grid.setDataProvider(provider);
        grid.asSingleSelect().addValueChangeListener(e -> renderDetail(e.getValue()));
        updateTotal();
    }

    private String rowPart(AuditLog a) {
        String act = nz(a.getAction()).toUpperCase(Locale.ROOT);
        return switch (act) {
            case "CREATE" -> "a-act-create";
            case "UPDATE" -> "a-act-update";
            case "DELETE" -> "a-act-delete";
            case "ACK" -> "a-act-ack";
            default -> null;
        };
    }

    private Component buildDetailPanel() {
        detailTitle.getStyle().set("font-size", "15px").set("font-weight", "700").set("color", "#0f2137");
        detailSub.getStyle().set("font-size", "11px").set("color", "#5d6f85");
        VerticalLayout titles = new VerticalLayout(detailTitle, detailSub);
        titles.setPadding(false);
        titles.setSpacing(false);

        onlyChanged.setValue(true);
        onlyChanged.setTooltipText("Скрыть поля, которые не менялись");
        onlyChanged.addValueChangeListener(e -> paintDiff());
        onlyChanged.getStyle().set("font-size", "11px");

        fieldSearch.setPlaceholder("Поиск поля…");
        fieldSearch.setPrefixComponent(VaadinIcon.SEARCH.create());
        fieldSearch.setClearButtonVisible(true);
        fieldSearch.setValueChangeMode(ValueChangeMode.LAZY);
        fieldSearch.setWidth("160px");
        fieldSearch.addValueChangeListener(e -> paintDiff());

        copyBtn.addThemeVariants(ButtonVariant.LUMO_TERTIARY_INLINE, ButtonVariant.LUMO_SMALL);
        copyBtn.setTooltipText("Скопировать список изменённых полей");
        copyBtn.addClickListener(e -> copyDiff());
        entityExcelBtn.addThemeVariants(ButtonVariant.LUMO_TERTIARY_INLINE, ButtonVariant.LUMO_SMALL);
        entityExcelBtn.setTooltipText("Выгрузить разбор сущности в Excel (те же пять колонок)");
        entityExcelBtn.addClickListener(e -> exportEntityExcel());
        wholeOpBtn.addThemeVariants(ButtonVariant.LUMO_TERTIARY_INLINE, ButtonVariant.LUMO_SMALL);
        wholeOpBtn.addClickListener(e -> {
            if (shown != null && shown.getCorrelationId() != null) {
                scopeCorrelationId = shown.getCorrelationId();
                scopeEntityId = null;
                refreshScope();
            }
        });

        diffSummary.getStyle().set("font-size", "11px").set("color", "#5d6f85");

        HorizontalLayout tools = new HorizontalLayout(onlyChanged, fieldSearch,
                copyBtn, entityExcelBtn, wholeOpBtn);
        tools.setAlignItems(FlexComponent.Alignment.CENTER);
        tools.setPadding(false);
        tools.getStyle().set("gap", "8px").set("flex-wrap", "wrap");

        Div head = new Div(titles, diffSummary, tools);
        head.getStyle().set("display", "flex").set("flex-direction", "column").set("gap", "6px")
                .set("padding", "12px 14px").set("flex", "none")
                .set("border-bottom", "1px solid #dbe3ee")
                .set("background", "linear-gradient(180deg,#ffffff,#f4f7fc)");

        content.getStyle().set("display", "flex").set("flex-direction", "column").set("gap", "10px")
                .set("padding", "12px 14px").set("flex", "1 1 auto").set("min-height", "0")
                .set("overflow", "hidden");

        buildDiffGrid();

        Div panel = new Div(head, content);
        panel.setSizeFull();
        panel.getStyle().set("display", "flex").set("flex-direction", "column")
                .set("min-height", "0").set("background", "#fff")
                .set("border-radius", "14px").set("border", "1px solid #dbe3ee")
                .set("box-shadow", "0 10px 28px rgba(15,33,55,.08)").set("overflow", "hidden");
        renderDetail(null);
        return panel;
    }

    /**
     * Таблица разбора сущности: ID сущности · Название поля · Было · Стало · Дата и время.
     * Строки подсвечены по типу изменения; значения переносятся и скроллятся внутри ячейки.
     */
    private void buildDiffGrid() {
        diffGrid.setSizeFull();
        diffGrid.addClassName("audit-diffgrid");
        diffGrid.addThemeVariants(GridVariant.LUMO_COMPACT, GridVariant.LUMO_NO_BORDER,
                GridVariant.LUMO_ROW_STRIPES);
        diffGrid.setSelectionMode(Grid.SelectionMode.NONE);

        diffGrid.addColumn(DiffVm::entityId)
                .setHeader("ID сущности").setWidth("120px").setFlexGrow(0).setResizable(true);
        diffGrid.addComponentColumn(this::fieldCell)
                .setHeader("Название поля").setFlexGrow(1).setResizable(true);
        diffGrid.addComponentColumn(vm -> valueCell(vm.before(), vm.kind(), true))
                .setHeader("Было").setFlexGrow(2).setResizable(true);
        diffGrid.addComponentColumn(vm -> valueCell(vm.after(), vm.kind(), false))
                .setHeader("Стало").setFlexGrow(2).setResizable(true);
        diffGrid.addColumn(DiffVm::ts)
                .setHeader("Дата и время").setWidth("160px").setFlexGrow(0).setResizable(true);

        diffGrid.setPartNameGenerator(vm -> switch (vm.kind()) {
            case CHANGED -> "d-changed";
            case ADDED -> "d-added";
            case REMOVED -> "d-removed";
            case SAME -> "d-same";
        });
        diffGrid.getStyle().set("flex", "1 1 auto").set("min-height", "0");
    }

    private Component fieldCell(DiffVm vm) {
        VerticalLayout v = new VerticalLayout();
        v.setPadding(false);
        v.setSpacing(false);
        HorizontalLayout top = new HorizontalLayout();
        top.setPadding(false);
        top.setSpacing(true);
        top.setAlignItems(FlexComponent.Alignment.CENTER);
        Span label = new Span(vm.field());
        label.getStyle().set("font-weight", "700").set("font-size", "12px").set("color", "#263238");
        top.add(label);
        Span badge = new Span(AuditDiff.status(vm.kind()));
        badge.addClassName("audit-chip");
        styleBadge(badge, vm.kind());
        top.add(badge);
        Span key = new Span(vm.key());
        key.getStyle().set("font-size", "10px").set("color", "#90a4ae")
                .set("font-family", "var(--lumo-font-family-mono,monospace)");
        key.getElement().setAttribute("title", vm.key());
        v.add(top, key);
        return v;
    }

    private Component valueCell(String v, AuditDiff.Kind kind, boolean before) {
        Div d = new Div();
        d.addClassName("audit-scroll");
        d.setText(v == null || v.isBlank() ? "—" : v);
        boolean isNull = v == null || v.isBlank() || "— не задано".equals(v);
        d.getStyle().set("white-space", "pre-wrap").set("word-break", "break-word")
                .set("overflow-wrap", "anywhere")
                .set("font-family", "var(--lumo-font-family-mono,monospace)")
                .set("font-size", "12px").set("line-height", "18px")
                .set("max-height", "180px").set("overflow-y", "auto").set("padding", "2px 0")
                .set("color", isNull ? "#b0bec5"
                        : kind == AuditDiff.Kind.SAME ? "#546e7a"
                        : before ? "#8e2020" : "#1b5e20");
        return d;
    }

    private static void styleBadge(Span badge, AuditDiff.Kind kind) {
        switch (kind) {
            case CHANGED -> badge.getStyle().set("color", "#e65100").set("background", "rgba(239,108,0,.14)");
            case ADDED -> badge.getStyle().set("color", "#1b5e20").set("background", "rgba(46,125,50,.14)");
            case REMOVED -> badge.getStyle().set("color", "#8e2020").set("background", "rgba(198,40,40,.12)");
            case SAME -> badge.getStyle().set("color", "#607d8b").set("background", "rgba(96,125,139,.12)");
        }
    }

    // ------------------------------------------------------------------
    // Панель подробностей
    // ------------------------------------------------------------------

    private void renderDetail(AuditLog a) {
        shown = a;
        content.removeAll();
        if (a == null) {
            shownDiff = List.of();
            diffGrid.setItems(List.of());
            detailTitle.setText("Разбор изменения");
            detailSub.setText("Выберите запись журнала слева");
            diffSummary.setText("");
            for (Component c : List.of(copyBtn, entityExcelBtn, wholeOpBtn, onlyChanged, fieldSearch)) {
                c.setVisible(false);
            }
            Icon icon = VaadinIcon.TABLE.create();
            icon.setSize("44px");
            icon.getStyle().set("color", "#b0bec5");
            Span hint = new Span("Здесь появится таблица: ID сущности · название поля · "
                    + "было · стало · дата и время. Изменённые строки подсвечены.");
            hint.getStyle().set("font-size", "12px").set("max-width", "340px");
            Div empty = new Div(icon, hint);
            empty.addClassName("audit-empty");
            content.add(empty);
            return;
        }

        String name = a.getEntityName();
        detailTitle.setText(nz(a.getEntityType())
                + (a.getEntityId() != null ? " #" + a.getEntityId() : "")
                + (name == null || name.isBlank() ? "" : " · " + name));
        detailSub.setText((a.getTimestamp() != null ? TS_FMT.format(a.getTimestamp()) : "—")
                + " · " + (nz(a.getActor()).isEmpty() ? "system" : a.getActor()));

        for (Component c : List.of(copyBtn, entityExcelBtn, onlyChanged, fieldSearch)) {
            c.setVisible(true);
        }
        wholeOpBtn.setVisible(a.getCorrelationId() != null && !a.getCorrelationId().isBlank());
        fieldSearch.clear();

        content.add(metaBlock(a));
        content.add(diffGrid);
        shownDiff = AuditDiff.diff(a.getOldValue(), a.getNewValue());
        diffSummary.setText(summaryText(shownDiff));
        paintDiff();
    }

    private Component metaBlock(AuditLog a) {
        Div box = new Div();
        box.addClassName("audit-meta");
        addMeta(box, "Действие", actionChip(a.getAction()));
        addMeta(box, "Источник", sourceChip(a.getSource()));
        addMeta(box, "Имя на момент операции",
                text(nz(a.getEntityName()).isEmpty() ? "—" : a.getEntityName()));
        addMeta(box, "Операция", text(nz(a.getCorrelationId()).isEmpty() ? "—" : a.getCorrelationId()));
        return box;
    }

    private void addMeta(Div box, String label, Component value) {
        Span k = new Span(label);
        k.getStyle().set("color", "#5d6f85").set("font-weight", "600");
        Div v = new Div(value);
        v.getStyle().set("min-width", "0").set("word-break", "break-word");
        box.add(k, v);
    }

    private static Span text(String s) {
        Span v = new Span(s);
        v.getStyle().set("color", "#12263f");
        return v;
    }

    private static String summaryText(List<AuditDiff.Row> rows) {
        if (rows.isEmpty()) return "Состояния не записаны";
        long added = rows.stream().filter(r -> r.kind() == AuditDiff.Kind.ADDED).count();
        long removed = rows.stream().filter(r -> r.kind() == AuditDiff.Kind.REMOVED).count();
        long edited = rows.stream().filter(r -> r.kind() == AuditDiff.Kind.CHANGED).count();
        long truncated = rows.stream().filter(AuditDiff.Row::truncated).count();
        return "Строк разбора: " + rows.size() + " · изменено " + edited
                + " · добавлено " + added + " · удалено " + removed
                + (truncated > 0 ? " · обрезано рекордером " + truncated : "");
    }

    /** Наполняет таблицу разбора с учётом фильтра «только изменённые» и поиска поля. */
    private void paintDiff() {
        List<DiffVm> vms = new ArrayList<>();
        if (shown == null) {
            diffGrid.setItems(vms);
            return;
        }
        String q = fieldSearch.getValue() == null ? "" : fieldSearch.getValue().trim().toLowerCase();
        boolean filter = Boolean.TRUE.equals(onlyChanged.getValue());
        String ts = shown.getTimestamp() != null ? TS_FMT.format(shown.getTimestamp()) : "—";
        String entId = nz(shown.getEntityType())
                + (shown.getEntityId() != null ? " #" + shown.getEntityId() : "");
        for (AuditDiff.Row r : shownDiff) {
            if (filter && r.kind() == AuditDiff.Kind.SAME) continue;
            if (!q.isEmpty()
                    && !r.key().toLowerCase(Locale.ROOT).contains(q)
                    && !AuditDiff.label(r.key()).toLowerCase(Locale.ROOT).contains(q)) continue;
            vms.add(new DiffVm(entId, AuditDiff.label(r.key()), r.key(),
                    AuditDiff.display(r.key(), r.before()),
                    AuditDiff.display(r.key(), r.after()), ts, r.kind()));
        }
        diffGrid.setItems(vms);
    }

    // ------------------------------------------------------------------
    // Чипы
    // ------------------------------------------------------------------

    private static Span chip(String text, String fg, String bg) {
        Span s = new Span(text);
        s.addClassName("audit-chip");
        s.getStyle().set("color", fg).set("background", bg);
        return s;
    }

    private static Span actionChip(String action) {
        String a = nz(action).toUpperCase(Locale.ROOT);
        return switch (a) {
            case "CREATE" -> chip("СОЗДАНИЕ", "#1b5e20", "rgba(46,125,50,.14)");
            case "UPDATE" -> chip("ИЗМЕНЕНИЕ", "#0d47a1", "rgba(21,101,192,.14)");
            case "DELETE" -> chip("УДАЛЕНИЕ", "#8e2020", "rgba(198,40,40,.14)");
            case "ACK" -> chip("КВИТ.", "#e65100", "rgba(239,108,0,.16)");
            case "" -> chip("—", "#546e7a", "rgba(84,110,122,.12)");
            default -> chip(a, "#37474f", "rgba(84,110,122,.14)");
        };
    }

    private static Span sourceChip(String source) {
        String s = nz(source).toUpperCase(Locale.ROOT);
        return switch (s) {
            case "UI" -> chip("UI", "#0d47a1", "rgba(21,101,192,.14)");
            case "REST" -> chip("REST", "#006064", "rgba(0,131,143,.16)");
            case "IMPORT" -> chip("IMPORT", "#6a1b9a", "rgba(142,36,170,.14)");
            case "SYSTEM" -> chip("SYSTEM", "#455a64", "rgba(84,110,122,.14)");
            case "" -> chip("—", "#90a4ae", "rgba(144,164,174,.14)");
            default -> chip(s, "#37474f", "rgba(84,110,122,.14)");
        };
    }

    // ------------------------------------------------------------------
    // Отчёт и выгрузка
    // ------------------------------------------------------------------

    private void copyDiff() {
        if (shown == null) return;
        StringBuilder b = new StringBuilder();
        b.append(nz(shown.getEntityType()))
                .append(shown.getEntityId() != null ? " #" + shown.getEntityId() : "")
                .append(shown.getEntityName() != null ? " · " + shown.getEntityName() : "")
                .append('\n')
                .append(shown.getTimestamp() != null ? TS_FMT.format(shown.getTimestamp()) : "—")
                .append(" · ").append(nz(shown.getActor()))
                .append(" · ").append(nz(shown.getSource())).append("\n\n");
        int n = 0;
        for (AuditDiff.Row r : shownDiff) {
            if (r.kind() == AuditDiff.Kind.SAME) continue;
            b.append(AuditDiff.label(r.key())).append(" [").append(r.key()).append("]\n")
                    .append("  было:  ").append(oneLine(AuditDiff.display(r.key(), r.before()))).append('\n')
                    .append("  стало: ").append(oneLine(AuditDiff.display(r.key(), r.after()))).append('\n');
            n++;
        }
        if (n == 0) b.append("Различий нет\n");
        getUI().ifPresent(ui -> ui.getPage()
                .executeJs("navigator.clipboard.writeText($0)", b.toString()));
        Notification.show("Скопировано изменённых полей: " + n,
                2500, Notification.Position.BOTTOM_END);
    }

    private static String oneLine(String s) {
        return s == null ? "—" : s.replace('\n', ' ');
    }

    private void exportRegistryExcel() {
        var pageable = org.springframework.data.domain.PageRequest.of(0, EXPORT_LIMIT,
                org.springframework.data.domain.Sort.by(
                        org.springframework.data.domain.Sort.Direction.DESC, "id"));
        List<AuditLog> rows = auditService.search(filter(), pageable).getContent();
        if (rows.isEmpty()) {
            Notification.show("Нет записей для выгрузки", 2500, Notification.Position.BOTTOM_END);
            return;
        }
        byte[] xlsx = AuditXlsxWriter.registry(rows);
        String name = "audit-registry-" + LocalDateTime.now().format(
                DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + ".xlsx";
        downloadBlob(xlsx, name, XLSX_MIME);
        Notification.show("Excel: записей " + rows.size()
                        + (rows.size() >= EXPORT_LIMIT ? " (потолок " + EXPORT_LIMIT + ")" : ""),
                3000, Notification.Position.BOTTOM_END);
    }

    private void exportEntityExcel() {
        if (shown == null) return;
        byte[] xlsx = AuditXlsxWriter.entity1(shown);
        String base = nz(shown.getEntityType()).replaceAll("[^A-Za-z0-9._-]", "_");
        String name = "audit-" + (base.isEmpty() ? "entity" : base)
                + (shown.getEntityId() != null ? "-" + shown.getEntityId() : "")
                + "-" + (shown.getId() != null ? shown.getId() : "x") + ".xlsx";
        downloadBlob(xlsx, name, XLSX_MIME);
        Notification.show("Excel: разбор сущности выгружен", 2500, Notification.Position.BOTTOM_END);
    }

    private void downloadBlob(byte[] bytes, String filename, String mime) {
        String base64 = Base64.getEncoder().encodeToString(bytes);
        getUI().ifPresent(ui -> ui.getPage().executeJs(
                "const bin = atob($0);"
                        + "const buf = new Uint8Array(bin.length);"
                        + "for (let i = 0; i < bin.length; i++) { buf[i] = bin.charCodeAt(i); }"
                        + "const url = URL.createObjectURL(new Blob([buf], { type: $2 }));"
                        + "const a = document.createElement('a');"
                        + "a.href = url; a.download = $1; a.style.display = 'none';"
                        + "document.body.appendChild(a); a.click();"
                        + "setTimeout(() => { URL.revokeObjectURL(url); a.remove(); }, 1000);",
                base64, filename, mime));
    }

    // ------------------------------------------------------------------

    private void loadFilterDictionaries() {
        try {
            entityTypeBox.setItems(auditService.distinctEntityTypes());
            actionBox.setItems(auditService.distinctActions());
            actorBox.setItems(auditService.distinctActors());
            sourceBox.setItems(auditService.distinctSources());
        } catch (Exception ignore) {
            // пустая таблица при первом запуске — словари появятся позже
        }
    }

    private void updateTotal() {
        try {
            totalLabel.setText("Записей: " + auditService.count(filter()));
        } catch (Exception ignore) {
            totalLabel.setText("");
        }
    }

    private String entityType() { return trimToNull(entityTypeBox.getValue()); }
    private String action()     { return trimToNull(actionBox.getValue()); }
    private String actor()      { return trimToNull(actorBox.getValue()); }
    private String source()     { return trimToNull(sourceBox.getValue()); }

    /** to — ЭКСКЛЮЗИВНО: выбранный день включается целиком (next day 00:00). */
    private LocalDateTime fromTs() {
        return fromDate.getValue() != null ? fromDate.getValue().atStartOfDay() : null;
    }

    private LocalDateTime toTs() {
        return toDate.getValue() != null ? toDate.getValue().plusDays(1).atStartOfDay() : null;
    }

    private static String trimToNull(String v) {
        return v == null || v.isBlank() ? null : v.trim();
    }

    private static String nz(String s) { return s == null ? "" : s; }
}