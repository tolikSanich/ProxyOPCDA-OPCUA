package com.opcproxy.ui.views;

import com.opcproxy.calc.CalcDependencyValidator;
import com.opcproxy.csv.CsvConnectionService;
import com.opcproxy.csv.CsvFormatService;
import com.opcproxy.csv.CsvTagService;
import com.opcproxy.history.HistoryQueryService;
import com.opcproxy.opcda.ConnectionState;
import com.opcproxy.opcda.OpcDaConnectionManager;
import com.opcproxy.opcda.aropc.ArOpcImportService;
import com.opcproxy.opcda.async.ConnectionTestService;
import com.opcproxy.opcda.async.OpcDaExecutorService;
import com.opcproxy.opcda.discovery.OpcDaDiscoveryService;
import com.opcproxy.persistence.entity.OpcDaConnection;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.enums.SourceType;
import com.opcproxy.persistence.repository.IntervalProfileRepository;
import com.opcproxy.persistence.repository.OpcDaConnectionRepository;
import com.opcproxy.security.PasswordCipher;
import com.opcproxy.tags.TagRegistry;
import com.opcproxy.ui.MainLayout;
import com.opcproxy.ui.components.TagRenderers;
import com.opcproxy.ui.components.TrendDialog;
import com.opcproxy.ui.components.UiKit;
import com.opcproxy.ui.components.ViewHeader;
import com.opcproxy.ui.live.LiveUpdatePump;
import com.opcproxy.ui.live.TagLiveStateStore;
import com.opcproxy.ui.services.*;
import com.opcproxy.ui.views.plant.TagCardPanel;
import com.vaadin.flow.component.AttachEvent;
import com.vaadin.flow.component.DetachEvent;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.confirmdialog.ConfirmDialog;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.grid.GridVariant;
import com.vaadin.flow.component.grid.contextmenu.GridContextMenu;
import com.vaadin.flow.component.grid.contextmenu.GridMenuItem;
import com.vaadin.flow.component.html.Anchor;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.Hr;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.Icon;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.notification.NotificationVariant;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.splitlayout.SplitLayout;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.data.provider.ListDataProvider;
import com.vaadin.flow.data.renderer.LitRenderer;
import com.vaadin.flow.data.value.ValueChangeMode;
import com.vaadin.flow.router.PageTitle;
import com.vaadin.flow.router.Route;
import com.vaadin.flow.spring.security.VaadinAwareSecurityContextHolderStrategy;
import jakarta.annotation.security.PermitAll;
import lombok.extern.slf4j.Slf4j;

import java.util.*;

/**
 * «Servers &amp; Tags»: мастер (подключения DA) — детайли (теги) — карточка.
 *
 * <p>Что сделано против прежней версии:
 * <ul>
 *   <li>удалён мёртвый код завода ({@code plantGrid/plantLeft/plantRight},
 *       {@code rebuildPlantLayout}, {@code persistLayout/restoreLayout},
 *       {@code applyViewMode}): экран завода живёт отдельным роутом, а
 *       перемонтаж {@code SplitLayout} и localStorage-восстановление давали
 *       лишний JS round-trip на загрузке и пустые колонки;</li>
 *   <li>горячие ячейки (значение, качество, метки, статус сервера, счётчик
 *       тегоов) больше не {@code addComponentColumn} — {@code LitRenderer}
 *       c инлайновыми стилями: ноль серверных компонентов на строку;</li>
 *   <li>поллинг заменён на {@link LiveUpdatePump} + {@code @Push}:
 *       перерисовываются только строки, где реально сменилось значение;
 *       {@code refreshAll()} на всю деталь и {@code masterGrid.refreshAll()}
 *       каждый такт удалены — это и был главный источник «задержки»;</li>
 *   <li>{@code qualitySignature()} (хэш по всем тегам каждый такт) и разбор
 *       JSON атрибутов в рендерах заменены кэшем {@link TagLiveStateStore};</li>
 *   <li>компактная тема и «карточка-панели» — как в экране структуры завода,
 *       обе панели используют один и тот же {@link TagCardPanel}.</li>
 * </ul>
 */
@Slf4j
@PageTitle("Серверы и теги")
@Route(value = "masterdetail", layout = MainLayout.class)
@PermitAll
public class MasterDetailView extends VerticalLayout {

    private static final long PLANT_UNASSIGNED_ID = -1L;
    /** Троттлинг перерисовки строк: компонентные рендереры дороги. */
    private static final long ROW_REFRESH_MS = 1000;
    /** Потолок строк за проход ≈ видимые строки грида + запас. */
    private static final int MAX_ROWS_PER_PASS = 120;
    private volatile long lastRowRefreshAt;

    private final transient TagConfigBroadcaster tagConfigBroadcaster;
    private final transient HistoryQueryService historyQueryService;
    private final transient OpcDaConnectionManager connectionManager;
    private final transient CsvConnectionService csvConnectionService;
    private final transient CsvTagService csvTagService;
    private final transient CsvFormatService csvFormatService;
    private final transient ConnectionService connectionService;
    private final transient TagService tagService;
    private final transient TagRegistry tagRegistry;
    private final transient UserOpcService userOpcService;
    private final transient OpcDaExecutorService executor;
    private final transient OpcDaDiscoveryService discoveryService;
    private final transient PasswordCipher passwordCipher;
    private final transient HierarchyService hierarchyService;
    private final transient ConnectionStatusBroadcaster statusBroadcaster;
    private final transient ConnectionTestService connectionTestService;
    private final transient ArOpcImportService arOpcImportService;

    private final Grid<OpcDaConnection> masterGrid = new Grid<>(OpcDaConnection.class, false);
    private final Grid<Tag> detailGrid = new Grid<>(Tag.class, false);
    private final ListDataProvider<OpcDaConnection> masterProvider =
            new ListDataProvider<>(new ArrayList<>());
    private final ListDataProvider<Tag> detailProvider = new ListDataProvider<>(new ArrayList<>());
    /** Колонки UA/MQTT ставятся ровно один раз за жизнь грида. */
    private boolean publicationColumnsInstalled = false;
    private final TextField serverFilter = new TextField();
    private final ComboBox<ConnectionState> serverStatusFilter = new ComboBox<>();
    private final TextField tagFilter = new TextField();
    private final Checkbox onlyActiveServers = new Checkbox("Только активные серверы");
    private final Checkbox onlyGoodTags = new Checkbox("Только Good");
    /** Фильтр по маршруту публикации: UA / MQTT / никуда. */
    private final ComboBox<String> pubFilter = new ComboBox<>();
    private final ComboBox<com.opcproxy.ui.dto.HierarchyNodeDto> plantFilter = new ComboBox<>();
    private final Button clearFindBtn = new Button("Сбросить поиск");
    /** п.3.6: в комбобоксе структуры показывать только объекты с привязанными тегами. */
    private final Checkbox onlyWithTags = new Checkbox("Только с тегами");

    private final Span masterCaption = new Span();
    private final Span detailCaption = new Span();
    private final TagCardPanel card;
    private final TagLiveStateStore live;

    private final ConnectionsDialog connectionsDialog;
    private final TagDialog tagDialog;

    private OpcDaConnection selectedServer;
    private List<Tag> tagSnapshot = List.of();
    private List<OpcDaConnection> serverSnapshot = List.of();
    private final Map<Long, int[]> connCounters = new HashMap<>();
    private final Map<Long, Integer> connSignatures = new HashMap<>();

    private List<com.opcproxy.ui.dto.HierarchyNodeDto> plantNodes = List.of();
    private Set<Long> plantSubtreeIds = Set.of();
    private Set<Long> findFilterIds;
    private boolean plantFilterSilent;

    private LiveUpdatePump pump;
    private Runnable tagConfigUnsubscribe;
    private Runnable statusUnsubscribe;
    private TrendDialog trend;
    private volatile boolean snapshotDirty;
    private final boolean canEdit;

    @SuppressWarnings("deprecation")
    public MasterDetailView(TagConfigBroadcaster tagConfigBroadcaster,
                            HistoryQueryService historyQueryService,
                            OpcDaConnectionManager connectionManager,
                            CsvConnectionService csvConnectionService,
                            CsvTagService csvTagService,
                            CsvFormatService csvFormatService,
                            ConnectionService connectionService,
                            TagService tagService,
                            TagRegistry tagRegistry,
                            OpcDaConnectionRepository connectionRepository,
                            ConnectionStatusBroadcaster statusBroadcaster,
                            IntervalProfileRepository profileRepository,
                            CalcDependencyValidator calcValidator,
                            ConnectionTestService connectionTestService,
                            UserOpcService userOpcService,
                            OpcDaExecutorService executor,
                            OpcDaDiscoveryService discoveryService,
                            PasswordCipher passwordCipher,
                            HierarchyService hierarchyService,
                            ArOpcImportService arOpcImportService) {
        this.tagConfigBroadcaster = tagConfigBroadcaster;
        this.historyQueryService = historyQueryService;
        this.connectionManager = connectionManager;
        this.csvConnectionService = csvConnectionService;
        this.csvTagService = csvTagService;
        this.csvFormatService = csvFormatService;
        this.connectionService = connectionService;
        this.tagService = tagService;
        this.tagRegistry = tagRegistry;
        this.userOpcService = userOpcService;
        this.executor = executor;
        this.discoveryService = discoveryService;
        this.passwordCipher = passwordCipher;
        this.hierarchyService = hierarchyService;
        this.statusBroadcaster = statusBroadcaster;
        this.connectionTestService = connectionTestService;
        this.arOpcImportService = arOpcImportService;
        this.live = new TagLiveStateStore(tagRegistry);
        this.card = new TagCardPanel(live);
        this.canEdit = resolveCanEdit();

        this.connectionsDialog = new ConnectionsDialog(connectionService, connectionTestService,
                userOpcService, this::refreshMaster, discoveryService, passwordCipher);
        this.tagDialog = new TagDialog(tagService, connectionRepository, calcValidator,
                () -> {
                    refreshDetail();
                    refreshMaster();
                    Tag cur = card.shownTag();
                    if (cur != null) {
                        tagService.findById(cur.getId()).ifPresent(t -> {
                            detailGrid.select(t);
                            card.render(t);
                        });
                    }
                },
                profileRepository, hierarchyService);

        UiKit.compact(this);
        getElement().getClassList().add("opc-view");
        setSizeFull();
        getStyle().set("display", "flex").set("flex-direction", "column")
                .set("padding", "0").set("gap", "0").set("min-height", "0");

        add(buildBar());
        add(buildFilters());
        SplitLayout body = buildSplit();
        body.getStyle().set("flex", "1 1 auto").set("min-height", "0");
        add(body);

        refreshMaster();
    }

