package com.opcproxy.ui.views;

import com.opcproxy.calc.CalcDependencyValidator;
import com.opcproxy.core.Quality;
import com.opcproxy.csv.CsvTagService;
import com.opcproxy.history.HistoryQueryService;
import com.opcproxy.opcda.OpcDaConnectionManager;
import com.opcproxy.opcda.async.OpcDaExecutorService;
import com.opcproxy.persistence.entity.HierarchyNode;
import com.opcproxy.persistence.entity.OpcDaConnection;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.enums.DataType;
import com.opcproxy.persistence.enums.HierarchyNodeType;
import com.opcproxy.persistence.repository.IntervalProfileRepository;
import com.opcproxy.persistence.repository.OpcDaConnectionRepository;
import com.opcproxy.tags.TagAttributesConfig;
import com.opcproxy.tags.TagRegistry;
import com.opcproxy.ui.MainLayout;
import com.opcproxy.ui.TagValueFormatter;
import com.opcproxy.ui.UiPollRegistry;
import com.opcproxy.ui.components.ClientDownload;
import com.opcproxy.ui.components.ViewHeader;
import com.opcproxy.ui.dto.HierarchyNodeDto;
import com.opcproxy.ui.services.ConnectionService;
import com.opcproxy.ui.services.HierarchyService;
import com.opcproxy.ui.services.TagConfigBroadcaster;
import com.opcproxy.ui.services.TagService;
import com.vaadin.flow.component.AttachEvent;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.DetachEvent;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.confirmdialog.ConfirmDialog;
import com.vaadin.flow.component.contextmenu.ContextMenu;
import com.vaadin.flow.component.details.Details;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.formlayout.FormLayout;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.grid.GridVariant;
import com.vaadin.flow.component.grid.contextmenu.GridContextMenu;
import com.vaadin.flow.component.grid.contextmenu.GridMenuItem;
import com.vaadin.flow.component.html.Hr;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.Icon;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.splitlayout.SplitLayout;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.component.treegrid.TreeGrid;
import com.vaadin.flow.component.upload.Upload;
import com.vaadin.flow.data.provider.ListDataProvider;
import com.vaadin.flow.data.provider.hierarchy.TreeData;
import com.vaadin.flow.data.provider.hierarchy.TreeDataProvider;
import com.vaadin.flow.data.value.ValueChangeMode;
import com.vaadin.flow.router.PageTitle;
import com.vaadin.flow.router.Route;
import com.vaadin.flow.server.streams.UploadHandler;
import com.vaadin.flow.shared.Registration;
import com.vaadin.flow.spring.security.VaadinAwareSecurityContextHolderStrategy;
import com.vaadin.flow.theme.lumo.LumoUtility;
import jakarta.annotation.security.PermitAll;
import lombok.extern.slf4j.Slf4j;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * «По структуре завода»: дерево · теги ветви · карточка.
 * Самодостаточный экран (не делит компоненты с MasterDetailView).
 *
 * <p>Инварианты загрузки:
 * <ul>
 *   <li>{@link #reloadTree()} — ЕДИНСТВЕННАЯ точка чтения БД за цикл
 *       (узлы + снапшот тегов), считает счётчики и перестраивает дерево;</li>
 *   <li>{@link #reloadTags()} — только применение снапшота к таблице,
 *       без БД и без пересчёта счётчиков (по мини-ТЗ счётчики не зависят
 *       от фильтров таблицы);</li>
 *   <li>{@link #reloadAll()} — полный цикл после мутаций.</li>
 * </ul>
 *
 * <p>Сводку под деревом пишет ТОЛЬКО {@link #updateTreeSummary()} по числу
 * видимых узлов: раньше rebuildTree() писал видимые, а reloadTags() — все,
 * и после поиска число скакало.
 */
@Slf4j
@PageTitle("Структура завода")
@Route(value = "plant", layout = MainLayout.class)
@PermitAll
public class PlantStructureView extends VerticalLayout {

    private static final int EXPAND_LEVELS = 2;
    private static final long ALL_ID = -2L;
    private static final long UNASSIGNED_ID = -1L;
    private static final int MAX_DEPTH = 64;
    /** Троттлинг полного цикла при шторме config-событий. */
    private static final long RELOAD_THROTTLE_MS = 1500;
    /** Троттлинг пересчёта счётчиков в poll (качество меняется постоянно). */
    private static final long COUNTERS_REFRESH_MS = 3000;

    private static final DateTimeFormatter TS =
            DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss");

    private enum Kind { ALL, NODE, UNASSIGNED }

    private record Sel(Kind kind, Long id) {
        static Sel all() { return new Sel(Kind.ALL, ALL_ID); }
        static Sel unassigned() { return new Sel(Kind.UNASSIGNED, UNASSIGNED_ID); }
        static Sel node(Long id) { return new Sel(Kind.NODE, id); }
    }

    private record Cnt(int total, int good, int bad, int alarms) {
        static final Cnt ZERO = new Cnt(0, 0, 0, 0);
    }

    private final transient HierarchyService hierarchyService;
    private final transient TagService tagService;
    private final transient TagRegistry tagRegistry;
    private final transient ConnectionService connectionService;
    private final transient HistoryQueryService historyQueryService;
    private final transient TagConfigBroadcaster broadcaster;
    private final transient CsvTagService csvTagService;
    private final transient OpcDaConnectionManager connectionManager;
    private final transient OpcDaExecutorService executor;
    private final TagDialog tagDialog;

    // ---- мастер ----
    private final TextField treeSearch = new TextField();
    private final Checkbox showCategories = new Checkbox("Категории");
    private final Span treeSummary = new Span();
    private final TreeGrid<HierarchyNodeDto> tree = new TreeGrid<>();

    // ---- центр ----
    private final Span context = new Span();
    private final TextField tagSearch = new TextField();
    private final ComboBox<OpcDaConnection> serverFilter = new ComboBox<>();
    private final ComboBox<DataType> typeFilter = new ComboBox<>();
    private final ComboBox<String> qualityFilter = new ComboBox<>();
    private final Checkbox includeSub = new Checkbox("Вложенные");
    /** Фильтр по маршруту публикации: UA / MQTT / никуда / везде. */
    private final ComboBox<String> pubFilter = new ComboBox<>();
    private final Grid<Tag> grid = new Grid<>();
    private final ListDataProvider<Tag> gridProvider =
            new ListDataProvider<>(new ArrayList<>());

    // ---- перемещение ----
    private final ComboBox<HierarchyNodeDto> moveTargetBox = new ComboBox<>();
    private final Button applyMoveBtn = new Button("Применить");
    private final Button bulkMoveBtn = new Button("Массовое перемещение…");
    private boolean suppressMoveSelection;
    private List<HierarchyNodeDto> moveItems = List.of();

    // ---- карточка ----
    private final VerticalLayout cardPanel = new VerticalLayout();
    private Span cardValue;
    private Span cardQuality;
    private Span cardTime;
    private Span cardAlarm;

    // ---- состояние ----
    private List<HierarchyNodeDto> nodes = List.of();
    private Map<Long, HierarchyNodeDto> byId = Map.of();
    private Map<Long, Long> parentOf = Map.of();
    private Map<Long, Cnt> counters = Map.of();
    private Cnt unassigned = Cnt.ZERO;
    private Cnt all = Cnt.ZERO;
    private List<Tag> snapshot = List.of();
    private Sel selection = Sel.all();
    private Tag selectedTag;
    private boolean suppressTreeSelection;
    private volatile boolean dirty;
    private volatile long lastReloadAt;
    private volatile long lastCountersAt;
    /** Число узлов, видимых после фильтра категорий/поиска (для сводки). */
    private int visibleNodeCount;
    /** Кэш поддеревьев на цикл загрузки: subtree() звался на каждый ПКМ. */
    private final Map<Long, Set<Long>> subtreeCache = new HashMap<>();
    private Registration poll;
    private Runnable unsubscribe;

    private final Map<Long, Span> valueSpans = new ConcurrentHashMap<>();
    private final Map<Long, DataType> valueTypes = new ConcurrentHashMap<>();
    /** Подпись (текст+цвет) последней отрисовки Span — poll шлёт только дифф. */
    private final Map<Long, String> spanSignature = new ConcurrentHashMap<>();

    public PlantStructureView(HierarchyService hierarchyService,
                              TagService tagService,
                              TagRegistry tagRegistry,
                              ConnectionService connectionService,
                              HistoryQueryService historyQueryService,
                              TagConfigBroadcaster broadcaster,
                              OpcDaConnectionRepository connectionRepository,
                              IntervalProfileRepository profileRepository,
                              CalcDependencyValidator calcValidator,
                              CsvTagService csvTagService,
                              OpcDaConnectionManager connectionManager,
                              OpcDaExecutorService executor) {
        this.hierarchyService = hierarchyService;
        this.tagService = tagService;
        this.tagRegistry = tagRegistry;
        this.connectionService = connectionService;
        this.historyQueryService = historyQueryService;
        this.broadcaster = broadcaster;
        this.csvTagService = csvTagService;
        this.connectionManager = connectionManager;
        this.executor = executor;
        this.tagDialog = new TagDialog(tagService, connectionRepository, calcValidator,
                this::reloadAll, profileRepository, hierarchyService);

        compact(this);
        setSizeFull();
        setPadding(false);
        setSpacing(false);

        add(header());
        Component body = buildBody();
        add(body);
        expand(body);

        // Один проход загрузки: reloadTree грузит узлы+снапшот и считает счётчики,
        // reloadTags только применяет. Раньше оба звали findAll()+computeCounters().
        reloadAll();
    }

    /** Полный цикл: чтение БД → счётчики → дерево → таблица. */
    private void reloadAll() {
        reloadTree();
        reloadTags();
        lastCountersAt = System.currentTimeMillis();
    }

    private static void compact(Component c) {
        c.getElement().getStyle()
                .set("--lumo-size-xs", "18px")
                .set("--lumo-size-s", "22px")
                .set("--lumo-size-m", "28px")
                .set("--lumo-font-size-xs", "11px")
                .set("--lumo-font-size-s", "12px")
                .set("--lumo-font-size-m", "13px")
                .set("--lumo-space-xs", "3px")
                .set("--lumo-space-s", "6px");
    }

    private Component header() {
        return new ViewHeader(ViewHeader.Mode.PLANT);
    }

    private Component buildBody() {
        SplitLayout inner = new SplitLayout(centerPanel(), rightPanel());
        inner.setSizeFull();
        inner.setSplitterPosition(66);
        SplitLayout outer = new SplitLayout(leftPanel(), inner);
        outer.setSizeFull();
        outer.setSplitterPosition(25);
        return outer;
    }

    // ================= левая панель =================

    private Component leftPanel() {
        treeSearch.setPlaceholder("Найти завод или объект…");
        treeSearch.setPrefixComponent(VaadinIcon.SEARCH.create());
        treeSearch.setClearButtonVisible(true);
        treeSearch.setValueChangeMode(ValueChangeMode.LAZY);
        treeSearch.setWidthFull();
        treeSearch.addValueChangeListener(e -> {
            rebuildTree();
            reloadTags();
        });

        Button editor = new Button(VaadinIcon.SITEMAP.create(),
                e -> getUI().ifPresent(ui -> ui.navigate(HierarchyView.class)));
        editor.addThemeVariants(ButtonVariant.LUMO_TERTIARY_INLINE, ButtonVariant.LUMO_SMALL);
        editor.setTooltipText("Редактор структуры предприятия");

        HorizontalLayout searchRow = new HorizontalLayout(treeSearch, editor);
        searchRow.setWidthFull();
        searchRow.setPadding(false);
        searchRow.setAlignItems(FlexComponent.Alignment.CENTER);
        searchRow.expand(treeSearch);

        showCategories.setValue(true);
        showCategories.setTooltipText("Категории — логические группы сигналов; "
                + "отключите, чтобы не засорять общую структуру");
        showCategories.addValueChangeListener(e -> {
            rebuildTree();
            reloadTags();
        });

        treeSummary.addClassNames(LumoUtility.FontSize.XSMALL, LumoUtility.TextColor.SECONDARY);

        tree.setSizeFull();
        tree.addThemeVariants(GridVariant.LUMO_COMPACT, GridVariant.LUMO_NO_BORDER);
        tree.addHierarchyColumn(HierarchyNodeDto::name)
                .setHeader("Объект").setFlexGrow(2).setResizable(true);
        tree.addColumn(d -> String.valueOf(cntOf(d).total()))
                .setHeader("Всего").setWidth("62px").setFlexGrow(0);
        tree.addComponentColumn(d -> num(cntOf(d).good(), "var(--lumo-success-color)"))
                .setHeader("Good").setWidth("58px").setFlexGrow(0);
        tree.addComponentColumn(d -> num(cntOf(d).bad(), "var(--lumo-error-color)"))
                .setHeader("Bad").setWidth("52px").setFlexGrow(0);
        tree.addComponentColumn(d -> num(cntOf(d).alarms(), "#e53935"))
                .setHeader("Алармы").setWidth("66px").setFlexGrow(0);
        tree.addComponentColumn(this::nodeMenu)
                .setHeader("⋯").setWidth("48px").setFlexGrow(0);
        tree.setSelectionMode(Grid.SelectionMode.SINGLE);
        tree.asSingleSelect().addValueChangeListener(e -> {
            if (suppressTreeSelection) return;
            HierarchyNodeDto d = e.getValue();
            selection = d == null ? Sel.all() : selOf(d);
            reloadTags();
        });
        installTreeContextMenu();

        VerticalLayout p = new VerticalLayout(searchRow, showCategories, treeSummary, tree);
        p.setPadding(false);
        p.setSpacing(false);
        p.setSizeFull();
        p.getStyle().set("padding", "6px");
        p.expand(tree);
        return p;
    }

    /**
     * Меню узла (кнопка ⋯). Экспорт и заморозка доступны и на виртуальных узлах;
     * изменение структуры — только на реальных и при правах.
     */
    private Button nodeMenu(HierarchyNodeDto d) {
        Button b = new Button(VaadinIcon.ELLIPSIS_DOTS_V.create());
        b.addThemeVariants(ButtonVariant.LUMO_TERTIARY_INLINE, ButtonVariant.LUMO_SMALL);
        boolean virtual = d.id() != null && (d.id() == ALL_ID || d.id() == UNASSIGNED_ID);
        boolean editable = !virtual && canEdit();

        ContextMenu m = new ContextMenu(b);
        m.setOpenOnClick(true);
        if (editable) {
            m.addItem("Добавить дочерний", e -> addChildNode(d));
            m.addItem("Редактировать", e -> editNode(d));
            m.addItem("Копировать по образцу", e -> copyNode(d));
            m.addItem("Удалить объект…", e -> confirmDeleteNode(d));
            m.addComponent(new Hr());
        }
        if (canEdit() && cntOf(d).total() > 0) {
            boolean frozen = nodeFrozen(d);
            m.addItem(frozen ? "Разморозить теги" : "Заморозить теги",
                    e -> freezeTagsOfNode(d, !frozen));
            m.addComponent(new Hr());
        }
        m.addItem("Экспорт тегов CSV", e -> exportNode(d));
        if (editable) {
            m.addComponent(new Hr());
            m.addItem("Импорт тегов CSV", e -> importNode(d));
            m.addItem("Автоимпорт с DA", e -> autoImportNode(d));
            m.addItem("Отвязать теги…", e -> confirmUnbindTagsOfNode(d));
        }
        b.setTooltipText(virtual
                ? "Системный узел: экспорт и заморозка тегов"
                : "Действия с объектом");
        return b;
    }

    /** Пункт меню: иконка + подпись + подсказка при наведении. */
    private HorizontalLayout menuItem(VaadinIcon icon, String label, String tooltip) {
        Icon i = icon.create();
        i.setSize("14px");
        HorizontalLayout h = new HorizontalLayout(i, new Span(label));
        h.getElement().getClassList().add("opc-menu-item");
        h.getElement().setAttribute("title", tooltip);
        h.setPadding(false);
        h.setSpacing(false);
        h.setAlignItems(FlexComponent.Alignment.CENTER);
        return h;
    }

    /**
     * Контекстное меню дерева. Виртуальные узлы не редактируются и не удаляются,
     * но заморозка/экспорт на них работают — это операции над тегами.
     *
     * <p>ФИКС накопления: динамический пункт заморозки заменён ДВУМЯ пунктами
     * с переключением видимости. Прежний вариант делал setText("") + add(...)
     * на каждом ПКМ — компоненты копились, пункт рос в высоту.
     *
     * <p>В3/В4: физического удаления тегов здесь нет — только отвязка.
     */
    private void installTreeContextMenu() {
        GridContextMenu<HierarchyNodeDto> menu = tree.addContextMenu();

        GridMenuItem<HierarchyNodeDto> add = menu.addItem(
                menuItem(VaadinIcon.PLUS_CIRCLE, "Новый объект…",
                        "Создать дочерний объект в выбранной ветви"),
                e -> e.getItem().ifPresent(this::addChildNode));

        GridMenuItem<HierarchyNodeDto> edit = menu.addItem(
                menuItem(VaadinIcon.EDIT, "Изменить…", "Имя, обозначение, описание объекта"),
                e -> e.getItem().ifPresent(this::editNode));

        GridMenuItem<HierarchyNodeDto> copy = menu.addItem(
                menuItem(VaadinIcon.COPY, "Копировать по образцу…",
                        "Создать объект с теми же параметрами"),
                e -> e.getItem().ifPresent(this::copyNode));

        menu.addComponent(new Hr());

        GridMenuItem<HierarchyNodeDto> freeze = menu.addItem(
                menuItem(VaadinIcon.PAUSE, "Заморозить теги",
                        "Выключить все теги объекта и вложенных — значения перестанут обновляться"),
                e -> e.getItem().ifPresent(d -> freezeTagsOfNode(d, true)));

        GridMenuItem<HierarchyNodeDto> unfreeze = menu.addItem(
                menuItem(VaadinIcon.PLAY, "Разморозить теги",
                        "Включить все теги объекта и вложенных — обновление возобновится"),
                e -> e.getItem().ifPresent(d -> freezeTagsOfNode(d, false)));

        menu.addComponent(new Hr());

        GridMenuItem<HierarchyNodeDto> exp = menu.addItem(
                menuItem(VaadinIcon.DOWNLOAD_ALT, "Экспорт тегов CSV…",
                        "Выгрузить теги выбранной ветви, включая вложенные"),
                e -> e.getItem().ifPresent(this::exportNode));

        GridMenuItem<HierarchyNodeDto> imp = menu.addItem(
                menuItem(VaadinIcon.UPLOAD_ALT, "Импорт тегов CSV…",
                        "Загрузить теги из CSV прямо в выбранный объект"),
                e -> e.getItem().ifPresent(this::importNode));

        GridMenuItem<HierarchyNodeDto> auto = menu.addItem(
                menuItem(VaadinIcon.CLOUD_DOWNLOAD, "Автоимпорт с DA…",
                        "Просмотреть адресное пространство сервера и добавить теги"),
                e -> e.getItem().ifPresent(this::autoImportNode));

        menu.addComponent(new Hr());

        GridMenuItem<HierarchyNodeDto> unbind = menu.addItem(
                menuItem(VaadinIcon.UNLINK, "Отвязать теги…",
                        "Перенести теги объекта в «Непривязанные (unsigned)». "
                                + "Теги не удаляются и остаются в OPC UA/MQTT"),
                e -> e.getItem().ifPresent(this::confirmUnbindTagsOfNode));

        GridMenuItem<HierarchyNodeDto> delNode = menu.addItem(
                menuItem(VaadinIcon.TRASH, "Удалить объект…",
                        "Удалить сам объект; его теги переходят в «Непривязанные»"),
                e -> e.getItem().ifPresent(this::confirmDeleteNode));

        menu.setDynamicContentHandler(d -> {
            if (d == null) return false;
            boolean virtual = d.id() != null && d.id() < 0;
            boolean editable = !virtual && canEdit();

            add.setEnabled(editable);
            edit.setEnabled(editable);
            copy.setEnabled(editable);
            imp.setEnabled(editable);
            auto.setEnabled(editable);
            delNode.setEnabled(editable);

            int total = cntOf(d).total();
            boolean frozen = nodeFrozen(d);
            // Ровно один из двух пунктов видим — накопления компонентов нет.
            freeze.setVisible(canEdit() && total > 0 && !frozen);
            unfreeze.setVisible(canEdit() && total > 0 && frozen);
            unbind.setEnabled(editable && total > 0);
            exp.setEnabled(total > 0);
            return true;
        });
    }

    // ================= действия над узлами =================

    private void addChildNode(HierarchyNodeDto d) {
        hierarchyService.findById(d.id()).ifPresent(p ->
                new HierarchyNodeDialog(hierarchyService, this::reloadAll).edit(null, p));
    }

    private void editNode(HierarchyNodeDto d) {
        hierarchyService.findById(d.id()).ifPresent(n ->
                new HierarchyNodeDialog(hierarchyService, this::reloadAll).edit(n, n.getParent()));
    }

    private void copyNode(HierarchyNodeDto d) {
        hierarchyService.findById(d.id()).ifPresent(src -> {
            HierarchyNode probe = new HierarchyNode();
            probe.setName(src.getName() + " (копия)");
            probe.setNode(src.getNode() == null ? null : src.getNode() + "_copy");
            probe.setNodeType(src.getNodeType());
            probe.setDescription(src.getDescription());
            probe.setSortOrder(src.getSortOrder());
            new HierarchyNodeDialog(hierarchyService, this::reloadAll).edit(probe, src.getParent());
        });
    }

    /** Экспорт тегов узла. Виртуальные узлы обрабатываются явно. */
    private void exportNode(HierarchyNodeDto d) {
        if (d == null || d.id() == null) return;
        try {
            List<Tag> tags = tagsOfNode(d);
            if (tags.isEmpty()) {
                Notification.show("В «" + d.name() + "» нет тегов для экспорта",
                        3000, Notification.Position.BOTTOM_END);
                return;
            }
            List<Long> ids = tags.stream()
                    .map(Tag::getId)
                    .filter(Objects::nonNull)
                    .toList();
            byte[] bytes = csvTagService.exportOfTagIds(ids);
            String name = "tags-" + exportFileLabel(d) + ".csv";
            ClientDownload.csv(bytes, name);
            Notification.show("Экспорт: " + name + " · тегов " + ids.size(),
                    2500, Notification.Position.BOTTOM_END);
        } catch (Exception ex) {
            log.warn("Экспорт тегов узла {}: {}", d.id(), ex.getMessage());
            Notification.show("Ошибка экспорта: " + ex.getMessage(),
                    4000, Notification.Position.MIDDLE);
        }
    }

    /** Имя файла: латиница/цифры, для виртуальных узлов — all / unsigned. */
    private String exportFileLabel(HierarchyNodeDto d) {
        long id = d.id();
        if (id == ALL_ID) return "all";
        if (id == UNASSIGNED_ID) return "unsigned";
        return d.name() == null ? "node" : d.name().replaceAll("[^A-Za-z0-9._-]", "_");
    }

    private void importNode(HierarchyNodeDto d) {
        hierarchyService.findById(d.id()).ifPresent(node -> {
            Dialog dlg = new Dialog();
            dlg.setHeaderTitle("Импорт тегов в «" + d.name() + "»");
            dlg.setWidth("520px");
            Upload upload = new Upload();
            upload.setAcceptedFileExtensions(".csv");
            upload.setDropAllowed(true);
            upload.setUploadHandler((UploadHandler) ctx -> {
                try {
                    var report = csvTagService.importCsv(ctx.getInputStream(), false, node);
                    getUI().ifPresent(ui -> ui.access(() -> {
                        dlg.close();
                        reloadAll();
                        Notification.show("Импорт: создано " + report.created()
                                        + ", обновлено " + report.updated()
                                        + ", ошибок " + report.errors().size(),
                                4000, Notification.Position.BOTTOM_END);
                    }));
                } catch (Exception ex) {
                    log.warn("Импорт CSV в узел {} не выполнен: {}", d.id(), ex.toString());
                    getUI().ifPresent(ui -> ui.access(() ->
                            Notification.show("Ошибка импорта: " + ex.getMessage(),
                                    5000, Notification.Position.MIDDLE)));
                }
            });
            dlg.add(upload);
            dlg.getFooter().add(new Button("Закрыть", e -> dlg.close()));
            dlg.open();
        });
    }

    private void autoImportNode(HierarchyNodeDto d) {
        hierarchyService.findById(d.id()).ifPresent(node -> {
            Dialog dlg = new Dialog();
            dlg.setHeaderTitle("Автоимпорт в «" + d.name() + "»");
            ComboBox<OpcDaConnection> box = new ComboBox<>("DA-сервер");
            box.setItems(connectionService.findAll());
            box.setItemLabelGenerator(OpcDaConnection::getName);
            box.setWidthFull();
            dlg.add(box);
            Button ok = new Button("Открыть автоимпорт", e -> {
                OpcDaConnection c = box.getValue();
                if (c == null) {
                    Notification.show("Выберите сервер", 2500, Notification.Position.MIDDLE);
                    return;
                }
                dlg.close();
                new AutoImportDialog(connectionManager, executor, tagService, c,
                        this::reloadAll, node).open();
            });
            ok.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
            dlg.getFooter().add(new Button("Отмена", e -> dlg.close()), ok);
            dlg.open();
        });
    }

    /**
     * Удаление объекта. ФИКС: звался delete(), который ОТКАЗЫВАЕТ при привязанных
     * тегах, тогда как подсказка пункта обещала «теги переходят в Непривязанные».
     * Теперь deleteUnbindingTags() — ровно то, что обещано (В3/В4).
     */
    private void confirmDeleteNode(HierarchyNodeDto d) {
        int bound = cntOf(d).total();
        ConfirmDialog c = new ConfirmDialog();
        c.setHeader("Удалить объект");
        c.setText("Объект: " + d.path()
                + "\nТегов в поддереве: " + bound
                + "\n\nТеги НЕ удаляются — они перейдут в «Непривязанные (unsigned)»."
                + "\nОбъект с дочерними объектами удалить нельзя: сначала удалите вложенные.");
        c.setCancelable(true);
        c.setConfirmText("Удалить");
        c.setConfirmButtonTheme("error primary");
        c.addConfirmListener(e -> {
            try {
                int unbound = hierarchyService.deleteUnbindingTags(d.id());
                selection = Sel.all();
                reloadAll();
                log.info("Объект '{}' удалён, отвязано тегов: {}", d.path(), unbound);
                Notification.show("Объект удалён, отвязано тегов: " + unbound,
                        3000, Notification.Position.BOTTOM_END);
            } catch (Exception ex) {
                log.warn("Удаление объекта {} не выполнено: {}", d.id(), ex.toString());
                Notification.show(ex.getMessage(), 5000, Notification.Position.MIDDLE);
            }
        });
        c.open();
    }

    /**
     * В3/В4: отвязка тегов объекта. Диалог показывает путь и число тегов,
     * чекбокс включает все вложенные объекты. Теги НЕ удаляются.
     */
    private void confirmUnbindTagsOfNode(HierarchyNodeDto d) {
        List<Tag> direct = tagsOfNode(d, false);
        List<Tag> deep = tagsOfNode(d, true);
        if (deep.isEmpty()) {
            Notification.show("В объекте «" + d.path() + "» нет привязанных тегов",
                    2500, Notification.Position.BOTTOM_END);
            return;
        }

        Dialog dlg = new Dialog();
        dlg.setHeaderTitle("Отвязать теги от объекта");
        dlg.setWidth("540px");
        dlg.setCloseOnOutsideClick(false);

        Span path = new Span(d.path());
        path.getStyle().set("font-weight", "700").set("font-size", "14px");

        Checkbox recursive = new Checkbox("Рекурсивно — во всех дочерних объектах");
        recursive.setValue(false);
        recursive.setEnabled(deep.size() > direct.size());
        recursive.setTooltipText("Включить теги всех вложенных объектов поддерева");

        Span count = new Span();
        count.getStyle().set("font-size", "13px").set("font-weight", "600")
                .set("color", "var(--lumo-primary-text-color)");

        Span note = new Span("Теги не удаляются: они переходят в «Непривязанные (unsigned)» "
                + "и продолжают публиковаться в OPC UA и MQTT. Узлы OPC UA тегов не меняются. "
                + "Физическое удаление доступно только на экране «По серверам».");
        note.getStyle().set("font-size", "12px")
                .set("color", "var(--lumo-secondary-text-color)");

        Runnable refreshCount = () -> count.setText("Будет отвязано тегов: "
                + (Boolean.TRUE.equals(recursive.getValue()) ? deep.size() : direct.size()));
        recursive.addValueChangeListener(e -> refreshCount.run());
        refreshCount.run();

        VerticalLayout body = new VerticalLayout(path, recursive, count, note);
        body.setPadding(false);
        body.setSpacing(true);
        dlg.add(body);

        Button ok = new Button("Отвязать", ev -> {
            dlg.close();
            unbindTagsOfNode(d, Boolean.TRUE.equals(recursive.getValue()));
        });
        ok.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        dlg.getFooter().add(new Button("Отмена", ev -> dlg.close()), ok);
        dlg.open();
    }

    /**
     * Отвязка одним батчем — одно агрегированное событие (Q-18), без шторма
     * пересборок UA. NodeId тегов не меняется: иерархия влияет только на папки.
     */
    private void unbindTagsOfNode(HierarchyNodeDto d, boolean recursive) {
        List<Tag> victims = new ArrayList<>(tagsOfNode(d, recursive));
        if (victims.isEmpty()) {
            Notification.show("Нет тегов для отвязки", 2500, Notification.Position.BOTTOM_END);
            return;
        }
        for (Tag t : victims) {
            t.setHierarchyNode(null);
        }
        try {
            tagService.saveAll(victims);
            log.info("Отвязка тегов объекта '{}' (рекурсивно={}): отвязано={}",
                    d.path(), recursive, victims.size());
            Notification.show("Отвязано тегов: " + victims.size(),
                    3000, Notification.Position.BOTTOM_END);
        } catch (Exception ex) {
            log.error("Отвязка тегов объекта '{}' не выполнена: {}", d.path(), ex.toString());
            Notification.show("Ошибка отвязки: " + ex.getMessage(),
                    6000, Notification.Position.MIDDLE);
        }
        reloadAll();
    }

    /** Все теги ветви выключены → ветвь считается замороженной. */
    private boolean nodeFrozen(HierarchyNodeDto d) {
        List<Tag> tags = tagsOfNode(d);
        return !tags.isEmpty() && tags.stream().noneMatch(t -> Boolean.TRUE.equals(t.getEnabled()));
    }

    /**
     * Заморозка/разморозка тегов объекта и всех вложенных.
     * Одно агрегированное действие через setEnabledMany — без шторма
     * per-tag событий и пересборок UA. Обратимо, поэтому без диалога.
     */
    private void freezeTagsOfNode(HierarchyNodeDto d, boolean freeze) {
        List<Long> ids = tagsOfNode(d).stream()
                .map(Tag::getId)
                .filter(Objects::nonNull)
                .toList();
        if (ids.isEmpty()) {
            Notification.show("В «" + d.name() + "» нет тегов",
                    2500, Notification.Position.BOTTOM_END);
            return;
        }
        try {
            int n = tagService.setEnabledMany(ids, !freeze);
            reloadAll();
            log.info("{} тегов объекта '{}': изменено={}",
                    freeze ? "Заморозка" : "Разморозка", d.path(), n);
            Notification.show((freeze ? "Заморожено" : "Разморожено") + " тегов: " + n,
                    3000, Notification.Position.BOTTOM_END);
        } catch (Exception ex) {
            log.error("Заморозка тегов объекта '{}' не выполнена: {}", d.path(), ex.toString());
            Notification.show("Ошибка: " + ex.getMessage(),
                    5000, Notification.Position.MIDDLE);
        }
    }

    // ================= центр =================

    private Component centerPanel() {
        context.addClassNames(LumoUtility.FontSize.SMALL, LumoUtility.FontWeight.BOLD);
        context.setWidthFull();

        boolean canEdit = canEdit();
        Button add = toolBtn(VaadinIcon.PLUS, "Создать тег", ButtonVariant.LUMO_PRIMARY);
        add.setVisible(canEdit);
        add.addClickListener(e -> openEditor(null));
        Button edit = toolBtn(VaadinIcon.EDIT, "Редактировать тег", null);
        edit.setVisible(canEdit);
        edit.addClickListener(e -> { if (selectedTag != null) openEditor(selectedTag.getId()); });
        Button del = toolBtn(VaadinIcon.TRASH, "Удалить тег", ButtonVariant.LUMO_ERROR);
        del.setVisible(canEdit);
        del.addClickListener(e -> { if (selectedTag != null) confirmDeleteTag(selectedTag); });

        tagSearch.setPlaceholder("Имя / ItemID / описание…");
        tagSearch.setPrefixComponent(VaadinIcon.SEARCH.create());
        tagSearch.setClearButtonVisible(true);
        tagSearch.setValueChangeMode(ValueChangeMode.LAZY);
        tagSearch.setWidth("200px");
        tagSearch.addValueChangeListener(e -> reloadTags());

        serverFilter.setItems(connectionService.findAll());
        serverFilter.setItemLabelGenerator(OpcDaConnection::getName);
        serverFilter.setPlaceholder("Сервер");
        serverFilter.setClearButtonVisible(true);
        serverFilter.setWidth("140px");
        serverFilter.addValueChangeListener(e -> reloadTags());

        qualityFilter.setItems("Good", "Uncertain", "Bad", "Нет данных");
        qualityFilter.setPlaceholder("Качество");
        qualityFilter.setClearButtonVisible(true);
        qualityFilter.setWidth("120px");
        qualityFilter.addValueChangeListener(e -> reloadTags());

        typeFilter.setItems(DataType.values());
        typeFilter.setItemLabelGenerator(Enum::name);
        typeFilter.setPlaceholder("Тип");
        typeFilter.setClearButtonVisible(true);
        typeFilter.setWidth("110px");
        typeFilter.addValueChangeListener(e -> reloadTags());

        includeSub.setValue(true);
        includeSub.setTooltipText("Показывать теги всех вложенных объектов");
        includeSub.addValueChangeListener(e -> reloadTags());

        pubFilter.setItems("Нет в OPC UA", "Нет в MQTT", "Нигде", "Везде");
        pubFilter.setPlaceholder("Публикация");
        pubFilter.setClearButtonVisible(true);
        pubFilter.setWidth("140px");
        pubFilter.setTooltipText("Фильтр по маршруту: где тег НЕ публикуется");
        pubFilter.addValueChangeListener(e -> reloadTags());

        HorizontalLayout tools = new HorizontalLayout(add, edit, del,
                tagSearch, qualityFilter, serverFilter, typeFilter, pubFilter, includeSub);
        tools.setWidthFull();
        tools.setPadding(false);
        tools.setAlignItems(FlexComponent.Alignment.CENTER);
        tools.getStyle().set("gap", "6px").set("flex-wrap", "nowrap").set("overflow-x", "auto");
        tools.expand(tagSearch);

        buildGrid();
        grid.setDataProvider(gridProvider);

        VerticalLayout p = new VerticalLayout(context, tools, moveBar(), grid);
        p.setPadding(false);
        p.setSpacing(false);
        p.setSizeFull();
        p.getStyle().set("padding", "6px");
        p.expand(grid);
        return p;
    }

    private Component moveBar() {
        moveTargetBox.setItemLabelGenerator(d -> d.id() != null && d.id() == UNASSIGNED_ID
                ? "Непривязанные (unsigned)" : d.path());
        moveTargetBox.setPlaceholder("Расположение");
        moveTargetBox.setWidth("300px");
        moveTargetBox.setEnabled(false);

        applyMoveBtn.addThemeVariants(ButtonVariant.LUMO_PRIMARY, ButtonVariant.LUMO_SMALL);
        applyMoveBtn.setEnabled(false);
        applyMoveBtn.addClickListener(e -> doApplySingleMove());

        bulkMoveBtn.addThemeVariants(ButtonVariant.LUMO_CONTRAST, ButtonVariant.LUMO_SMALL);
        bulkMoveBtn.addClickListener(e ->
                new BulkMoveDialog(tagService, hierarchyService, connectionService,
                        this::reloadAll).open());

        moveTargetBox.addValueChangeListener(e -> {
            if (suppressMoveSelection || selectedTag == null) return;
            HierarchyNodeDto chosen = e.getValue();
            Long chosenId = chosen != null && chosen.id() != UNASSIGNED_ID ? chosen.id() : null;
            Long curId = selectedTag.getHierarchyNode() != null
                    ? selectedTag.getHierarchyNode().getId() : null;
            applyMoveBtn.setEnabled(!Objects.equals(curId, chosenId) && canEdit());
        });

        HorizontalLayout row = new HorizontalLayout(moveTargetBox, applyMoveBtn, bulkMoveBtn);
        row.setWidthFull();
        row.setPadding(false);
        row.setAlignItems(FlexComponent.Alignment.CENTER);
        row.expand(moveTargetBox);
        return row;
    }

    /** Список целей перемещения обновляется только при смене структуры. */
    private void refreshMoveBarItems() {
        List<HierarchyNodeDto> items = new ArrayList<>();
        items.add(virtual(UNASSIGNED_ID, "Непривязанные (unsigned)"));
        items.addAll(nodes);
        moveItems = List.copyOf(items);
        moveTargetBox.setItems(moveItems);
    }

    /**
     * Состояние строки перемещения. ФИКС: не зовём setItems() на каждое выделение
     * (пересоздание провайдера) и не делаем fetch(Query) — ищем в локальном списке.
     */
    private void updateMoveBarState() {
        if (selectedTag == null) {
            moveTargetBox.setEnabled(false);
            applyMoveBtn.setEnabled(false);
            boolean was = suppressMoveSelection;
            suppressMoveSelection = true;
            try {
                moveTargetBox.clear();
            } finally {
                suppressMoveSelection = was;
            }
            return;
        }
        moveTargetBox.setEnabled(canEdit());
        Long curId = selectedTag.getHierarchyNode() != null
                ? selectedTag.getHierarchyNode().getId() : UNASSIGNED_ID;
        HierarchyNodeDto cur = moveItems.stream()
                .filter(d -> Objects.equals(d.id(), curId))
                .findFirst().orElse(null);
        boolean was = suppressMoveSelection;
        suppressMoveSelection = true;
        try {
            moveTargetBox.setValue(cur);
        } finally {
            suppressMoveSelection = was;
        }
        applyMoveBtn.setEnabled(false);
    }

    private void doApplySingleMove() {
        if (selectedTag == null) return;
        HierarchyNodeDto chosen = moveTargetBox.getValue();
        Long targetId = chosen != null && chosen.id() != UNASSIGNED_ID ? chosen.id() : null;
        Long movedId = selectedTag.getId();
        try {
            tagService.moveTag(movedId, targetId);
            Notification.show("Тег перемещён", 2000, Notification.Position.BOTTOM_END);
            reloadAll();
            tagService.findById(movedId).ifPresent(fresh -> {
                selectedTag = fresh;
                grid.select(fresh);
                renderCard(fresh);
                updateMoveBarState();
            });
        } catch (Exception ex) {
            log.warn("Перемещение тега {} не выполнено: {}", movedId, ex.toString());
            Notification.show("Ошибка: " + ex.getMessage(), 4000, Notification.Position.MIDDLE);
        }
    }

    private void buildGrid() {
        grid.setSizeFull();
        grid.addThemeVariants(GridVariant.LUMO_COMPACT, GridVariant.LUMO_ROW_STRIPES);
        grid.setSelectionMode(Grid.SelectionMode.SINGLE);
        grid.addColumn(Tag::getName).setHeader("Тег").setFlexGrow(2).setSortable(true).setResizable(true);
        grid.addColumn(t -> t.getConnection() != null ? t.getConnection().getName() : "—")
                .setHeader("Сервер").setFlexGrow(1).setResizable(true);
        grid.addColumn(t -> t.getDataType() != null ? t.getDataType().name() : "—")
                .setHeader("Тип").setWidth("90px").setFlexGrow(0).setResizable(true);
        grid.addComponentColumn(this::valueSpan).setHeader("Значение").setFlexGrow(1);
        grid.addComponentColumn(this::qualitySpan).setHeader("Качество").setFlexGrow(1);
        grid.addComponentColumn(this::statusSpan).setHeader("Статус").setWidth("110px").setFlexGrow(0);
        grid.addComponentColumn(this::historyCell).setHeader("История").setWidth("70px").setFlexGrow(0);
        grid.setPartNameGenerator(this::rowClass);
        grid.asSingleSelect().addValueChangeListener(e -> {
            selectedTag = e.getValue();
            renderCard(e.getValue());
            updateMoveBarState();
        });

        GridContextMenu<Tag> menu = grid.addContextMenu();
        menu.addItem("Просмотр", e -> e.getItem().ifPresent(t -> {
            grid.select(t);
            selectedTag = t;
            renderCard(t);
            updateMoveBarState();
        }));
        menu.addItem("Редактировать", e -> e.getItem().ifPresent(t -> openEditor(t.getId())));
        menu.addItem("Создать", e -> openEditor(null));
        menu.addItem("Копировать", e -> e.getItem().ifPresent(t -> {
            try {
                Tag copy = tagService.copyTag(t.getId());
                reloadAll();
                Notification.show("Копия: " + copy.getName(), 2000, Notification.Position.BOTTOM_END);
            } catch (Exception ex) {
                Notification.show(ex.getMessage(), 4000, Notification.Position.MIDDLE);
            }
        }));
        menu.addItem("Удалить", e -> e.getItem().ifPresent(this::confirmDeleteTag));
        menu.addComponent(new Hr());
        menu.addItem("Тренд (live)", e -> e.getItem().ifPresent(t ->
                Notification.show("Живой тренд доступен в режиме «По серверам»",
                        2000, Notification.Position.BOTTOM_END)));
        menu.addItem("История (БД)", e -> e.getItem().ifPresent(t -> {
            if (Boolean.TRUE.equals(t.getHistorize())) {
                new HistoryChartDialog(historyQueryService, t).open();
            } else {
                Notification.show("Историзация выключена у тега " + t.getName());
            }
        }));
        menu.addComponent(new Hr());
        menu.addItem("Разморозить", e -> e.getItem().ifPresent(t -> {
            tagService.setEnabled(t.getId(), true);
            reloadAll();
        }));
        menu.addItem("Заморозить", e -> e.getItem().ifPresent(t -> {
            tagService.setEnabled(t.getId(), false);
            reloadAll();
        }));
        menu.addComponent(new Hr());
        // ФИКС: installPublicationColumns() отсюда УБРАН — он добавлял по две
        // колонки на каждый клик. Колонки ставятся один раз ниже.
        menu.addItem("Автоимпорт с DA…", e -> autoImportForSelection());

        installPublicationColumns();
    }

    /**
     * Автоимпорт из меню таблицы тегов: целевой объект берётся у выбранного тега.
     * Автоимпорт всегда добавляет теги в конкретный объект, поэтому без привязки
     * выдаём подсказку, а не молча ничего не делаем.
     */
    private void autoImportForSelection() {
        Tag t = grid.asSingleSelect().getValue();
        Long nodeId = (t != null && t.getHierarchyNode() != null)
                ? t.getHierarchyNode().getId() : null;
        if (nodeId == null) {
            Notification.show("Выберите объект в дереве слева (ПКМ → «Автоимпорт с DA») "
                            + "или тег с привязкой — автоимпорт добавляет теги в конкретный объект",
                    4500, Notification.Position.MIDDLE);
            return;
        }
        HierarchyNodeDto d = byId.get(nodeId);
        if (d == null) {
            Notification.show("Объект выбранного тега не найден в структуре",
                    3500, Notification.Position.MIDDLE);
            return;
        }
        autoImportNode(d);
    }

    private Span valueSpan(Tag t) {
        Span s = new Span("—");
        s.addClassNames(LumoUtility.FontSize.SMALL);
        valueSpans.put(t.getId(), s);
        valueTypes.put(t.getId(), t.getDataType());
        spanSignature.remove(t.getId());
        applyValue(t.getId());
        return s;
    }

    private void applyValue(Long id) {
        Span s = valueSpans.get(id);
        if (s == null) return;
        var tv = tagRegistry.getTagValue(id).orElse(null);
        String text = TagValueFormatter.format(tv != null ? tv.getValue() : null, valueTypes.get(id));
        String color = qualityColor(tv != null ? tv.getQuality() : null);
        String sig = text + '\u0000' + color;
        if (!sig.equals(spanSignature.get(id))) {
            spanSignature.put(id, sig);
            s.setText(text);
            s.getStyle().set("color", color);
        }
    }

    private Span qualitySpan(Tag t) {
        String q = qualityOf(t);
        Span s = new Span(q);
        s.addClassNames(LumoUtility.FontSize.XSMALL);
        s.getStyle().set("color", qualityColor(q));
        return s;
    }

    private Span statusSpan(Tag t) {
        Span s = new Span();
        s.addClassNames(LumoUtility.FontSize.XSMALL);
        boolean pub = published(t);
        boolean alarm = hasAlarm(t);
        List<String> marks = new ArrayList<>();
        if (!Boolean.TRUE.equals(t.getEnabled())) marks.add("FROZEN");
        if (Boolean.TRUE.equals(t.getSimulated())) marks.add("SIM");
        if (Boolean.TRUE.equals(t.getUseDefaultValue())) marks.add("DEF");
        // Маршрут публикации — маркер, а не подсветка строки:
        // фон означает состояние данных, а не куда тег отправляется.
        if (!pub) marks.add("NOPUB");
        TagAttributesConfig cfg = TagAttributesConfig.parse(t.getAttributes());
        if (cfg.effectiveAlarmEnabled()) marks.add(alarm ? "ALARM" : "ARM");
        s.setText(marks.isEmpty() ? "—" : String.join(" ", marks));
        s.getStyle().set("color", alarm ? "#e53935" : "var(--lumo-secondary-text-color)");
        s.getElement().setAttribute("title", pub
                ? "Тег публикуется"
                : "Тег не публикуется ни в OPC UA, ни в MQTT (флаг тега или его сервера)");
        return s;
    }

    private Component historyCell(Tag t) {
        if (!Boolean.TRUE.equals(t.getHistorize())) {
            Span dash = new Span("—");
            dash.getStyle().set("color", "var(--lumo-tertiary-text-color)");
            return dash;
        }
        Button b = new Button(VaadinIcon.CHART.create());
        b.addThemeVariants(ButtonVariant.LUMO_TERTIARY_INLINE, ButtonVariant.LUMO_SMALL);
        b.setTooltipText("История тега " + t.getName());
        b.addClickListener(e -> new HistoryChartDialog(historyQueryService, t).open());
        return b;
    }

    private String rowClass(Tag t) {
        if (!Boolean.TRUE.equals(t.getEnabled())) return "row-frozen";
        if (hasAlarm(t)) return "row-alarm";
        String q = qualityOf(t);
        if (q.startsWith("Bad")) return "row-error";
        if (q.startsWith("Uncertain")) return "row-warning";
        return null;
    }

    // ================= публикация =================

    /** Опубликован ли тег хоть куда-то. Используется маркером NOPUB. */
    private static boolean published(Tag t) {
        return uaPublished(t) || mqttPublished(t);
    }

    /** UA-публикация задаётся только на уровне сервера; CALC без сервера публикуется всегда. */
    private static boolean uaPublished(Tag t) {
        OpcDaConnection c = t.getConnection();
        return c == null || !Boolean.FALSE.equals(c.getPublishUa());
    }

    /** MQTT: флаг тега И флаг его сервера. */
    private static boolean mqttPublished(Tag t) {
        if (Boolean.FALSE.equals(t.getPublishMqtt())) {
            return false;
        }
        OpcDaConnection c = t.getConnection();
        return c == null || !Boolean.FALSE.equals(c.getPublishMqtt());
    }

    private static String uaWhy(Tag t) {
        if (t.getConnection() == null) {
            return "CALC-тег без подключения — публикуется в OPC UA всегда";
        }
        return uaPublished(t)
                ? "Публикуется в OPC UA"
                : "Снят с публикации флагом сервера «" + t.getConnection().getName() + "»";
    }

    private static String mqttWhy(Tag t) {
        if (Boolean.FALSE.equals(t.getPublishMqtt())) {
            return "Выключено у тега (Publish to MQTT)";
        }
        OpcDaConnection c = t.getConnection();
        if (c != null && Boolean.FALSE.equals(c.getPublishMqtt())) {
            return "Снят с публикации флагом сервера «" + c.getName() + "»";
        }
        return "Публикуется в MQTT";
    }

    /** Ячейка-индикатор: зелёная галочка / серый крест. Не публикуется — не авария. */
    private static Span pubCell(boolean on, String why) {
        Span s = new Span(on ? "✓" : "✕");
        s.getStyle().set("font-weight", "700")
                .set("color", on ? "var(--lumo-success-color)"
                        : "var(--lumo-tertiary-text-color)");
        s.getElement().setAttribute("title", why);
        return s;
    }

    private boolean matchesPubFilter(Tag t) {
        String v = pubFilter.getValue();
        if (v == null || v.isBlank()) {
            return true;
        }
        return switch (v) {
            case "Нет в OPC UA" -> !uaPublished(t);
            case "Нет в MQTT" -> !mqttPublished(t);
            case "Нигде" -> !uaPublished(t) && !mqttPublished(t);
            case "Везде" -> uaPublished(t) && mqttPublished(t);
            default -> true;
        };
    }

    /** Две колонки маршрута публикации. Вызывается РОВНО один раз в buildGrid(). */
    private void installPublicationColumns() {
        grid.addComponentColumn(t -> pubCell(uaPublished(t), uaWhy(t)))
                .setHeader("UA").setWidth("52px").setFlexGrow(0);
        grid.addComponentColumn(t -> pubCell(mqttPublished(t), mqttWhy(t)))
                .setHeader("MQTT").setWidth("62px").setFlexGrow(0);
    }

    // ================= карточка =================

    private Component rightPanel() {
        cardPanel.setPadding(false);
        cardPanel.setSpacing(false);
        cardPanel.setSizeFull();
        cardPanel.getStyle().set("overflow-y", "auto").set("padding", "6px");
        renderCard(null);
        return cardPanel;
    }

    private void renderCard(Tag tag) {
        cardPanel.removeAll();
        cardValue = null;
        cardQuality = null;
        cardTime = null;
        cardAlarm = null;
        if (tag == null) {
            Span empty = new Span("Выберите тег для просмотра");
            empty.addClassNames(LumoUtility.TextColor.SECONDARY, LumoUtility.FontSize.SMALL);
            cardPanel.add(empty);
            return;
        }
        Span path = new Span(pathOf(tag));
        path.addClassNames(LumoUtility.FontSize.XSMALL, LumoUtility.TextColor.SECONDARY);
        Span name = new Span(tag.getName());
        name.addClassNames(LumoUtility.FontWeight.BOLD);
        name.getStyle().set("font-size", "15px");

        cardValue = new Span("—");
        cardValue.addClassNames(LumoUtility.FontWeight.BOLD);
        cardQuality = new Span("—");
        cardTime = new Span("—");
        cardTime.addClassNames(LumoUtility.FontSize.XSMALL, LumoUtility.TextColor.SECONDARY);

        HorizontalLayout live = new HorizontalLayout(cardValue, cardQuality);
        live.setPadding(false);
        live.setAlignItems(FlexComponent.Alignment.BASELINE);
        cardPanel.add(path, name, live, cardTime);
        updateLive(tag);

        FormLayout main = form();
        main.addFormItem(new Span(String.valueOf(tag.getId())), "ID");
        main.addFormItem(new Span("Tags/" + tag.getId()), "NodeId (UA)");
        main.addFormItem(new Span(tag.getSourceType() != null ? tag.getSourceType().name() : "—"), "Источник");
        main.addFormItem(new Span(tag.getDataType() != null ? tag.getDataType().name() : "—"), "Тип");
        main.addFormItem(new Span(Boolean.TRUE.equals(tag.getEnabled()) ? "включён" : "заморожен"), "Состояние");
        main.addFormItem(new Span(nz(tag.getDescription())), "Описание");
        main.addFormItem(new Span(pathOf(tag)), "Расположение");
        cardPanel.add(section("Тег и источник", main));

        FormLayout src = form();
        OpcDaConnection c = tag.getConnection();
        src.addFormItem(new Span(c != null ? c.getName() : "Не применяется"), "Подключение");
        src.addFormItem(new Span(c != null ? c.getHost() : "—"), "Хост");
        src.addFormItem(new Span(c != null ? c.getProgIdOrClsid() : "—"), "ProgID / CLSID");
        src.addFormItem(new Span(c != null ? connectionService.getStatus(c.getId()).name() : "—"), "Состояние сервера");
        src.addFormItem(new Span(nz(tag.getSourceItemId())), "ItemID");
        src.addFormItem(new Span(nz(tag.getExpression())), "Формула");
        src.addFormItem(new Span(tag.getRefreshPeriodMs() + " мс"), "Период опроса");
        cardPanel.add(section("Сервер", src));

        FormLayout pub = form();
        pub.addFormItem(pubCell(uaPublished(tag), uaWhy(tag)), "Публикация UA");
        pub.addFormItem(pubCell(mqttPublished(tag), mqttWhy(tag)), "Публикация MQTT");
        pub.addFormItem(new Span(nz(tag.getMqttTopicOverride())), "MQTT override");
        pub.addFormItem(new Span(Boolean.TRUE.equals(tag.getHistorize()) ? "да" : "нет"), "Историзация");
        pub.addFormItem(new Span(Boolean.TRUE.equals(tag.getSimulated()) ? "да" : "нет"), "Имитация");
        pub.addFormItem(new Span(Boolean.TRUE.equals(tag.getUseDefaultValue())
                ? nz(tag.getDefaultValue()) : "выключено"), "Default value");
        cardPanel.add(section("UA и MQTT", pub));

        TagAttributesConfig cfg = TagAttributesConfig.parse(tag.getAttributes());
        FormLayout al = form();
        al.addFormItem(new Span(cfg.effectiveAlarmEnabled() ? "включены" : "выключены"), "Алармы");
        al.addFormItem(new Span(str(cfg.highHighPreset())), "HH");
        al.addFormItem(new Span(str(cfg.highPreset())), "H");
        al.addFormItem(new Span(str(cfg.lowPreset())), "L");
        al.addFormItem(new Span(str(cfg.lowLowPreset())), "LL");
        cardAlarm = new Span("—");
        cardAlarm.addClassNames(LumoUtility.FontWeight.BOLD);
        al.addFormItem(cardAlarm, "Состояние");
        cardPanel.add(section("Алармы", al));

        Button edit = new Button("Редактировать", new Icon(VaadinIcon.EDIT));
        edit.addThemeVariants(ButtonVariant.LUMO_PRIMARY, ButtonVariant.LUMO_SMALL);
        edit.setVisible(canEdit());
        edit.addClickListener(e -> openEditor(tag.getId()));
        Button hist = new Button("История", new Icon(VaadinIcon.CHART));
        hist.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        hist.setEnabled(Boolean.TRUE.equals(tag.getHistorize()));
        hist.addClickListener(e -> new HistoryChartDialog(historyQueryService, tag).open());
        HorizontalLayout actions = new HorizontalLayout(edit, hist);
        actions.setPadding(false);
        cardPanel.add(actions);
    }

    private void updateLive(Tag tag) {
        if (cardValue == null || tag == null) return;
        var tv = tagRegistry.getTagValue(tag.getId()).orElse(null);
        cardValue.setText(TagValueFormatter.format(tv != null ? tv.getValue() : null, tag.getDataType()));
        String q = tv != null ? tv.getQuality() : null;
        cardQuality.setText(nz(q).isEmpty() ? "Нет данных" : q);
        cardQuality.getStyle().set("color", qualityColor(q));
        cardTime.setText(tv != null && tv.getTimestamp() != null
                ? TS.format(tv.getTimestamp().atZone(ZoneId.systemDefault())) : "—");
        if (cardAlarm != null) {
            boolean active = hasAlarm(tv);
            cardAlarm.setText(active ? "СРАБОТАЛ" : "Норма");
            cardAlarm.getStyle().set("color", active ? "#e53935" : "var(--lumo-success-color)");
        }
    }

    private static FormLayout form() {
        FormLayout f = new FormLayout();
        f.setResponsiveSteps(new FormLayout.ResponsiveStep("0", 1));
        return f;
    }

    private static Details section(String title, Component content) {
        Details d = new Details(title, content);
        d.setOpened(true);
        d.setWidthFull();
        return d;
    }

    // ================= данные =================

    /** Единственная точка чтения БД за цикл. */
    private void reloadTree() {
        nodes = hierarchyService.findAllDtos();
        Map<Long, HierarchyNodeDto> ids = new HashMap<>();
        Map<Long, Long> parents = new HashMap<>();
        for (HierarchyNodeDto d : nodes) {
            ids.put(d.id(), d);
            if (d.parentId() != null) parents.put(d.id(), d.parentId());
        }
        byId = ids;
        parentOf = parents;
        subtreeCache.clear();
        snapshot = tagService.findAll();
        computeCounters();
        rebuildTree();
        refreshMoveBarItems();
    }

    /**
     * Один снапшот → счётчики узлов, «Непривязанные» и общая сводка.
     * Total включает Uncertain и «Нет данных»; Bad — только Quality.isBad().
     */
    private void computeCounters() {
        Map<Long, int[]> agg = new HashMap<>();
        int[] un = new int[4];
        int[] tot = new int[4];
        for (Tag t : snapshot) {
            var tv = tagRegistry.getTagValue(t.getId()).orElse(null);
            String q = tv != null ? tv.getQuality() : null;
            boolean good = q != null && Quality.of(q).isGood();
            boolean bad = q != null && Quality.of(q).isBad();
            boolean alarm = hasAlarm(tv);   // без повторного lookup реестра
            tot[0]++;
            if (good) tot[1]++;
            if (bad) tot[2]++;
            if (alarm) tot[3]++;
            Long nodeId = t.getHierarchyNode() != null ? t.getHierarchyNode().getId() : null;
            if (nodeId == null) {
                un[0]++;
                if (good) un[1]++;
                if (bad) un[2]++;
                if (alarm) un[3]++;
                continue;
            }
            Long cur = nodeId;
            int depth = 0;
            Set<Long> seen = new HashSet<>();
            while (cur != null && depth++ < MAX_DEPTH && seen.add(cur)) {
                int[] a = agg.computeIfAbsent(cur, k -> new int[4]);
                a[0]++;
                if (good) a[1]++;
                if (bad) a[2]++;
                if (alarm) a[3]++;
                cur = parentOf.get(cur);
            }
        }
        Map<Long, Cnt> out = new HashMap<>();
        agg.forEach((k, a) -> out.put(k, new Cnt(a[0], a[1], a[2], a[3])));
        counters = out;
        unassigned = new Cnt(un[0], un[1], un[2], un[3]);
        all = new Cnt(tot[0], tot[1], tot[2], tot[3]);
    }

    private void rebuildTree() {
        String f = treeSearch.getValue() == null ? "" : treeSearch.getValue().trim().toLowerCase();
        boolean cats = Boolean.TRUE.equals(showCategories.getValue());

        Set<Long> visible = new LinkedHashSet<>();
        for (HierarchyNodeDto d : nodes) {
            if (!cats && d.nodeType() == HierarchyNodeType.CATEGORY) continue;
            boolean hit = f.isEmpty() || contains(d.name(), f)
                    || contains(d.node(), f) || contains(d.path(), f);
            if (!hit) continue;
            visible.add(d.id());
            Long p = parentOf.get(d.id());
            int guard = 0;
            while (p != null && guard++ < MAX_DEPTH) {
                HierarchyNodeDto pd = byId.get(p);
                if (pd == null) break;
                if (!cats && pd.nodeType() == HierarchyNodeType.CATEGORY) {
                    p = parentOf.get(p);
                    continue;
                }
                if (!visible.add(p)) break;
                p = parentOf.get(p);
            }
        }
        visibleNodeCount = visible.size();

        TreeData<HierarchyNodeDto> data = new TreeData<>();
        HierarchyNodeDto root = virtual(ALL_ID, "Все объекты");
        data.addRootItems(root);
        for (HierarchyNodeDto d : nodes) {
            if (!visible.contains(d.id())) continue;
            HierarchyNodeDto parent = nearestVisibleParent(d, visible, cats);
            data.addItem(parent != null ? parent : root, d);
        }
        if (f.isEmpty() || contains("непривязанные", f) || contains("unsigned", f)) {
            data.addItem(root, virtual(UNASSIGNED_ID, "Непривязанные (unsigned)"));
        }

        // Выбранный узел мог исчезнуть (скрыли категории / фильтр) — сбрасываем
        // выбор на «Все объекты», иначе таблица показывает старую ветвь.
        Long keep = selection.kind() == Kind.NODE ? selection.id() : null;
        boolean keepVisible = keep != null && visible.contains(keep);
        if (selection.kind() == Kind.NODE && !keepVisible) {
            selection = Sel.all();
        }

        suppressTreeSelection = true;
        try {
            tree.setDataProvider(new TreeDataProvider<>(data));
            tree.expandRecursively(List.of(root), EXPAND_LEVELS);
            if (keepVisible) {
                tree.select(byId.get(keep));
            } else if (selection.kind() == Kind.UNASSIGNED) {
                tree.select(virtual(UNASSIGNED_ID, "Непривязанные (unsigned)"));
            } else {
                tree.select(root);
            }
        } finally {
            suppressTreeSelection = false;
        }
        updateTreeSummary();
    }

    /** Единственный владелец текста сводки под деревом. */
    private void updateTreeSummary() {
        treeSummary.setText("Объектов: " + visibleNodeCount
                + " · непривязанных тегов: " + unassigned.total());
    }

    private HierarchyNodeDto nearestVisibleParent(HierarchyNodeDto d, Set<Long> visible, boolean cats) {
        Long p = parentOf.get(d.id());
        int guard = 0;
        while (p != null && guard++ < MAX_DEPTH) {
            HierarchyNodeDto pd = byId.get(p);
            if (pd == null) return null;
            boolean hiddenCat = !cats && pd.nodeType() == HierarchyNodeType.CATEGORY;
            if (!hiddenCat && visible.contains(p)) return pd;
            p = parentOf.get(p);
        }
        return null;
    }

    private static HierarchyNodeDto virtual(long id, String name) {
        return new HierarchyNodeDto(id, null, name, name, null, null, 0, name, name);
    }

    private Cnt cntOf(HierarchyNodeDto d) {
        if (d.id() == null) return Cnt.ZERO;
        if (d.id() == ALL_ID) return all;
        if (d.id() == UNASSIGNED_ID) return unassigned;
        return counters.getOrDefault(d.id(), Cnt.ZERO);
    }

    private static Sel selOf(HierarchyNodeDto d) {
        if (d.id() == null || d.id() == ALL_ID) return Sel.all();
        if (d.id() == UNASSIGNED_ID) return Sel.unassigned();
        return Sel.node(d.id());
    }

    /**
     * Применить УЖЕ загруженный снапшот к центральной таблице.
     * Без БД и без пересчёта счётчиков: по мини-ТЗ счётчики относятся ко всему
     * поддереву и не зависят от фильтров таблицы. Сводку дерева не пишем.
     */
    private void reloadTags() {
        if (tree.getDataProvider() != null) {
            tree.getDataProvider().refreshAll();
        }
        List<Tag> scope = scopeTags();
        List<Tag> shown = filter(scope);
        valueSpans.clear();
        valueTypes.clear();
        spanSignature.clear();
        gridProvider.getItems().clear();
        gridProvider.getItems().addAll(shown);
        gridProvider.refreshAll();
        context.setText(branchLabel() + " — показано " + shown.size() + " из " + scope.size());
        if (selectedTag != null && shown.stream()
                .noneMatch(t -> Objects.equals(t.getId(), selectedTag.getId()))) {
            selectedTag = null;
            grid.deselectAll();
            renderCard(null);
        }
        updateMoveBarState();
    }

    private List<Tag> scopeTags() {
        if (selection.kind() == Kind.ALL) return snapshot;
        if (selection.kind() == Kind.UNASSIGNED) {
            return snapshot.stream().filter(t -> t.getHierarchyNode() == null).toList();
        }
        Set<Long> ids = Boolean.TRUE.equals(includeSub.getValue())
                ? subtree(selection.id()) : Set.of(selection.id());
        return snapshot.stream()
                .filter(t -> t.getHierarchyNode() != null && ids.contains(t.getHierarchyNode().getId()))
                .toList();
    }

    /** Состав узла: сам узел и все потомки (виртуальные — весь парк / без привязки). */
    private List<Tag> tagsOfNode(HierarchyNodeDto d) {
        return tagsOfNode(d, true);
    }

    /**
     * Теги объекта: только его собственные либо всё поддерево.
     * Работает из снапшота и кэша поддеревьев — без обращения к БД.
     */
    private List<Tag> tagsOfNode(HierarchyNodeDto d, boolean recursive) {
        long id = d.id() == null ? 0L : d.id();
        if (id == ALL_ID) {
            return snapshot;
        }
        if (id == UNASSIGNED_ID) {
            return snapshot.stream()
                    .filter(t -> t.getHierarchyNode() == null)
                    .toList();
        }
        Set<Long> scope = recursive ? subtree(id) : Set.of(id);
        return snapshot.stream()
                .filter(t -> t.getHierarchyNode() != null
                        && scope.contains(t.getHierarchyNode().getId()))
                .toList();
    }

    /** Поддерево в памяти по parent-карте, с защитой от цикла; кэш на цикл загрузки. */
    private Set<Long> subtree(Long rootId) {
        Set<Long> cached = subtreeCache.get(rootId);
        if (cached != null) return cached;
        Set<Long> out = new LinkedHashSet<>();
        out.add(rootId);
        boolean grew = true;
        int guard = 0;
        while (grew && guard++ < MAX_DEPTH) {
            grew = false;
            for (HierarchyNodeDto d : nodes) {
                Long p = parentOf.get(d.id());
                if (p != null && out.contains(p) && out.add(d.id())) grew = true;
            }
        }
        Set<Long> frozen = Set.copyOf(out);
        subtreeCache.put(rootId, frozen);
        return frozen;
    }

    private List<Tag> filter(List<Tag> in) {
        String f = tagSearch.getValue() == null ? "" : tagSearch.getValue().trim().toLowerCase();
        OpcDaConnection srv = serverFilter.getValue();
        DataType type = typeFilter.getValue();
        String q = qualityFilter.getValue();
        return in.stream()
                .filter(t -> f.isEmpty() || contains(t.getName(), f)
                        || contains(t.getSourceItemId(), f) || contains(t.getDescription(), f))
                .filter(t -> srv == null || (t.getConnection() != null
                        && srv.getId().equals(t.getConnection().getId())))
                .filter(t -> type == null || type == t.getDataType())
                .filter(t -> q == null || q.equals(bucket(t)))
                .filter(this::matchesPubFilter)
                .sorted(Comparator.comparing(Tag::getId,
                        Comparator.nullsLast(Comparator.naturalOrder())))
                .toList();
    }

    private String branchLabel() {
        if (selection.kind() == Kind.ALL) return "Все объекты";
        if (selection.kind() == Kind.UNASSIGNED) return "Непривязанные (unsigned)";
        HierarchyNodeDto d = byId.get(selection.id());
        return d != null ? d.path() : "Объект #" + selection.id();
    }

    private String pathOf(Tag t) {
        if (t.getHierarchyNode() == null) return "Непривязанные (unsigned)";
        HierarchyNodeDto d = byId.get(t.getHierarchyNode().getId());
        return d != null ? d.path() : "Объект #" + t.getHierarchyNode().getId();
    }

    private String bucket(Tag t) {
        var tv = tagRegistry.getTagValue(t.getId()).orElse(null);
        if (tv == null || tv.getQuality() == null) return "Нет данных";
        return Quality.of(tv.getQuality()).baseLabel();
    }

    // ================= редактор / удаление тега =================

    private void openEditor(Long tagId) {
        cardPanel.removeAll();
        tagDialog.setOnCancelCallback(() -> renderCard(selectedTag));
        if (tagId == null) {
            Tag probe = new Tag();
            if (selection.kind() == Kind.NODE) {
                hierarchyService.findById(selection.id()).ifPresent(probe::setHierarchyNode);
            }
            tagDialog.edit(probe);
        } else {
            tagService.findById(tagId).ifPresentOrElse(tagDialog::edit,
                    () -> Notification.show("Тег не найден"));
        }
        cardPanel.add(tagDialog);
        cardPanel.expand(tagDialog);
    }

    private void confirmDeleteTag(Tag t) {
        ConfirmDialog d = new ConfirmDialog();
        d.setHeader("Удалить тег");
        d.setText("Удалить '" + t.getName() + "'? История и журнал алармов сохранятся.");
        d.setCancelable(true);
        d.setConfirmText("Удалить");
        d.setConfirmButtonTheme("error primary");
        d.addConfirmListener(e -> {
            tagService.delete(t.getId());
            selectedTag = null;
            renderCard(null);
            reloadAll();
            Notification.show("Тег удалён", 2000, Notification.Position.BOTTOM_END);
        });
        d.open();
    }

    // ================= утилиты =================

    private String qualityOf(Tag t) {
        return tagRegistry.getTagValue(t.getId())
                .map(TagRegistry.TagValue::getQuality).orElse("Bad_NotRegistered");
    }

    private boolean hasAlarm(Tag t) {
        return hasAlarm(tagRegistry.getTagValue(t.getId()).orElse(null));
    }

    /** Перегрузка для уже полученного значения — без второго lookup реестра. */
    private boolean hasAlarm(TagRegistry.TagValue tv) {
        if (tv == null || tv.getAttributes() == null) return false;
        for (var e : tv.getAttributes().entrySet()) {
            if (e.getKey() != null && e.getKey().endsWith(".alarm")
                    && e.getValue() != null && e.getValue().asBoolean(false)) return true;
        }
        return false;
    }

    private static String qualityColor(String q) {
        if (q == null) return "var(--lumo-secondary-text-color)";
        return switch (Quality.of(q).level()) {
            case GOOD -> "var(--lumo-success-color)";
            case UNCERTAIN -> "var(--lumo-warning-color)";
            case BAD -> "var(--lumo-error-color)";
        };
    }

    private static boolean contains(String s, String lower) {
        return s != null && s.toLowerCase().contains(lower);
    }

    private static String nz(String s) { return s == null ? "" : s; }

    private static String str(Double v) { return v == null ? "—" : String.valueOf(v); }

    private static Button toolBtn(VaadinIcon icon, String tooltip, ButtonVariant variant) {
        Button b = new Button(new Icon(icon));
        b.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        if (variant != null) b.addThemeVariants(variant);
        b.setTooltipText(tooltip);
        return b;
    }

    private static Span num(int v, String color) {
        Span s = new Span(String.valueOf(v));
        s.addClassNames(LumoUtility.FontSize.XSMALL);
        s.getStyle().set("color", v > 0 ? color : "var(--lumo-tertiary-text-color)");
        return s;
    }

    private boolean canEdit() {
        var auth = new VaadinAwareSecurityContextHolderStrategy().getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated()) return false;
        return auth.getAuthorities().stream().anyMatch(a ->
                "ROLE_ADMIN".equals(a.getAuthority()) || "ROLE_OPERATOR".equals(a.getAuthority()));
    }

    // ================= жизненный цикл =================

    @Override
    protected void onAttach(AttachEvent event) {
        super.onAttach(event);
        UI ui = event.getUI();
        UiPollRegistry.acquire(ui, 1000);
        unsubscribe = broadcaster.subscribe(ev -> dirty = true);
        poll = ui.addPollListener(e -> {
            long now = System.currentTimeMillis();
            if (dirty && now - lastReloadAt > RELOAD_THROTTLE_MS) {
                dirty = false;
                lastReloadAt = now;
                reloadAll();
                return;
            }
            valueSpans.keySet().forEach(this::applyValue);
            updateLive(selectedTag);
            // Счётчики дерева должны жить: качество меняется симулятором/обрывами,
            // а config-событий при этом нет — раньше Good/Bad «замерзали».
            if (now - lastCountersAt > COUNTERS_REFRESH_MS) {
                lastCountersAt = now;
                computeCounters();
                if (tree.getDataProvider() != null) tree.getDataProvider().refreshAll();
                updateTreeSummary();
            }
        });
    }

    @Override
    protected void onDetach(DetachEvent event) {
        if (poll != null) { poll.remove(); poll = null; }
        if (unsubscribe != null) { unsubscribe.run(); unsubscribe = null; }
        UiPollRegistry.release(event.getUI());
        super.onDetach(event);
    }
}