    // ==================================================================
    // Разметка
    // ==================================================================

    private Div buildBar() {
        masterCaption.getElement().getClassList().add("opc-bar__note");
        // Единая шапка: заголовок «Серверы и теги» + переключатель режима + счётчики
        ViewHeader header = new ViewHeader(ViewHeader.Mode.SERVERS, masterCaption);
        Div bar = new Div(header);
        bar.getStyle().set("flex", "none");
        return bar;
    }

    private Div buildFilters() {
        serverFilter.setPlaceholder("Сервер: имя / хост / ProgID…");
        serverFilter.setPrefixComponent(VaadinIcon.SEARCH.create());
        serverFilter.setClearButtonVisible(true);
        serverFilter.setValueChangeMode(ValueChangeMode.LAZY);
        serverFilter.setValueChangeTimeout(180);
        serverFilter.addValueChangeListener(e -> refreshMaster());
        serverFilter.getStyle().set("width", "220px").set("flex", "1 1 auto").set("min-width", "120px");

        serverStatusFilter.setItems(ConnectionState.values());
        serverStatusFilter.setItemLabelGenerator(ConnectionState::name);
        serverStatusFilter.setPlaceholder("Статус");
        serverStatusFilter.setClearButtonVisible(true);
        serverStatusFilter.getStyle().set("width", "130px").set("flex", "none");
        serverStatusFilter.addValueChangeListener(e -> refreshMaster());

        tagFilter.setPlaceholder("Тег: имя / ItemID / описание…");
        tagFilter.setClearButtonVisible(true);
        tagFilter.setPrefixComponent(VaadinIcon.SEARCH.create());
        tagFilter.setValueChangeMode(ValueChangeMode.LAZY);
        tagFilter.setValueChangeTimeout(180);
        tagFilter.addValueChangeListener(e -> refreshDetail());
        tagFilter.getStyle().set("width", "220px").set("flex", "1 1 auto").set("min-width", "120px");

        onlyActiveServers.getStyle().set("font-size", "11px").set("flex", "none");
        onlyActiveServers.addValueChangeListener(e -> refreshMaster());
        onlyGoodTags.getStyle().set("font-size", "11px").set("flex", "none");
        onlyGoodTags.addValueChangeListener(e -> refreshDetail());

        plantFilter.setItemLabelGenerator(d -> d.id() != null && d.id() == PLANT_UNASSIGNED_ID
                ? "Непривязанные (unsigned)" : d.path());
        plantFilter.setPlaceholder("Объект структуры");
        plantFilter.setClearButtonVisible(true);
        plantFilter.getStyle().set("width", "180px").set("flex", "none");
        plantFilter.setTooltipText("Теги объекта и всех вложенных; «Непривязанные» — без привязки");
        plantFilter.addValueChangeListener(e -> {
            if (plantFilterSilent) {
                return;
            }
            recomputePlantSubtree();
            refreshDetail();
        });

        // п.3.6: фильтр «только с тегами» пересобирает список объектов
        onlyWithTags.getStyle().set("font-size", "11px").set("flex", "none");
        onlyWithTags.setTooltipText("В комбобоксе структуры — только объекты, "
                + "в поддереве которых есть привязанные теги");
        onlyWithTags.addValueChangeListener(e -> reloadPlantFilterItems());
        reloadPlantFilterItems();

        clearFindBtn.addThemeVariants(ButtonVariant.LUMO_TERTIARY_INLINE, ButtonVariant.LUMO_SMALL);
        clearFindBtn.setVisible(false);
        clearFindBtn.addClickListener(e -> applyFindFilter(null));

        pubFilter.setItems("Нет в OPC UA", "Нет в MQTT", "Нигде", "Везде");
        pubFilter.setPlaceholder("Публикация");
        pubFilter.setClearButtonVisible(true);
        pubFilter.getStyle().set("width", "150px").set("flex", "none");
        pubFilter.setTooltipText("Фильтр по маршруту: где тег НЕ публикуется");
        pubFilter.addValueChangeListener(e -> refreshDetail());

        Div row = new Div(serverFilter, serverStatusFilter, tagFilter, plantFilter,
                onlyActiveServers, onlyGoodTags, onlyWithTags, pubFilter, clearFindBtn);
        row.getElement().getClassList().add("opc-filters");
        row.getStyle().set("display", "flex").set("align-items", "center").set("gap", "5px")
                .set("flex-wrap", "nowrap").set("overflow-x", "auto").set("padding", "4px 6px")
                .set("border-bottom", "1px solid var(--lumo-contrast-10pct)").set("flex", "none");
        return row;
    }
    private SplitLayout buildSplit() {
        buildMasterGrid();
        buildDetailGrid();
        card.pathResolver(this::pathOfTag);
        card.serverStatus(this::serverStatusText);
        card.simulation(this::simInfo);
        card.actions(new TagCardPanel.Actions() {
            @Override
            public boolean canEdit() {
                return canEdit;
            }

            @Override
            public void edit(Tag tag) {
                editTag(tag.getId());
            }

            @Override
            public void trend(Tag tag) {
                openTrend(tag);
            }

            @Override
            public void history(Tag tag) {
                openHistory(tag);
            }

            @Override
            public void setEnabled(Tag tag, boolean enabled) {
                toggleTag(tag, enabled);
            }
        });

        Div masterPanel = buildMasterPanel();
        Div detailPanel = buildDetailPanel();

        SplitLayout detailSplit = new SplitLayout(detailPanel, card);
        detailSplit.setSizeFull();
        detailSplit.setSplitterPosition(66);
        detailSplit.getStyle().set("min-height", "0");

        SplitLayout root = new SplitLayout(masterPanel, detailSplit);
        root.setOrientation(SplitLayout.Orientation.VERTICAL);
        root.setSizeFull();
        root.setSplitterPosition(32);
        root.getStyle().set("min-height", "0");
        masterPanel.getElement().getClassList().add("opc-pane");
        detailPanel.getElement().getClassList().add("opc-pane");
        card.getElement().getClassList().add("opc-pane");
        card.getElement().getClassList().add("opc-pane--card");
        return root;
    }

    private Div buildMasterPanel() {
        boolean canEdit = this.canEdit;
        Button addServer = UiKit.iconBtn(VaadinIcon.PLUS_CIRCLE, "Добавить сервер",
                ButtonVariant.LUMO_PRIMARY);
        addServer.setVisible(canEdit);
        addServer.addClickListener(e -> connectionsDialog.edit(null));
        Button editServer = UiKit.iconBtn(VaadinIcon.EDIT, "Править выбранный сервер");
        editServer.setVisible(canEdit);
        editServer.addClickListener(e -> withSelectedMaster(c ->
                connectionsDialog.edit(connectionService.findById(c.getId()).orElse(null))));
        Button copyServer = UiKit.iconBtn(VaadinIcon.COPY, "Копировать выбранный сервер");
        copyServer.addClickListener(e -> withSelectedMaster(this::copyServerDialog));
        Button reconnect = UiKit.iconBtn(VaadinIcon.REFRESH, "Переподключить выбранный");
        reconnect.addClickListener(e -> withSelectedMaster(c -> {
            connectionService.reconnect(c.getId());
            refreshMaster();
        }));
        Button deleteServer = UiKit.iconBtn(VaadinIcon.TRASH, "Удалить выбранный сервер",
                ButtonVariant.LUMO_ERROR);
        deleteServer.setVisible(canEdit);
        deleteServer.addClickListener(e -> withSelectedMaster(this::confirmDeleteServer));
        Button startAll = UiKit.textBtn("Запустить все", VaadinIcon.FORWARD,
                ButtonVariant.LUMO_SUCCESS);
        startAll.addClickListener(e -> startAllServers());
        Button disableAll = UiKit.textBtn("Остановить все", null, ButtonVariant.LUMO_ERROR);
        disableAll.addClickListener(e -> setAllServers(false));
        Button enableAll = UiKit.textBtn("Включить все", null, ButtonVariant.LUMO_SUCCESS);
        enableAll.addClickListener(e -> setAllServers(true));

        Span spacer = new Span();
        spacer.getStyle().set("flex", "1 1 auto");
        Div toolbar = new Div(addServer, editServer, copyServer, reconnect, deleteServer,
                spacer, startAll, enableAll, disableAll);
        toolbar.getElement().getClassList().add("opc-toolbar");
        toolbar.getStyle().set("display", "flex").set("align-items", "center").set("gap", "3px")
                .set("padding", "3px 6px").set("flex", "none")
                .set("border-bottom", "1px solid var(--lumo-contrast-10pct)");

        Div panel = new Div(toolbar, masterGrid);
        panel.getStyle().set("display", "flex").set("flex-direction", "column")
                .set("min-height", "0").set("height", "100%");
        masterGrid.getStyle().set("flex", "1 1 auto").set("min-height", "0");
        return panel;
    }

    private Div buildDetailPanel() {
        Button addTag = UiKit.iconBtn(VaadinIcon.PLUS, "Добавить тег", ButtonVariant.LUMO_PRIMARY);
        addTag.setVisible(canEdit);
        addTag.addClickListener(e -> openTagDialogForCreate(selectedServer));
        Button editTagBtn = UiKit.iconBtn(VaadinIcon.EDIT, "Править выбранный тег");
        editTagBtn.setVisible(canEdit);
        editTagBtn.addClickListener(e -> withSelectedTag(t -> editTag(t.getId())));
        Button copyTag = UiKit.iconBtn(VaadinIcon.COPY, "Копировать выбранный тег");
        copyTag.addClickListener(e -> withSelectedTag(this::copyTagAction));
        Button enableTag = UiKit.iconBtn(VaadinIcon.CHECK_CIRCLE, "Включить тег",
                ButtonVariant.LUMO_SUCCESS);
        enableTag.addClickListener(e -> withSelectedTag(t -> toggleTag(t, true)));
        Button disableTag = UiKit.iconBtn(VaadinIcon.CLOSE_CIRCLE, "Выключить тег",
                ButtonVariant.LUMO_ERROR);
        disableTag.addClickListener(e -> withSelectedTag(t -> toggleTag(t, false)));
        Button deleteTag = UiKit.iconBtn(VaadinIcon.TRASH, "Удалить тег", ButtonVariant.LUMO_ERROR);
        deleteTag.setVisible(canEdit);
        deleteTag.addClickListener(e -> withSelectedTag(this::confirmDeleteTag));
        Button findTag = UiKit.iconBtn(VaadinIcon.SEARCH, "Найти тег");
        findTag.addClickListener(e -> openTagSearchDialog());
        Button trendBtn = UiKit.iconBtn(VaadinIcon.CHAT, "Живой тренд выбранного тега");
        trendBtn.addClickListener(e -> withSelectedTag(this::openTrend));
        Button enableAllTags = UiKit.textBtn("Включить все", null, ButtonVariant.LUMO_SUCCESS);
        enableAllTags.addClickListener(e -> setAllVisibleTags(true));
        Button disableAllTags = UiKit.textBtn("Выключить все", null, ButtonVariant.LUMO_ERROR);
        disableAllTags.addClickListener(e -> setAllVisibleTags(false));

        Span spacer = new Span();
        spacer.getStyle().set("flex", "1 1 auto");
        Div toolbar = new Div(detailCaption, addTag, editTagBtn, copyTag, enableTag, disableTag,
                deleteTag, spacer, findTag, trendBtn, enableAllTags, disableAllTags);
        toolbar.getElement().getClassList().add("opc-toolbar");
        toolbar.getStyle().set("display", "flex").set("align-items", "center").set("gap", "3px")
                .set("padding", "3px 6px").set("flex", "none")
                .set("border-bottom", "1px solid var(--lumo-contrast-10pct)");

        Div panel = new Div(toolbar, detailGrid);
        panel.getStyle().set("display", "flex").set("flex-direction", "column")
                .set("min-height", "0").set("height", "100%");
        detailGrid.getStyle().set("flex", "1 1 auto").set("min-height", "0");
        return panel;
    }

    // ==================================================================
    // Гриды
    // ==================================================================

    private void buildMasterGrid() {
        masterGrid.setSizeFull();
        masterGrid.addThemeVariants(GridVariant.LUMO_COMPACT, GridVariant.LUMO_NO_BORDER);
        masterGrid.getElement().getClassList().add("opc-grid");
        masterGrid.setSelectionMode(Grid.SelectionMode.SINGLE);
        masterGrid.addColumn(OpcDaConnection::getName).setHeader("Имя")
                .setFlexGrow(2).setSortable(true).setResizable(true);
        masterGrid.addColumn(OpcDaConnection::getHost).setHeader("Хост")
                .setFlexGrow(1).setResizable(true);
        masterGrid.addColumn(c -> c.getProgIdOrClsid() == null ? "—" : c.getProgIdOrClsid())
                .setHeader("ProgID / CLSID").setFlexGrow(2).setResizable(true);
        masterGrid.addColumn(renderStatus()).setHeader("Статус").setWidth("116px").setFlexGrow(0);
        masterGrid.addColumn(renderCounts()).setHeader("Теги good/всего")
                .setWidth("104px").setFlexGrow(0);
        masterGrid.setDataProvider(masterProvider);
        masterGrid.setPartNameGenerator(this::masterRowPart);
        masterGrid.addSelectionListener(e -> e.getFirstSelectedItem()
                .ifPresentOrElse(this::selectServer, this::clearServerSelection));


        installMasterContextMenu();
    }

    private void buildDetailGrid() {
        detailGrid.setSizeFull();
        detailGrid.addThemeVariants(GridVariant.LUMO_COMPACT, GridVariant.LUMO_ROW_STRIPES);
        detailGrid.getElement().getClassList().add("opc-grid");
        detailGrid.setSelectionMode(Grid.SelectionMode.SINGLE);
        detailGrid.setColumnReorderingAllowed(true);

        detailGrid.addColumn(Tag::getName).setHeader("Тег").setFlexGrow(2)
                .setSortable(true).setResizable(true);
        detailGrid.addColumn(this::connectionNameOf).setHeader("Сервер").setFlexGrow(1)
                .setSortable(true).setResizable(true);
        detailGrid.addColumn(t -> t.getSourceItemId() == null ? "—" : t.getSourceItemId())
                .setHeader("ItemID").setFlexGrow(2).setSortable(true).setResizable(true);
        detailGrid.addColumn(TagRenderers.value(live)).setHeader("Значение · тренд")
                .setWidth("206px").setFlexGrow(0).setResizable(true);
        detailGrid.addColumn(TagRenderers.quality(live)).setHeader("Качество")
                .setWidth("104px").setFlexGrow(0).setResizable(true);
        detailGrid.addColumn(TagRenderers.marks(live)).setHeader("Метки")
                .setWidth("120px").setFlexGrow(0).setResizable(true);
        detailGrid.addColumn(t -> TagRenderers.ts(live, t)).setHeader("Обновл.")
                .setWidth("68px").setFlexGrow(0).setResizable(true);

        detailGrid.setDataProvider(detailProvider);
        detailGrid.setPartNameGenerator(this::detailRowPart);
        detailGrid.asSingleSelect().addValueChangeListener(e -> {
            card.detachEditor();
            card.render(e.getValue());
        });
        detailGrid.addItemDoubleClickListener(e -> {
            if (e.getItem() != null) {
                openTrend(e.getItem());
            }
        });

        GridContextMenu<Tag> menu = detailGrid.addContextMenu();
        menu.addItem(menuItem(VaadinIcon.EYE, "Просмотр"), e -> e.getItem().ifPresent(t -> {
            detailGrid.select(t);
            card.render(t);
        }));
        menu.addItem(menuItem(VaadinIcon.EDIT, "Редактировать"),
                e -> e.getItem().ifPresent(t -> editTag(t.getId())));
        menu.addItem(menuItem(VaadinIcon.PLUS, "Создать"),
                e -> openTagDialogForCreate(selectedServer));
        menu.addItem(menuItem(VaadinIcon.COPY, "Копировать"),
                e -> e.getItem().ifPresent(this::copyTagAction));
        menu.addItem(menuItem(VaadinIcon.TRASH, "Удалить"),
                e -> e.getItem().ifPresent(this::confirmDeleteTag));
        menu.addComponent(new Hr());
        menu.addItem(menuItem(VaadinIcon.CHART_TIMELINE, "Тренд (live)"),
                e -> e.getItem().ifPresent(this::openTrend));
        menu.addItem(menuItem(VaadinIcon.CHART, "История (БД)"),
                e -> e.getItem().ifPresent(this::openHistory));
        menu.addComponent(new Hr());
        // Пара toggle рядом: раньше «Разморозить» стоял до «Аудит», а
        // «Заморозить» после — оператор искал их в разных местах меню.
        GridMenuItem<Tag> unfreeze = menu.addItem(
                menuItem(VaadinIcon.CHECK_CIRCLE, "Разморозить"),
                e -> e.getItem().ifPresent(t -> toggleTag(t, true)));
        GridMenuItem<Tag> freeze = menu.addItem(
                menuItem(VaadinIcon.PAUSE, "Заморозить"),
                e -> e.getItem().ifPresent(t -> toggleTag(t, false)));
        menu.addComponent(new Hr());
        GridMenuItem<Tag> auditItem = menu.addItem(
                menuItem(VaadinIcon.CLIPBOARD_CHECK, "Аудит тега"),
                e -> e.getItem().ifPresent(this::openTagAudit));

        // ФИКС: доступность считается по строке ПОД КУРСОРОМ. ПКМ не меняет
        // выделение Grid, поэтому asSingleSelect() давал другой тег: пункты
        // «Заморозить/Разморозить» включались наоборот либо оба гасли.
        // Тот же API, что в мастер-меню.
        menu.setDynamicContentHandler(t -> {
            boolean row = t != null;
            boolean on = row && Boolean.TRUE.equals(t.getEnabled());
            unfreeze.setEnabled(row && !on);
            freeze.setEnabled(row && on);
            auditItem.setEnabled(row && isAdmin());
            return true;
        });

        installPublicationColumns();
    }
    /** Журнал аудита конфигурации доступен только ADMIN (ТЗ §5.10). */
    @SuppressWarnings("deprecation")
    private static boolean isAdmin() {
        try {
            var auth = new VaadinAwareSecurityContextHolderStrategy()
                    .getContext().getAuthentication();
            return auth != null && auth.isAuthenticated()
                    && auth.getAuthorities().stream()
                    .anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
        } catch (Exception e) {
            return false;
        }
    }

    /** Переход в журнал аудита с фильтром по этому тегу. */
    private void openTagAudit(Tag t) {
        if (!isAdmin()) {
            notify("Журнал аудита доступен только ADMIN", NotificationVariant.LUMO_WARNING);
            return;
        }
        if (t.getId() == null) {
            return;
        }
        getUI().ifPresent(ui -> ui.navigate(AuditView.class,
                new com.vaadin.flow.router.QueryParameters(Map.of(
                        "entityType", List.of("Tag"),
                        "entityId", List.of(String.valueOf(t.getId()))))));
    }

    /** Пилюля статуса подключения: текст + цвет считаются из кэша, без рефлексии. */
    private com.vaadin.flow.data.renderer.LitRenderer<OpcDaConnection> renderStatus() {
        return com.vaadin.flow.data.renderer.LitRenderer
                .<OpcDaConnection>of("""
                        <span title="${item.tip}" style="display:inline-block;padding:0 7px;\\
                        border-radius:999px;font:700 10px/17px var(--lumo-font-family);\\
                        background:${item.bg};color:${item.fg}">${item.s}</span>""")
                .withProperty("s", this::statusText)
                .withProperty("fg", c -> statusFg(c))
                .withProperty("bg", c -> statusBg(c))
                .withProperty("tip", c -> "Сервер «" + c.getName() + "» · " + statusText(c));
    }

    private com.vaadin.flow.data.renderer.LitRenderer<OpcDaConnection> renderCounts() {
        return com.vaadin.flow.data.renderer.LitRenderer
                .<OpcDaConnection>of("""
                        <span style="font:600 11px/16px var(--lumo-font-family);\\
                        font-variant-numeric:tabular-nums;color:${item.c}">${item.n}</span>""")
                .withProperty("n", this::countsText)
                .withProperty("c", c -> {
                    int[] a = connCounters.get(c.getId());
                    if (a == null || a[0] == 0) {
                        return "var(--lumo-tertiary-text-color)";
                    }
                    return a[2] > 0 ? "var(--lumo-error-text-color)"
                            : a[1] == a[0] ? "var(--lumo-success-text-color)"
                            : "var(--lumo-warning-text-color)";
                });
    }

    private String statusText(OpcDaConnection c) {
        // Административное выключение ≠ потеря связи: разные слова и цвета.
        if (!Boolean.TRUE.equals(c.getEnabled())) {
            return "ВЫКЛЮЧЕН";
        }
        ConnectionState st = statusOf(c);
        if (st == ConnectionState.CONNECTED) {
            return "CONNECTED";
        }
        if (st == ConnectionState.CONNECTING) {
            return "ПОДКЛЮЧЕНИЕ";
        }
        if (st == ConnectionState.RECONNECTING) {
            return "ПЕРЕПОДКЛЮЧ.";
        }
        if (st == ConnectionState.DISCONNECTED) {
            return "НЕТ СВЯЗИ";
        }
        return "ОШИБКА";
    }

    private String statusFg(OpcDaConnection c) {
        if (!Boolean.TRUE.equals(c.getEnabled())) {
            return "var(--lumo-tertiary-text-color)";   // серый: решение оператора
        }
        ConnectionState st = statusOf(c);
        if (st == ConnectionState.CONNECTED) {
            return "var(--lumo-success-text-color)";
        }
        if (st == ConnectionState.CONNECTING || st == ConnectionState.RECONNECTING) {
            return "var(--lumo-warning-text-color)";
        }
        return "var(--lumo-error-text-color)";
    }

    private String statusBg(OpcDaConnection c) {
        if (!Boolean.TRUE.equals(c.getEnabled())) {
            return "var(--lumo-contrast-10pct)";
        }
        ConnectionState st = statusOf(c);
        if (st == ConnectionState.CONNECTED) {
            return "var(--lumo-success-color-10pct)";
        }
        if (st == ConnectionState.CONNECTING || st == ConnectionState.RECONNECTING) {
            return "var(--lumo-warning-color-10pct)";
        }
        return "var(--lumo-error-color-10pct)";
    }

    /** Никогда не возвращает null: и статус-менеджер, и сервис могут не ответить. */
    private ConnectionState statusOf(OpcDaConnection c) {
        try {
            ConnectionState st = connectionManager.getReportedState(c.getId());
            if (st != null) {
                return st;
            }
        } catch (Exception ignore) {
            // падаем на сервис
        }
        try {
            ConnectionState st = connectionService.getStatus(c.getId());
            return st == null ? ConnectionState.DISCONNECTED : st;
        } catch (Exception e) {
            return ConnectionState.DISCONNECTED;
        }
    }

    private String countsText(OpcDaConnection c) {
        int[] a = connCounters.get(c.getId());
        return a == null ? "0/0" : a[1] + "/" + a[0];
    }

    private String masterRowPart(OpcDaConnection c) {
        if (!Boolean.TRUE.equals(c.getEnabled())) {
            return "row-server-off";     // серый + зачёркнутое имя
        }
        ConnectionState st = statusOf(c);
        if (st == ConnectionState.CONNECTED) {
            return null;
        }
        return (st == ConnectionState.CONNECTING || st == ConnectionState.RECONNECTING)
                ? "row-warning" : "row-error";
    }

    private String detailRowPart(Tag t) {
        // Фон строки = состояние ДАННЫХ: заморожен / авария / качество.
        // Маршрут публикации (UA/MQTT) фоном не показываем — это не дефект данных.
        if (!Boolean.TRUE.equals(t.getEnabled())) {
            return "row-frozen";
        }
        return UiKit.rowPart(live, t);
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
                .set("color", on ? "var(--lumo-success-text-color)"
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

    /**
     * Две колонки маршрута публикации.
     *
     * <p>LitRenderer вместо ComponentRenderer: refreshItem отправляет только
     * свойства (JSON), серверные Span не создаются. Прежний pubCell делал
     * new Span на каждое обновление строки — при тике насоса это тысячи
     * компонентов в секунду под session-lock (дамп tid 547).
     *
     * <p>Вызывается ровно один раз в конце buildDetailGrid(); guard делает
     * любой повторный вызов no-op (Vaadin накапливает колонки, не заменяет).
     */
    private void installPublicationColumns() {
        if (publicationColumnsInstalled) {
            return;
        }
        publicationColumnsInstalled = true;
        detailGrid.addColumn(pubRenderer(
                        MasterDetailView::uaPublished, MasterDetailView::uaWhy))
                .setHeader("UA").setWidth("52px").setFlexGrow(0);
        detailGrid.addColumn(pubRenderer(
                        MasterDetailView::mqttPublished, MasterDetailView::mqttWhy))
                .setHeader("MQTT").setWidth("62px").setFlexGrow(0);
    }

    /**
     * Общий рендерер индикатора публикации: ✓ зелёный / ✕ серый + tooltip.
     *
     * <p>why типизирован как ValueProvider, а не java.util.function.Function:
     * LitRenderer.withProperty принимает именно ValueProvider (он не наследует
     * Function), поэтому передача Function давала ошибку компиляции.
     * Лямбды mark/color получают целевой тип из контекста и работают как есть.
     */
    private static LitRenderer<Tag> pubRenderer(
            java.util.function.Predicate<Tag> on,
            com.vaadin.flow.function.ValueProvider<Tag, String> why) {
        return LitRenderer.<Tag>of(
                        "<span style=\"font-weight:700;color:${item.color}\" "
                                + "title=\"${item.why}\">${item.mark}</span>")
                .withProperty("mark", t -> on.test(t) ? "✓" : "✕")
                .withProperty("color", t -> on.test(t)
                        ? "var(--lumo-success-text-color)"
                        : "var(--lumo-tertiary-text-color)")
                .withProperty("why", why);
    }

    /** Опубликован ли тег хоть куда-то: учитывает флаги тега И его сервера. */
    private static boolean published(Tag t) {
        OpcDaConnection c = t.getConnection();
        boolean ua = c == null || !Boolean.FALSE.equals(c.getPublishUa());
        boolean mqtt = !Boolean.FALSE.equals(t.getPublishMqtt())
                && (c == null || !Boolean.FALSE.equals(c.getPublishMqtt()));
        return ua || mqtt;
    }

    /** п.2.3: цветные чипы SIM/DEF/ALARM/ARM и ❄ для замороженных. */
    private LitRenderer<Tag> marksRenderer() {
        return LitRenderer.<Tag>of("""
        <span style="display:inline-flex;gap:3px;align-items:center">
          <span style="${item.frozen}">❄</span>
          <span style="${item.sim}">SIM</span>
          <span style="${item.def}">DEF</span>
          <span style="${item.alarm}">${item.alarmText}</span>
        </span>""")
                .withProperty("frozen", t -> Boolean.TRUE.equals(t.getEnabled())
                        ? "display:none" : chip("#0d47a1", "#e3f2fd", "#90caf9"))
                .withProperty("sim", t -> Boolean.TRUE.equals(t.getSimulated())
                        ? chip("#6a1b9a", "#f3e5f5", "#ce93d8") : "display:none")
                .withProperty("def", t -> Boolean.TRUE.equals(t.getUseDefaultValue())
                        ? chip("#e65100", "#fff3e0", "#ffcc80") : "display:none")
                .withProperty("alarm", t -> {
                    var st = live.state(t.getId());
                    if (st == null || st.alarmText() == null) {
                        return "display:none";
                    }
                    return "норма".equals(st.alarmText())
                            ? chip("#2e7d32", "#e8f5e9", "#a5d6a7")
                            : chip("#b71c1c", "#ffebee", "#ef9a9a");
                })
                .withProperty("alarmText", t -> {
                    var st = live.state(t.getId());
                    if (st == null || st.alarmText() == null) {
                        return "";
                    }
                    return "норма".equals(st.alarmText()) ? "ARM" : "ALARM " + st.alarmText();
                });
    }

    private static String chip(String fg, String bg, String border) {
        return "display:inline-block;padding:0 5px;border-radius:8px;"
                + "font:700 9px/15px var(--lumo-font-family);white-space:nowrap;"
                + "color:" + fg + ";background:" + bg + ";border:1px solid " + border;
    }

    private static HorizontalLayout menuItem(VaadinIcon icon, String label) {
        Icon i = icon.create();
        i.setSize("14px");
        HorizontalLayout h = new HorizontalLayout(i, new Span(label));
        h.getElement().getClassList().add("opc-menu-item");
        h.setPadding(false);
        h.setSpacing(false);
        h.setAlignItems(FlexComponent.Alignment.CENTER);
        return h;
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
    // ==================================================================
    // Данные
    // ==================================================================

    private void refreshMaster() {
        serverSnapshot = connectionService.findAll();
        tagSnapshot = tagService.findAll();
        live.refresh(tagSnapshot);
        recomputeConnCounters();
        boolean onlyActive = Boolean.TRUE.equals(onlyActiveServers.getValue());
        String f = serverFilter.getValue() == null ? "" : serverFilter.getValue().trim().toLowerCase();
        ConnectionState st = serverStatusFilter.getValue();
        List<OpcDaConnection> filtered = new ArrayList<>();
        for (OpcDaConnection c : serverSnapshot) {
            if (onlyActive && !Boolean.TRUE.equals(c.getEnabled())) {
                continue;
            }
            if (!f.isEmpty() && !(contains(c.getName(), f) || contains(c.getHost(), f)
                    || contains(c.getProgIdOrClsid(), f))) {
                continue;
            }
            if (st != null && statusOf(c) != st) {
                continue;
            }
            filtered.add(c);
        }
        filtered.sort(Comparator.comparing(OpcDaConnection::getId,
                Comparator.nullsLast(Comparator.naturalOrder())));
        // ФИКС: мутируем backing-коллекцию ПРОВАЙДЕРА, а не её копию.
        // new ArrayList<>(getItems()) создавал копию — clear/addAll не попадали
        // в провайдер: счётчики верные, грид пустой (симптом скриншота).
        masterProvider.getItems().clear();
        masterProvider.getItems().addAll(filtered);
        masterProvider.refreshAll();
        masterCaption.setText("подключений " + filtered.size() + " из " + serverSnapshot.size()
                + " · тегов " + tagSnapshot.size());
        if (selectedServer != null && filtered.stream()
                .noneMatch(c -> Objects.equals(c.getId(), selectedServer.getId()))) {
            masterGrid.deselectAll();
        }
        refreshDetail();
    }
    private void recomputeConnCounters() {
        Map<Long, int[]> next = new HashMap<>();
        for (Tag t : tagSnapshot) {
            if (t.getConnection() == null || t.getConnection().getId() == null) {
                continue;
            }
            int[] a = next.computeIfAbsent(t.getConnection().getId(), k -> new int[3]);
            a[0]++;
            var st = live.state(t.getId());
            if (st != null && st.rank() == TagLiveStateStore.RANK_GOOD) {
                a[1]++;
            } else {
                a[2]++;
            }
        }
        connCounters.clear();
        connCounters.putAll(next);
    }

    private void refreshDetail() {
        List<Tag> rows = visibleTags();
        // Наполняем backing-коллекцию провайдера напрямую (копия не работает).
        detailProvider.getItems().clear();
        detailProvider.getItems().addAll(rows);
        detailProvider.refreshAll();
        detailCaption.setText("теги " + rows.size() + " из " + tagSnapshot.size());
        Tag cur = card.shownTag();
        if (cur == null) {
            return;
        }
        // Пустая выборка — тоже «тег не виден»: раньше ранний return
        // оставлял карточку с тегом, которого в таблице уже нет.
        boolean stillVisible = rows.stream()
                .anyMatch(t -> Objects.equals(t.getId(), cur.getId()));
        if (!stillVisible) {
            detailGrid.deselectAll();
            card.showPlaceholder();
        }
    }

    private List<Tag> visibleTags() {
        Set<Long> found = findFilterIds;
        List<Tag> base = tagSnapshot;
        if (found != null) {
            return base.stream()
                    .filter(t -> t.getId() != null && found.contains(t.getId()))
                    .filter(this::matchesPubFilter)
                    .sorted(Comparator.comparing(Tag::getId,
                            Comparator.nullsLast(Comparator.naturalOrder())))
                    .toList();
        }
        if (selectedServer != null) {
            base = base.stream().filter(t -> t.getSourceType() == SourceType.CALC
                            || (t.getConnection() != null
                            && Objects.equals(selectedServer.getId(), t.getConnection().getId())))
                    .toList();
        }
        com.opcproxy.ui.dto.HierarchyNodeDto pf = plantFilter.getValue();
        if (pf != null && pf.id() != null) {
            if (pf.id() == PLANT_UNASSIGNED_ID) {
                base = base.stream().filter(t -> t.getHierarchyNode() == null).toList();
            } else {
                Set<Long> ids = plantSubtreeIds;
                base = base.stream()
                        .filter(t -> t.getHierarchyNode() != null
                                && ids.contains(t.getHierarchyNode().getId()))
                        .toList();
            }
        }
        String f = tagFilter.getValue() == null ? "" : tagFilter.getValue().trim().toLowerCase();
        boolean onlyGood = Boolean.TRUE.equals(onlyGoodTags.getValue());
        List<Tag> out = new ArrayList<>();
        for (Tag t : base) {
            if (!f.isEmpty() && !(contains(t.getName(), f) || contains(t.getSourceItemId(), f)
                    || contains(t.getDescription(), f))) {
                continue;
            }
            if (!matchesPubFilter(t)) {
                continue;
            }
            if (onlyGood) {
                var st = live.state(t.getId());
                if (st == null || st.rank() != TagLiveStateStore.RANK_GOOD) {
                    continue;
                }
            }
            out.add(t);
        }
        out.sort(Comparator.comparing(Tag::getId,
                Comparator.nullsLast(Comparator.naturalOrder())));
        return out;
    }

    private void reloadPlantFilterItems() {
        plantNodes = hierarchyService.findAllDtos();
        // п.3.6: множество узлов, в поддереве которых есть хотя бы один тег
        Set<Long> withTags = new java.util.HashSet<>();
        Map<Long, Long> parentOf = new HashMap<>();
        for (var d : plantNodes) {
            if (d.parentId() != null) {
                parentOf.put(d.id(), d.parentId());
            }
        }
        boolean unassignedHasTags = false;
        for (Tag t : tagSnapshot) {
            Long nid = t.getHierarchyNode() != null ? t.getHierarchyNode().getId() : null;
            if (nid == null) {
                unassignedHasTags = true;
                continue;
            }
            Long cur = nid;
            int guard = 0;
            while (cur != null && guard++ < 64 && withTags.add(cur)) {
                cur = parentOf.get(cur);
            }
        }
        boolean onlyTagged = Boolean.TRUE.equals(onlyWithTags.getValue());
        List<com.opcproxy.ui.dto.HierarchyNodeDto> items = new ArrayList<>();
        if (!onlyTagged || unassignedHasTags) {
            items.add(new com.opcproxy.ui.dto.HierarchyNodeDto(PLANT_UNASSIGNED_ID, null,
                    "Непривязанные (unsigned)", "unsigned", "Теги без привязки к объекту",
                    null, 999, "Непривязанные (unsigned)", "unsigned"));
        }
        for (var d : plantNodes) {
            if (!onlyTagged || withTags.contains(d.id())) {
                items.add(d);
            }
        }
        Long keep = plantFilter.getValue() != null ? plantFilter.getValue().id() : null;
        plantFilterSilent = true;
        try {
            plantFilter.setItems(items);
            if (keep != null) {
                items.stream().filter(d -> keep.equals(d.id())).findFirst()
                        .ifPresentOrElse(plantFilter::setValue, plantFilter::clear);
            }
        } finally {
            plantFilterSilent = false;
        }
        recomputePlantSubtree();
    }
    /** Поддерево в памяти по parent-карте, с защитой от цикла. */
    private void recomputePlantSubtree() {
        com.opcproxy.ui.dto.HierarchyNodeDto sel = plantFilter.getValue();
        if (sel == null || sel.id() == null || sel.id() == PLANT_UNASSIGNED_ID) {
            plantSubtreeIds = Set.of();
            return;
        }
        Map<Long, List<Long>> kids = new HashMap<>();
        for (com.opcproxy.ui.dto.HierarchyNodeDto d : plantNodes) {
            if (d.parentId() != null && d.id() != null) {
                kids.computeIfAbsent(d.parentId(), k -> new ArrayList<>()).add(d.id());
            }
        }
        Set<Long> ids = new LinkedHashSet<>();
        ids.add(sel.id());
        List<Long> stack = new ArrayList<>();
        stack.add(sel.id());
        int guard = 0;
        while (!stack.isEmpty() && guard++ < 10_000) {
            Long cur = stack.remove(stack.size() - 1);
            for (Long k : kids.getOrDefault(cur, List.of())) {
                if (ids.add(k)) {
                    stack.add(k);
                }
            }
        }
        plantSubtreeIds = ids;
    }

    private void applyFindFilter(List<Long> ids) {
        findFilterIds = (ids == null || ids.isEmpty()) ? null : new LinkedHashSet<>(ids);
        clearFindBtn.setVisible(findFilterIds != null);
        clearFindBtn.setText(findFilterIds == null ? "Сбросить поиск"
                : "Найдено: " + findFilterIds.size() + " ✕");
        refreshDetail();
    }

    // ==================================================================
    // Действия (без изменений по смыслу, компактная обёртка)
    // ==================================================================

    private void selectServer(OpcDaConnection conn) {
        selectedServer = conn;
        refreshDetail();
    }

    private void clearServerSelection() {
        selectedServer = null;
        refreshDetail();
    }

    private void withSelectedMaster(java.util.function.Consumer<OpcDaConnection> action) {
        masterGrid.getSelectionModel().getFirstSelectedItem().ifPresent(action);
    }

    private void withSelectedTag(java.util.function.Consumer<Tag> action) {
        detailGrid.getSelectionModel().getFirstSelectedItem().ifPresent(action);
    }

    private void toggleTag(Tag tag, boolean enabled) {
        tagService.setEnabled(tag.getId(), enabled);
        refreshDetail();
        refreshMaster();
    }

    private void editTag(Long tagId) {
        if (!canEdit) {
            notify("Недостаточно прав для правки тегов", NotificationVariant.LUMO_WARNING);
            return;
        }
        // Возврат из правки: карточка снова показывает выбранный тег.
        tagDialog.setOnCancelCallback(() -> {
            card.detachEditor();
            card.render(card.shownTag());
        });
        tagService.findById(tagId).ifPresentOrElse(tag -> {
            tagDialog.edit(tag);
            card.embedEditor(tagDialog);
        }, () -> notify("Тег не найден", NotificationVariant.LUMO_WARNING));
    }

    private void openTagDialogForCreate(OpcDaConnection preset) {
        if (!canEdit) {
            return;
        }
        tagDialog.setOnCancelCallback(() -> {
            card.detachEditor();
            card.showPlaceholder();
        });
        tagDialog.edit(null, preset);
        card.embedEditor(tagDialog);
        detailGrid.deselectAll();
    }

    private void copyTagAction(Tag source) {
        try {
            Tag copy = tagService.copyTag(source.getId());
            refreshDetail();
            refreshMaster();
            notify("Копия создана: " + copy.getName(), NotificationVariant.LUMO_SUCCESS);
            editTag(copy.getId());
        } catch (Exception e) {
            notify("Ошибка: " + e.getMessage(), NotificationVariant.LUMO_ERROR);
        }
    }

    private void confirmDeleteTag(Tag tag) {
        ConfirmDialog d = new ConfirmDialog();
        d.setHeader("Удалить тег");
        d.setText("Удалить «" + tag.getName() + "»?");
        d.setConfirmText("Удалить");
        d.setConfirmButtonTheme("error primary");
        d.addConfirmListener(e -> {
            tagService.delete(tag.getId());
            live.forget(Set.of(tag.getId()));
            card.showPlaceholder();
            refreshDetail();
            refreshMaster();
            notify("Тег удалён", NotificationVariant.LUMO_SUCCESS);
        });
        d.open();
    }

    private void setAllVisibleTags(boolean enabled) {
        List<Long> ids = new ArrayList<>(detailProvider.getItems().stream().map(Tag::getId).toList());
        if (ids.isEmpty()) {
            return;
        }
        int n = tagService.setEnabledMany(ids, enabled);
        notify((enabled ? "Включено" : "Выключено") + " тегов: " + n,
                NotificationVariant.INFO);
        refreshDetail();
        refreshMaster();
    }

    private void setAllServers(boolean enabled) {
        int n = 0;
        for (OpcDaConnection c : connectionService.findAll()) {
            if (Boolean.TRUE.equals(c.getEnabled()) != enabled) {
                n++;
            }
            connectionService.setEnabled(c.getId(), enabled);
        }
        notify((enabled ? "Включено" : "Выключено") + " серверов: " + n,
                NotificationVariant.INFO);
        refreshMaster();
    }

    private void startAllServers() {
        int n = 0;
        for (OpcDaConnection c : connectionService.findAll()) {
            if (connectionManager.isForceDisconnected(c.getId())) {
                connectionManager.toggleForceDisconnect(c.getId());
                n++;
            }
            if (!Boolean.TRUE.equals(c.getEnabled())) {
                connectionService.setEnabled(c.getId(), true);
                n++;
            }
        }
        notify("Запущено серверов: " + n, NotificationVariant.LUMO_SUCCESS);
        refreshMaster();
    }

    private void confirmDeleteServer(OpcDaConnection connection) {
        ConfirmDialog dialog = new ConfirmDialog();
        dialog.setHeader("Удалить сервер");
        dialog.setText("Удалить «" + connection.getName() + "»?");
        dialog.setConfirmText("Удалить");
        dialog.setConfirmButtonTheme("error primary");
        dialog.addConfirmListener(e -> {
            connectionService.delete(connection.getId());
            refreshMaster();
            notify("Сервер удалён", NotificationVariant.LUMO_SUCCESS);
        });
        dialog.open();
    }

    private void confirmDeleteAllTagsOfServer(OpcDaConnection c) {
        long count = tagSnapshot.stream()
                .filter(t -> t.getConnection() != null && Objects.equals(c.getId(),
                        t.getConnection().getId())).count();
        if (count == 0) {
            notify("У сервера нет тегов", NotificationVariant.INFO);
            return;
        }
        ConfirmDialog d = new ConfirmDialog();
        d.setHeader("Удалить теги");
        d.setText("Удалить ВСЕ теги (" + count + ") сервера «" + c.getName() + "»?");
        d.setConfirmText("Удалить " + count);
        d.setConfirmButtonTheme("error primary");
        d.addConfirmListener(e -> {
            tagService.deleteByConnection(c.getId());
            refreshDetail();
            refreshMaster();
            notify("Теги удалены", NotificationVariant.LUMO_SUCCESS);
        });
        d.open();
    }

    private void confirmDeleteAllServers() {
        List<OpcDaConnection> all = connectionService.findAll();
        if (all.isEmpty()) {
            return;
        }
        ConfirmDialog d = new ConfirmDialog();
        d.setHeader("Удалить ВСЕ серверы");
        d.setText("Удалить все подключения (" + all.size() + ")?");
        d.setConfirmText("Удалить " + all.size());
        d.setConfirmButtonTheme("error primary");
        d.addConfirmListener(e -> {
            int removed = 0;
            for (OpcDaConnection c : all) {
                try {
                    connectionService.delete(c.getId());
                    removed++;
                } catch (Exception ex) {
                    notify("Не удалось удалить «" + c.getName() + "»",
                            NotificationVariant.LUMO_ERROR);
                }
            }
            refreshMaster();
            notify("Удалено серверов: " + removed, NotificationVariant.INFO);
        });
        d.open();
    }

    private void copyServerDialog(OpcDaConnection source) {
        ConfirmDialog dialog = new ConfirmDialog();
        dialog.setHeader("Копировать сервер");
        dialog.setText("Создать копию «" + source.getName() + "»?");
        dialog.setConfirmText("С тегами");
        dialog.setRejectText("Только подключение");
        dialog.setCancelText("Отмена");
        dialog.setCancelable(true);
        dialog.setRejectable(true);
        dialog.addConfirmListener(e -> doCopyServer(source, true));
        dialog.addRejectListener(e -> doCopyServer(source, false));
        dialog.open();
    }

    private void doCopyServer(OpcDaConnection source, boolean withTags) {
        notify("Копирование запущено…", NotificationVariant.INFO);
        executor.submitBackground(source.getId(), "copy-server",
                        () -> connectionService.copyServer(source.getId(), withTags))
                .whenComplete((copy, ex) -> getUI().ifPresent(ui -> ui.access(() -> {
                    if (ex != null) {
                        notify("Ошибка: " + ex.getMessage(), NotificationVariant.LUMO_ERROR);
                    } else {
                        refreshMaster();
                        notify("Сервер скопирован", NotificationVariant.LUMO_SUCCESS);
                    }
                })));
    }

    private void openServerImportDialog() {
        new ConnectionCsvImportDialog(csvConnectionService, this::refreshMaster).open();
    }
    private void openArOpcImportDialog() {
        new ArOpcImportDialog(arOpcImportService, this::refreshMaster).open();
    }
    /** Кнопка импорта конфигурации arOPC — рядом с импортом подключений из CSV. */
//    private Button arOpcImportButton() {
//        Button b = new Button("Импорт arOPC", VaadinIcon.UPLOAD.create());
//        b.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
//        b.setTooltipText("Импорт XML конфигурации arOPC: теги плоским списком "
//                + "в «Непривязанные», имя = сервер + ItemID");
//        b.addClickListener(e -> openArOpcImportDialog());
//        return b;
//    }
    private void openTagSearchDialog() {
        new TagSearchDialog(connectionService, connectionManager, executor, tagService,
                hierarchyService, selectedServer, () -> {
            refreshDetail();
            refreshMaster();
        }, this::applyFindFilter).open();
    }

    private void exportServersCsv() {
        try {
            downloadCsv("connections.csv", csvConnectionService.exportAll(csvFormatService.current()));
        } catch (Exception e) {
            notify("Ошибка экспорта: " + e.getMessage(), NotificationVariant.LUMO_ERROR);
        }
    }

    private void exportTagsOfServerCsv(OpcDaConnection server) {
        try {
            downloadCsv("tags-" + server.getName() + ".csv",
                    csvTagService.exportOfConnection(server.getName(), csvFormatService.current()));
        } catch (Exception e) {
            notify("Ошибка экспорта: " + e.getMessage(), NotificationVariant.LUMO_ERROR);
        }
    }

    private void exportAllTagsCsv() {
        try {
            downloadCsv("tags.csv", csvTagService.exportAll(csvFormatService.current()));
        } catch (Exception e) {
            notify("Ошибка экспорта: " + e.getMessage(), NotificationVariant.LUMO_ERROR);
        }
    }

    /**
     * Выгрузка CSV без HTTP-запроса: байты приходят в браузер как base64,
     * собираются в Blob и сохраняются ссылкой с атрибутом download.
     *
     * <p>Убрано StreamResource + Anchor (deprecated for removal в Vaadin 25).
     * Заодно устранена гонка: прежний {@code executeJs("this.click()").then(remove)}
     * отсоединял Anchor до фактического GET — Vaadin снимал регистрацию
     * динамического ресурса, и браузер получал 403 с пустым телом.
     *
     * <p>Blob, а не data-URI: нет ограничения на длину URL — выгрузка всего
     * парка тегов (тысячи строк) проходит без обрезки.
     */
    private void downloadCsv(String filename, byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            notify("Нечего выгружать: файл пуст", NotificationVariant.LUMO_WARNING);
            return;
        }
        String base64 = Base64.getEncoder().encodeToString(bytes);
        getUI().ifPresent(ui -> ui.getPage().executeJs(
                "const bin = atob($0);"
                        + "const buf = new Uint8Array(bin.length);"
                        + "for (let i = 0; i < bin.length; i++) { buf[i] = bin.charCodeAt(i); }"
                        + "const blob = new Blob([buf], { type: 'text/csv;charset=utf-8' });"
                        + "const url = URL.createObjectURL(blob);"
                        + "const a = document.createElement('a');"
                        + "a.href = url; a.download = $1; a.style.display = 'none';"
                        + "document.body.appendChild(a); a.click();"
                        + "setTimeout(() => { URL.revokeObjectURL(url); a.remove(); }, 1000);",
                base64, filename));
    }

    // ==================================================================
    // Графики и справки
    // ==================================================================

    private void openTrend(Tag tag) {
        if (tag == null) {
            return;
        }
        trend = new TrendDialog(tag.getName(), "", win -> live.trend(tag.getId(), win));
        if (Boolean.TRUE.equals(tag.getHistorize())) {
            Button toHistory = UiKit.textBtn("История (БД)", VaadinIcon.CHART);
            toHistory.addClickListener(e -> openHistory(tag));
            trend.addFooterAction(toHistory);
        }
        trend.open();
    }

    private void openHistory(Tag tag) {
        if (!Boolean.TRUE.equals(tag.getHistorize())) {
            notify("У тега " + tag.getName() + " выключена историзация",
                    NotificationVariant.LUMO_WARNING);
            return;
        }
        new HistoryChartDialog(historyQueryService, tag).open();
    }

    private String connectionNameOf(Tag tag) {
        return tag.getConnection() != null ? String.valueOf(tag.getConnection().getName()) : "—";
    }

    private String pathOfTag(Tag t) {
        if (t == null || t.getHierarchyNode() == null) {
            return "Непривязанные (unsigned)";
        }
        String p = null;
        for (com.opcproxy.ui.dto.HierarchyNodeDto d : plantNodes) {
            if (Objects.equals(d.id(), t.getHierarchyNode().getId())) {
                p = d.path();
                break;
            }
        }
        return p != null ? p : "Объект #" + t.getHierarchyNode().getId();
    }

    private String serverStatusText(OpcDaConnection c) {
        return c == null ? "—" : statusText(c);
    }

    /** Подпись «что под имитацией»: значение и качество реального канала. */
    private String simInfo(Tag tag) {
        try {
            var snap = tagRegistry.getSnapshot(tag.getId());
            if (snap == null) {
                return null;
            }
            String v = snap.underlyingValue() == null || snap.underlyingValue().isNull()
                    ? "—" : String.valueOf(snap.underlyingValue().getValue());
            return "реальный DA: " + v + " (" + snap.underlyingQuality() + ")";
        } catch (Exception e) {
            return null;
        }
    }

    // ==================================================================
    // Жизненный цикл
    // ==================================================================

    @Override
    protected void onAttach(AttachEvent event) {
        super.onAttach(event);
        UI ui = event.getUI();
        pump = LiveUpdatePump.start(ui, 250, this::drain);
        if (!pump.isPushEnabled()) {
            log.info("MasterDetailView: Vaadin Push не активен — обновления идут через poll."
                    + " Поставьте @Push на AppShell и зависимость vaadin-push.");
        }
        tagConfigUnsubscribe = tagConfigBroadcaster.subscribe(ev -> {
            snapshotDirty = true;
            if (pump != null) {
                pump.markDirty();
            }
        });
        statusUnsubscribe = statusBroadcaster.subscribe(ev -> {
            if (pump != null) {
                pump.markDirty();
            }
        });
    }

    private void drain() {
        if (snapshotDirty) {
            snapshotDirty = false;
            reloadPlantFilterItems();
            refreshMaster();
            lastRowRefreshAt = 0;   // после пересборки снапшота рисуем сразу
            return;
        }
        if (tagSnapshot.isEmpty()) {
            return;
        }
        Set<Long> changed = live.refresh(tagSnapshot);
        if (changed.isEmpty()) {
            return;
        }
        // Карточка и счётчики — точечные setText, без пересоздания компонентов.
        card.updateLive();
        refreshServerRows(changed.size());

        // ФИКС зависания (дамп tid 547): refreshItem пересоздаёт ВСЕ
        // component-колонки строки (new Span -> Component.<init> -> рефлексия @Tag).
        // При тике 250 мс и кап 400 это ~9600 компонентов/с под session-lock —
        // carrier виртуального потока pinned, GC в шторме, UI не отвечает.
        // Троттлинг + кап по видимым строкам снижают нагрузку на порядок.
        long now = System.currentTimeMillis();
        if (now - lastRowRefreshAt < ROW_REFRESH_MS) {
            return;
        }
        lastRowRefreshAt = now;

        int rows = 0;
        for (Tag t : detailProvider.getItems()) {
            if (rows >= MAX_ROWS_PER_PASS) {
                break;
            }
            if (t.getId() != null && changed.contains(t.getId())) {
                detailProvider.refreshItem(t);
                rows++;
            }
        }
    }

    /** Статус/счётчики серверов меняются редко: обновляем только сдвинувшиеся строки. */
    private void refreshServerRows(int hint) {
        recomputeConnCounters();
        List<OpcDaConnection> changed = new ArrayList<>();
        for (OpcDaConnection c : masterProvider.getItems()) {
            int[] a = connCounters.getOrDefault(c.getId(), new int[3]);
            int sig = (a[0] << 16) ^ (a[1] << 8) ^ a[2] ^ (statusOf(c).ordinal() << 24);
            Integer prev = connSignatures.put(c.getId(), sig);
            if (prev == null || prev != sig) {
                changed.add(c);
            }
        }
        for (OpcDaConnection c : changed) {
            masterProvider.refreshItem(c);
        }
    }

    @Override
    protected void onDetach(DetachEvent event) {
        if (pump != null) {
            try {
                // Fix 3: исключение/блокировка в detach-фазе тихо обрывает
                // навигацию (остаёмся на старом экране) — не даём ей уйти в роутер
                pump.stop();
            } catch (Exception e) {
                log.warn("LiveUpdatePump.stop() failed в leave-фазе: {}", e.toString());
            }
            pump = null;
        }
        if (tagConfigUnsubscribe != null) {
            tagConfigUnsubscribe.run();
            tagConfigUnsubscribe = null;
        }
        if (statusUnsubscribe != null) {
            statusUnsubscribe.run();
            statusUnsubscribe = null;
        }
        super.onDetach(event);
    }

    @SuppressWarnings("deprecation")
    private static boolean resolveCanEdit() {
        try {
            var auth = new VaadinAwareSecurityContextHolderStrategy()
                    .getContext().getAuthentication();
            if (auth == null || !auth.isAuthenticated()) {
                return false;
            }
            return auth.getAuthorities().stream().anyMatch(a ->
                    "ROLE_ADMIN".equals(a.getAuthority()) || "ROLE_OPERATOR".equals(a.getAuthority()));
        } catch (Exception e) {
            log.debug("canEdit: {}", e.toString());
            return false;
        }
    }

    private static void notify(String text, NotificationVariant variant) {
        Notification n = new Notification(text, 3500, Notification.Position.BOTTOM_END);
        if (variant != null) {
            n.addThemeVariants(variant);
        }
        n.open();
    }

    private static boolean contains(String s, String lower) {
        return s != null && s.toLowerCase().contains(lower);
    }
    /** Включить/выключить опрос сервера (влияет на узлы OPC UA). */
    private void setServerEnabled(OpcDaConnection c, boolean enabled) {
        connectionService.setEnabled(c.getId(), enabled);
        refreshMaster();
        refreshDetail();
        notify((enabled ? "Сервер включён: " : "Сервер выключен: ") + c.getName(),
                NotificationVariant.LUMO_SUCCESS);
    }

    /** Заморозить/разморозить все теги сервера (enabled у тегов). */
    private void setServerTagsFrozen(OpcDaConnection c, boolean frozen) {
        tagService.setEnabledByConnection(c.getId(), !frozen);
        refreshDetail();
        refreshMaster();
        notify((frozen ? "Теги заморожены: " : "Теги разморожены: ") + c.getName(),
                NotificationVariant.LUMO_SUCCESS);
    }

    /** Все теги сервера выключены → считаем сервер замороженным. */
    private boolean serverFrozen(OpcDaConnection c) {
        List<Tag> own = tagSnapshot.stream()
                .filter(t -> t.getConnection() != null
                        && Objects.equals(c.getId(), t.getConnection().getId()))
                .toList();
        return !own.isEmpty() && own.stream().noneMatch(t -> Boolean.TRUE.equals(t.getEnabled()));
    }
    /**
     * Контекстное меню мастера. Naming по практике Ignition/Kepware/Matrikon:
     * пары toggle свёрнуты в один динамический пункт, «…» только у диалогов,
     * иконка + title на каждом пункте. Подменю не используется: у
     * GridContextMenu в Vaadin 25 нет addSubMenu(Component).
     */
    /** Импорт тегов для сервера — переход на экран импорта/экспорта. */
    private void openTagImportForServer(OpcDaConnection c) {
        getUI().ifPresent(ui -> ui.navigate(ImportExportView.class));
    }
    /** Автоимпорт тегов browse'ом выбранного DA-сервера (ТЗ 5.0 §5.3). */
    private void openAutoImportDialog(OpcDaConnection c) {
        new AutoImportDialog(connectionManager, executor, tagService, c, () -> {
            refreshDetail();
            refreshMaster();
        }).open();
    }
    /**
     * Контекстное меню мастера. Пары toggle свёрнуты в динамические пункты,
     * «…» только у диалогов, иконка + title на каждом.
     *
     * <p>API Vaadin 25: разделитель — addComponent(Hr), не add(Hr);
     * подменю недоступно (нет addSubMenu(Component)); SNOWFLAKE в VaadinIcon
     * отсутствует — для заморозки используется PAUSE (как в detail-меню).
     */
    private void installMasterContextMenu() {
        GridContextMenu<OpcDaConnection> menu = masterGrid.addContextMenu();

        menu.addItem(menuItem(VaadinIcon.PLUS_CIRCLE, "Новый сервер…",
                        "Создать подключение OPC DA"),
                e -> connectionsDialog.edit(null));

        GridMenuItem<OpcDaConnection> edit = menu.addItem(
                menuItem(VaadinIcon.EDIT, "Изменить…",
                        "Параметры подключения, учётная запись, таймауты"),
                e -> e.getItem().ifPresent(c -> connectionsDialog.edit(
                        connectionService.findById(c.getId()).orElse(null))));

        GridMenuItem<OpcDaConnection> dup = menu.addItem(
                menuItem(VaadinIcon.COPY, "Дублировать…",
                        "Копия подключения — с тегами или только подключение"),
                e -> e.getItem().ifPresent(this::copyServerDialog));

        menu.addComponent(new Hr());

        GridMenuItem<OpcDaConnection> link = menu.addItem(
                menuItem(VaadinIcon.LINK, "Отключить связь",
                        "Разорвать DCOM-сессию; автопереподключение приостановлено"),
                e -> e.getItem().ifPresent(c -> {
                    connectionManager.toggleForceDisconnect(c.getId());
                    refreshMaster();
                }));

        GridMenuItem<OpcDaConnection> freeze = menu.addItem(
                menuItem(VaadinIcon.PAUSE, "Заморозить теги",
                        "Выключить все теги сервера — значения перестанут обновляться"),
                e -> e.getItem().ifPresent(c -> setServerTagsFrozen(c, !serverFrozen(c))));

        GridMenuItem<OpcDaConnection> power = menu.addItem(
                menuItem(VaadinIcon.POWER_OFF, "Выключить сервер",
                        "Прекратить опрос DA и снять узлы сервера из OPC UA"),
                e -> e.getItem().ifPresent(c ->
                        setServerEnabled(c, !Boolean.TRUE.equals(c.getEnabled()))));

        menu.addComponent(new Hr());

        // В2: публикация наружу — независимо от опроса DA
        GridMenuItem<OpcDaConnection> pubUa = menu.addItem(
                menuItem(VaadinIcon.SITEMAP, "Не публиковать в OPC UA",
                        "Снять теги сервера из адресного пространства UA; опрос DA продолжается"),
                e -> e.getItem().ifPresent(c -> {
                    connectionService.setPublishFlags(c.getId(),
                            Boolean.FALSE.equals(c.getPublishUa()), null);
                    refreshMaster();
                    refreshDetail();
                }));

        GridMenuItem<OpcDaConnection> pubMqtt = menu.addItem(
                menuItem(VaadinIcon.CLOUD_UPLOAD, "Не публиковать в MQTT",
                        "Значения сервера не уходят брокеру; опрос DA и OPC UA не затрагиваются"),
                e -> e.getItem().ifPresent(c -> {
                    connectionService.setPublishFlags(c.getId(), null,
                            Boolean.FALSE.equals(c.getPublishMqtt()));
                    refreshMaster();
                }));

        menu.addComponent(new Hr());

        menu.addItem(menuItem(VaadinIcon.UPLOAD, "Импорт серверов…",
                        "CSV со списком подключений"),
                e -> openServerImportDialog());

        GridMenuItem<OpcDaConnection> impTags = menu.addItem(
                menuItem(VaadinIcon.UPLOAD_ALT, "Импорт тегов CSV…",
                        "Открыть экран импорта/экспорта тегов"),
                e -> e.getItem().ifPresent(this::openTagImportForServer));

        // Автоимпорт: browse адресного пространства выбранного сервера
        GridMenuItem<OpcDaConnection> autoImport = menu.addItem(
                menuItem(VaadinIcon.SEARCH, "Автоимпорт с DA…",
                        "Просмотреть адресное пространство выбранного сервера и добавить теги. "
                                + "Сервер должен быть подключён"),
                e -> e.getItem().ifPresent(this::openAutoImportDialog));

        menu.addItem(menuItem(VaadinIcon.FILE_CODE, "Импорт arOPC…",
                        "XML конфигурации arOPC: теги плоским списком в «Непривязанные»"),
                e -> openArOpcImportDialog());

        menu.addItem(menuItem(VaadinIcon.DOWNLOAD, "Экспорт серверов…",
                        "Все подключения шлюза в CSV"),
                e -> exportServersCsv());

        GridMenuItem<OpcDaConnection> expTags = menu.addItem(
                menuItem(VaadinIcon.DOWNLOAD_ALT, "Экспорт тегов…",
                        "Теги выбранного сервера; без выбора — все теги"),
                e -> e.getItem().ifPresentOrElse(
                        this::exportTagsOfServerCsv, this::exportAllTagsCsv));

        menu.addComponent(new Hr());

        GridMenuItem<OpcDaConnection> delTags = menu.addItem(
                menuItem(VaadinIcon.ERASER, "Удалить теги сервера…",
                        "Удалить все теги выбранного подключения; само подключение останется"),
                e -> e.getItem().ifPresent(this::confirmDeleteAllTagsOfServer));

        GridMenuItem<OpcDaConnection> delSrv = menu.addItem(
                menuItem(VaadinIcon.CLOSE_SMALL, "Удалить сервер…",
                        "Удалить подключение вместе с его тегами"),
                e -> e.getItem().ifPresent(this::confirmDeleteServer));

        GridMenuItem<OpcDaConnection> delAll = menu.addItem(
                menuItem(VaadinIcon.WARNING, "Удалить все серверы…",
                        "Удалить все подключения шлюза и их теги"),
                e -> confirmDeleteAllServers());

        menu.setDynamicContentHandler(c -> {
            boolean row = c != null;
            edit.setEnabled(row);
            dup.setEnabled(row);
            impTags.setEnabled(row);
            autoImport.setEnabled(row && canEdit);
            delTags.setEnabled(row);
            delSrv.setEnabled(row);

            if (row) {
                boolean enabled = Boolean.TRUE.equals(c.getEnabled());
                boolean frozen = serverFrozen(c);
                boolean connected = connectionService.getStatus(c.getId())
                        == ConnectionState.CONNECTED;
                boolean ua = !Boolean.FALSE.equals(c.getPublishUa());
                boolean mqtt = !Boolean.FALSE.equals(c.getPublishMqtt());

                link.setText("");
                link.add(menuItem(connected ? VaadinIcon.CLOSE_SMALL : VaadinIcon.LINK,
                        connected ? "Отключить связь" : "Восстановить связь",
                        connected ? "Разорвать DCOM-сессию и остановить автопереподключение"
                                : "Снять принудительный разрыв и подключиться заново"));

                freeze.setText("");
                freeze.add(menuItem(frozen ? VaadinIcon.PLAY : VaadinIcon.PAUSE,
                        frozen ? "Разморозить теги" : "Заморозить теги",
                        frozen ? "Включить все теги сервера — обновление возобновится"
                                : "Выключить все теги сервера — значения перестанут обновляться"));

                power.setText("");
                power.add(menuItem(enabled ? VaadinIcon.POWER_OFF : VaadinIcon.PLAY,
                        enabled ? "Выключить сервер" : "Включить сервер",
                        enabled ? "Прекратить опрос DA и снять узлы из OPC UA"
                                : "Возобновить опрос DA и вернуть узлы в OPC UA"));

                pubUa.setText("");
                pubUa.add(menuItem(ua ? VaadinIcon.EYE_SLASH : VaadinIcon.SITEMAP,
                        ua ? "Не публиковать в OPC UA" : "Публиковать в OPC UA",
                        ua ? "Снять теги сервера из адресного пространства UA; опрос DA продолжается"
                                : "Вернуть теги сервера в адресное пространство UA"));

                pubMqtt.setText("");
                pubMqtt.add(menuItem(mqtt ? VaadinIcon.CLOUD_UPLOAD_O : VaadinIcon.CLOUD_UPLOAD,
                        mqtt ? "Не публиковать в MQTT" : "Публиковать в MQTT",
                        mqtt ? "Значения сервера не уходят брокеру; опрос DA и OPC UA не затрагиваются"
                                : "Возобновить публикацию значений сервера в MQTT"));

                expTags.setText("");
                expTags.add(menuItem(VaadinIcon.DOWNLOAD_ALT, "Экспорт тегов сервера…",
                        "Выгрузить теги «" + c.getName() + "» в CSV"));
            } else {
                link.setEnabled(false);
                freeze.setEnabled(false);
                power.setEnabled(false);
                pubUa.setEnabled(false);
                pubMqtt.setEnabled(false);
                expTags.setText("");
                expTags.add(menuItem(VaadinIcon.DOWNLOAD_ALT, "Экспорт всех тегов…",
                        "Выгрузить все теги шлюза в CSV"));
            }
            return true;
        });
    }
}
