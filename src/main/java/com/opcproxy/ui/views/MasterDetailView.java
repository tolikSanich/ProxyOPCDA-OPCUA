package com.opcproxy.ui.views;

import com.opcproxy.calc.CalcDependencyValidator;
import com.opcproxy.core.Quality;
import com.opcproxy.core.Variant;
import com.opcproxy.csv.CsvConnectionService;
import com.opcproxy.csv.CsvFormatService;
import com.opcproxy.csv.CsvTagService;
import com.opcproxy.history.HistoryQueryService;
import com.opcproxy.opcda.ConnectionState;
import com.opcproxy.opcda.OpcDaConnectionManager;
import com.opcproxy.opcda.async.ConnectionTestService;
import com.opcproxy.opcda.async.OpcDaExecutorService;
import com.opcproxy.opcda.discovery.OpcDaDiscoveryService;
import com.opcproxy.persistence.entity.OpcDaConnection;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.enums.SourceType;
import com.opcproxy.persistence.repository.IntervalProfileRepository;
import com.opcproxy.persistence.repository.OpcDaConnectionRepository;
import com.opcproxy.security.PasswordCipher;
import com.opcproxy.simulation.SimulationConfig;
import com.opcproxy.tags.TagAttributesConfig;
import com.opcproxy.tags.TagRegistry;
import com.opcproxy.tags.TagValueSnapshot;
import com.opcproxy.tags.chain.item.LevelAlarmChainItem;
import com.opcproxy.ui.UiPollRegistry;
import com.opcproxy.ui.services.*;
import com.vaadin.flow.component.AttachEvent;
import com.vaadin.flow.component.DetachEvent;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.confirmdialog.ConfirmDialog;
import com.vaadin.flow.component.formlayout.FormLayout;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.grid.contextmenu.GridContextMenu;
import com.vaadin.flow.component.html.*;
import com.vaadin.flow.component.icon.Icon;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.splitlayout.SplitLayout;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.data.provider.ListDataProvider;
import com.vaadin.flow.data.value.ValueChangeMode;
import com.vaadin.flow.router.PageTitle;
import com.vaadin.flow.router.Route;
import com.vaadin.flow.shared.Registration;
import com.vaadin.flow.theme.lumo.LumoUtility;
import jakarta.annotation.security.PermitAll;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Master-Detail: сверху — серверы (мастер), снизу — теги выделенного сервера,
 * а справа — панель деталей тега.
 * Без выделения — все теги. Живые значения, фильтры, цветовая индикация.
 */
@Slf4j
@PageTitle("Servers & Tags")
@Route(value = "masterdetail", layout = com.opcproxy.ui.MainLayout.class)
@PermitAll
public class MasterDetailView extends VerticalLayout {
    private final TagConfigBroadcaster tagConfigBroadcaster;
    private final HierarchyService hierarchyService;
    private volatile boolean snapshotDirty = false;
    private Runnable tagConfigUnsubscribe;

    @Autowired
    private HistoryQueryService historyQueryService;

    private volatile List<Tag> tagSnapshot = List.of();
    private final OpcDaConnectionManager connectionManager;
    private final CsvConnectionService csvConnectionService;
    private final CsvTagService csvTagService;
    private final CsvFormatService csvFormatService;

    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss");

    private final ConnectionService connectionService;
    private final TagService tagService;
    private final OpcDaConnectionRepository connectionRepository;
    private final ConnectionsDialog connectionsDialog;
    private final TagDialog tagDialog;
    private final UserOpcService userOpcService;
    private final ComboBox<ConnectionState> serverStatusFilter = new ComboBox<>("Status");
    private final ConnectionStatusBroadcaster statusBroadcaster;
    private final ConnectionTestService connectionTestService;
    private Runnable statusUnsubscribe;

    private final Grid<OpcDaConnection> masterGrid = new Grid<>();
    private final Grid<Tag> detailGrid = new Grid<>();

    private final TextField serverFilter = new TextField("Server filter");
    private final TextField tagFilter = new TextField("Tag filter");
    private final Checkbox onlyActiveServers = new Checkbox("Active servers only");
    private final Checkbox onlyGoodTags = new Checkbox("Good tags only");
    private final TagRegistry tagRegistry;
    private final Button disableAllServers = new Button("Disable All Servers");
    private final Button enableAllServers = new Button("Enable All Servers");
    private final Button detailDisableAll = new Button("Disable All");
    private final Button detailEnableAll = new Button("Enable All");

    private OpcDaConnection selectedServer;
    private ListDataProvider<Tag> detailProvider;
    private ListDataProvider<OpcDaConnection> masterProvider;
    private final OpcDaExecutorService executor;
    private final OpcDaDiscoveryService discoveryService;
    private final PasswordCipher passwordCipher;
    private final IntervalProfileRepository profileRepository;
    private final CalcDependencyValidator calcValidator;

    private final Map<Long, Span> tagValueSpans = new ConcurrentHashMap<>();
    private Registration pollRegistration;

    // T-интерфейс: панель деталей
    private final VerticalLayout tagDetailsPanel = new VerticalLayout();
    private Span detailValueSpan;
    private Span detailStatusSpan;
    private Span detailAlarmSpan;
    private Tag selectedDetailTag;

    private volatile int lastQualitySignature = 0;

    public MasterDetailView(TagConfigBroadcaster tagConfigBroadcaster, OpcDaConnectionManager connectionManager,
                            CsvConnectionService csvConnectionService, CsvTagService csvTagService, CsvFormatService csvFormatService, ConnectionService connectionService, TagService tagService, TagRegistry tagRegistry, OpcDaConnectionRepository connectionRepository, ConnectionStatusBroadcaster statusBroadcaster, IntervalProfileRepository profileRepository, CalcDependencyValidator calcValidator, ConnectionTestService connectionTestService, UserOpcService userOpcService, OpcDaExecutorService executor, OpcDaDiscoveryService discoveryService, PasswordCipher passwordCipher, HierarchyService hierarchyService) {
        this.tagConfigBroadcaster = tagConfigBroadcaster;
        this.connectionManager = connectionManager;
        this.csvConnectionService = csvConnectionService;
        this.csvTagService = csvTagService;
        this.csvFormatService = csvFormatService;
        this.connectionService = connectionService;
        this.tagService = tagService;
        this.userOpcService = userOpcService;
        this.executor = executor;
        this.tagRegistry = tagRegistry;
        this.connectionRepository = connectionRepository;
        this.connectionTestService = connectionTestService;
        this.discoveryService = discoveryService;
        this.passwordCipher = passwordCipher;
        this.connectionsDialog = new ConnectionsDialog(connectionService,
                connectionTestService, userOpcService,
                this::refreshMaster, discoveryService, passwordCipher);

        this.statusBroadcaster = statusBroadcaster;
        this.profileRepository = profileRepository;
        this.calcValidator = calcValidator;
        this.hierarchyService = hierarchyService;
        this.tagDialog = new TagDialog(tagService,
                connectionRepository,
                calcValidator,
                () -> {
                    refreshDetail();
                    refreshMaster();
                    // Принудительно обновляем панель и таблицу, чтобы значки перерисовались
                    if (selectedDetailTag != null) {
                        tagService.findById(selectedDetailTag.getId()).ifPresent(t -> {
                            selectedDetailTag = t;
                            updateTagDetails(t);
                        });
                    }
                    detailGrid.getDataProvider().refreshAll();
                },
                profileRepository,
                hierarchyService);

        addClassNames(LumoUtility.Padding.MEDIUM, LumoUtility.Gap.MEDIUM);
        setSizeFull();

        add(createHeader(), createFilters(), createSplit());
        createMasterContextMenu();
        refreshMaster();
    }

    private void refreshTagSnapshot() {
        tagSnapshot = tagService.findAll();
    }

    private HorizontalLayout createHeader() {
        H2 title = new H2("Servers & Tags");
        title.addClassNames(LumoUtility.Margin.Bottom.NONE);
        HorizontalLayout h = new HorizontalLayout(title);
        h.setWidthFull();
        return h;
    }

    private HorizontalLayout createFilters() {
        serverFilter.setPlaceholder("Name / host / ProgID / CLSID…");
        serverFilter.setClearButtonVisible(true);
        serverFilter.setValueChangeMode(ValueChangeMode.LAZY);
        serverFilter.addValueChangeListener(e -> refreshMaster()); // ФИКС: вызываем refreshMaster

        // ФИЛЬТР ПО СТАТУСУ
        serverStatusFilter.setItems(ConnectionState.values());
        serverStatusFilter.setItemLabelGenerator(ConnectionState::name);
        serverStatusFilter.setPlaceholder("Все статусы");
        serverStatusFilter.setClearButtonVisible(true);
        serverStatusFilter.addValueChangeListener(e -> refreshMaster());

        tagFilter.setPlaceholder("Tag name / ItemID…");
        tagFilter.setClearButtonVisible(true);
        tagFilter.setValueChangeMode(ValueChangeMode.LAZY);
        // ФИКС: для тегов тоже нужно вызывать refreshDetail(), чтобы фильтр применился к snapshot
        tagFilter.addValueChangeListener(e -> refreshDetail());

        onlyActiveServers.addValueChangeListener(e -> refreshMaster());
        onlyGoodTags.addValueChangeListener(e -> {
            lastQualitySignature = 0;
            detailGrid.getDataProvider().refreshAll();
        });

        HorizontalLayout h = new HorizontalLayout(serverFilter, serverStatusFilter, tagFilter, onlyActiveServers, onlyGoodTags);
        h.setWidthFull();
        h.setAlignItems(FlexComponent.Alignment.END);
        return h;
    }

    private SplitLayout createSplit() {
        buildMasterGrid();
        buildDetailGrid();

        // ---------- master-тулбар ----------
        Button shutdownAllBtn = new Button(new Icon(VaadinIcon.POWER_OFF), e -> {
            connectionManager.shutdownAll();
            Notification.show("Принудительное отключение всех серверов...", 3000, Notification.Position.MIDDLE);
            refreshMaster();
        });
        shutdownAllBtn.addThemeVariants(ButtonVariant.LUMO_ERROR, ButtonVariant.LUMO_PRIMARY, ButtonVariant.LUMO_SMALL);
        shutdownAllBtn.setTooltipText("Shutdown All DA Clients");

        Button addServer = iconBtn(VaadinIcon.PLUS_CIRCLE, "Add Server", ButtonVariant.LUMO_PRIMARY);
        addServer.addClickListener(e -> connectionsDialog.edit(null));

        Button editServer = iconBtn(VaadinIcon.EDIT, "Edit selected server", null);
        editServer.addClickListener(e -> withSelectedMaster(c -> connectionsDialog.edit(connectionService.findById(c.getId()).orElse(null))));

        Button copyServer = iconBtn(VaadinIcon.COPY, "Copy selected server", null);
        copyServer.addClickListener(e -> withSelectedMaster(this::copyServerDialog));

        Button reconnectServer = iconBtn(VaadinIcon.REFRESH, "Reconnect selected server", null);
        reconnectServer.addClickListener(e -> withSelectedMaster(c -> {
            connectionService.reconnect(c.getId());
            refreshMaster();
        }));

        Button enableServer = iconBtn(VaadinIcon.CHECK_CIRCLE, "Enable selected server", ButtonVariant.LUMO_SUCCESS);
        enableServer.addClickListener(e -> withSelectedMaster(c -> {
            connectionService.setEnabled(c.getId(), true);
            refreshMaster();
            refreshDetail();
        }));

        Button disableServer = iconBtn(VaadinIcon.CLOSE_CIRCLE, "Disable selected server", ButtonVariant.LUMO_ERROR);
        disableServer.addClickListener(e -> withSelectedMaster(c -> {
            connectionService.setEnabled(c.getId(), false);
            refreshMaster();
            refreshDetail();
        }));

        Button deleteServer = iconBtn(VaadinIcon.TRASH, "Delete selected server", ButtonVariant.LUMO_ERROR);
        deleteServer.addClickListener(e -> withSelectedMaster(this::confirmDeleteServer));

        enableAllServers.addThemeVariants(ButtonVariant.LUMO_SUCCESS, ButtonVariant.LUMO_SMALL);
        enableAllServers.addClickListener(e -> setAllServers(true));
        disableAllServers.addThemeVariants(ButtonVariant.LUMO_ERROR, ButtonVariant.LUMO_SMALL);
        disableAllServers.addClickListener(e -> setAllServers(false));

        // НОВАЯ КНОПКА "ЗАПУСТИТЬ ВСЕ"
        Button startAllServersBtn = new Button(new Icon(VaadinIcon.FORWARD), e -> {
            startAllServers();
        });
        startAllServersBtn.addThemeVariants(ButtonVariant.LUMO_SUCCESS, ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_PRIMARY);
        startAllServersBtn.setTooltipText("Запустить все сервера (Enable All + Reconnect)");

        Span masterSpacer = new Span();
        HorizontalLayout masterToolbar = new HorizontalLayout(
                addServer, editServer, copyServer, reconnectServer,
                enableServer, disableServer, deleteServer, shutdownAllBtn,
                masterSpacer,
                startAllServersBtn, enableAllServers, disableAllServers
        );

        VerticalLayout masterPanel = new VerticalLayout(masterToolbar, masterGrid);
        masterPanel.setSizeFull();
        masterPanel.setPadding(false);
        masterPanel.setSpacing(false);
        masterPanel.expand(masterGrid);

        // ---------- detail-тулбар ----------
        Button addTag = new Button(new Icon(VaadinIcon.PLUS));
        addTag.addThemeVariants(ButtonVariant.LUMO_PRIMARY, ButtonVariant.LUMO_SMALL);
        addTag.setTooltipText("Add Tag");
        addTag.addClickListener(e -> openTagDialogForCreate(selectedServer));

        Button editTagBtn = iconBtn(VaadinIcon.EDIT, "Edit selected tag", null);
        editTagBtn.addClickListener(e -> detailGrid.getSelectionModel().getFirstSelectedItem().ifPresent(t -> editTag(t.getId())));

        Button enableTag = iconBtn(VaadinIcon.CHECK_CIRCLE, "Enable tag", ButtonVariant.LUMO_SUCCESS);
        enableTag.addClickListener(e -> withSelectedTag(t -> toggleTag(t, true)));
        Button disableTag = iconBtn(VaadinIcon.CLOSE_CIRCLE, "Disable tag", ButtonVariant.LUMO_ERROR);
        disableTag.addClickListener(e -> withSelectedTag(t -> toggleTag(t, false)));
        Button deleteTag = iconBtn(VaadinIcon.TRASH, "Delete tag", ButtonVariant.LUMO_ERROR);
        deleteTag.addClickListener(e -> withSelectedTag(this::confirmDeleteTag));
        Button copyTagBtn = iconBtn(VaadinIcon.COPY, "Copy selected tag", null);
        copyTagBtn.addClickListener(e -> withSelectedTag(this::copyTagAction));
        Button findTag = iconBtn(VaadinIcon.SEARCH, "Find Tag", null);
        findTag.addClickListener(e -> openTagSearchDialog());

        detailDisableAll.addThemeVariants(ButtonVariant.LUMO_ERROR, ButtonVariant.LUMO_SMALL);
        detailDisableAll.addClickListener(e -> setAllVisibleTags(false));
        detailEnableAll.addThemeVariants(ButtonVariant.LUMO_SUCCESS, ButtonVariant.LUMO_SMALL);
        detailEnableAll.addClickListener(e -> setAllVisibleTags(true));

        Span detailSpacer = new Span();
        H2 tagsTitle = new H2("Tags");
        HorizontalLayout detailToolbar = new HorizontalLayout(tagsTitle, addTag, editTagBtn, copyTagBtn, enableTag, disableTag, deleteTag, detailSpacer, findTag, detailEnableAll, detailDisableAll);
        styleToolbar(detailToolbar, detailSpacer);

        // ---------- T-Интерфейс ----------
        tagDetailsPanel.setSizeFull();
        tagDetailsPanel.setPadding(true);
        tagDetailsPanel.getStyle().set("overflow-y", "auto");
        tagDetailsPanel.add(new Span("Select a tag to view details"));

        SplitLayout bottomSplit = new SplitLayout(detailGrid, tagDetailsPanel);
        bottomSplit.setSizeFull();
        bottomSplit.setSplitterPosition(65);

        VerticalLayout bottomPanel = new VerticalLayout(detailToolbar, bottomSplit);
        bottomPanel.setSizeFull();
        bottomPanel.setPadding(false);
        bottomPanel.setSpacing(false);
        bottomPanel.expand(bottomSplit);

        SplitLayout split = new SplitLayout(masterPanel, bottomPanel);
        split.setOrientation(SplitLayout.Orientation.VERTICAL);
        split.setSizeFull();
        split.setSplitterPosition(35); // Высота серверов 35%
        return split;
    }
    /**
     * Агрессивный запуск всех серверов: включает в БД и снимает флаг forceDisconnected.
     */
    private void startAllServers() {
        int n = 0;
        for (OpcDaConnection c : connectionService.findAll()) {
            boolean wasDisabled = !Boolean.TRUE.equals(c.getEnabled());
            boolean wasForced = connectionManager.isForceDisconnected(c.getId());

            if (wasForced) {
                connectionManager.toggleForceDisconnect(c.getId());
                n++;
            }
            if (wasDisabled) {
                connectionService.setEnabled(c.getId(), true);
                n++;
            }
        }
        Notification.show("Запущено серверов: " + n, 2000, Notification.Position.BOTTOM_END);
        refreshMaster();
    }
    private void setAllServers(boolean enabled) {
        int n = 0;
        for (OpcDaConnection c : connectionService.findAll()) {
            if (Boolean.TRUE.equals(c.getEnabled()) != enabled) n++;
            connectionService.setEnabled(c.getId(), enabled);
        }
        Notification.show((enabled ? "Enabled" : "Disabled") + " servers: " + n, 2000, Notification.Position.BOTTOM_END);
        refreshMaster();
        refreshDetail();
    }

    private Button iconBtn(VaadinIcon icon, String tooltip, ButtonVariant variant) {
        Button b = new Button(new Icon(icon));
        b.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        if (variant != null) b.addThemeVariants(variant);
        b.setTooltipText(tooltip);
        return b;
    }

    private void styleToolbar(HorizontalLayout toolbar, Span spacer) {
        toolbar.setWidthFull();
        toolbar.setAlignItems(FlexComponent.Alignment.CENTER);
        toolbar.setSpacing(true);
        toolbar.addClassNames(LumoUtility.Margin.Bottom.XSMALL);
        toolbar.expand(spacer);
        spacer.getStyle().set("border-left", "1px solid var(--lumo-contrast-20pct)");
        spacer.getStyle().set("margin-inline", "var(--lumo-space-xs)");
    }

    private void withSelectedMaster(java.util.function.Consumer<OpcDaConnection> action) {
        masterGrid.getSelectionModel().getFirstSelectedItem().ifPresent(action);
    }

    private void withSelectedTag(java.util.function.Consumer<Tag> action) {
        detailGrid.getSelectionModel().getFirstSelectedItem().ifPresent(action);
    }

    private void createMasterContextMenu() {
        GridContextMenu<OpcDaConnection> menu = masterGrid.addContextMenu();

        menu.addItem("Edit", e -> e.getItem().ifPresent(c -> connectionsDialog.edit(connectionService.findById(c.getId()).orElse(null))));
        menu.addItem("Copy server…", e -> e.getItem().ifPresent(this::copyServerDialog));
        menu.addItem("Delete server", e -> e.getItem().ifPresent(this::confirmDeleteServer));
        menu.addItem("Delete all tags of server", e -> e.getItem().ifPresent(this::confirmDeleteAllTagsOfServer));
        menu.addItem("Delete ALL servers", e -> confirmDeleteAllServers());
        menu.addComponent(new Hr());
        menu.addItem("Import server from CSV…", e -> openServerImportDialog());
        menu.addItem("Import tags from CSV…", e -> e.getItem().ifPresent(this::openTagImportForServer));
        menu.addItem("Auto-import tags…", e -> e.getItem().ifPresent(this::openAutoImportDialog));
        menu.addItem("Export servers to CSV…", e -> exportServersCsv());
        menu.addItem("Export tags to CSV…", e -> e.getItem().ifPresentOrElse(this::exportTagsOfServerCsv, this::exportAllTagsCsv));
        menu.addComponent(new Hr());
        menu.addItem("Enable server", e -> e.getItem().ifPresent(c -> { connectionService.setEnabled(c.getId(), true); refreshMaster(); refreshDetail(); }));
        menu.addItem("Disable server", e -> e.getItem().ifPresent(c -> { connectionService.setEnabled(c.getId(), false); refreshMaster(); refreshDetail(); }));
        menu.addItem("Enable all tags of server", e -> e.getItem().ifPresent(c -> { tagService.setEnabledByConnection(c.getId(), true); refreshDetail(); refreshMaster(); }));
        menu.addItem("Disable all tags of server", e -> e.getItem().ifPresent(c -> { tagService.setEnabledByConnection(c.getId(), false); refreshDetail(); refreshMaster(); }));
        menu.addComponent(new Hr());
        menu.addItem("Force Disconnect / Reconnect", e -> e.getItem().ifPresent(c -> {
            connectionManager.toggleForceDisconnect(c.getId());
            refreshMaster();
        }));
    }

    private void downloadCsv(String filename, byte[] bytes) {
        var res = new com.vaadin.flow.server.StreamResource(filename, () -> new java.io.ByteArrayInputStream(bytes));
        Anchor anchor = new Anchor(res, "");
        anchor.getElement().setAttribute("download", true);
        add(anchor);
        anchor.getElement().executeJs("this.click()").then(r -> remove(anchor));
    }

    private void exportServersCsv() {
        try { downloadCsv("connections.csv", csvConnectionService.exportAll(csvFormatService.current())); }
        catch (Exception e) { Notification.show("Ошибка экспорта: " + e.getMessage(), 4000, Notification.Position.MIDDLE); }
    }

    private void exportTagsOfServerCsv(OpcDaConnection c) { exportTagsCsv(c); }
    private void exportAllTagsCsv() { exportTagsCsv(null); }

    private void exportTagsCsv(OpcDaConnection server) {
        try {
            byte[] bytes = server != null ? csvTagService.exportOfConnection(server.getName(), csvFormatService.current()) : csvTagService.exportAll(csvFormatService.current());
            downloadCsv(server != null ? "tags-" + server.getName() + ".csv" : "tags.csv", bytes);
        } catch (Exception e) { Notification.show("Ошибка экспорта: " + e.getMessage(), 4000, Notification.Position.MIDDLE); }
    }

    private void confirmDeleteAllTagsOfServer(OpcDaConnection c) {
        long count = tagService.findAll().stream().filter(t -> t.getConnection() != null && c.getId().equals(t.getConnection().getId())).count();
        if (count == 0) { Notification.show("У сервера нет тегов", 2000, Notification.Position.BOTTOM_END); return; }
        ConfirmDialog d = new ConfirmDialog();
        d.setHeader("Delete tags");
        d.setText("Удалить ВСЕ теги (" + count + ") сервера '" + c.getName() + "'?");
        d.setConfirmText("Delete " + count);
        d.setConfirmButtonTheme("error primary");
        d.addConfirmListener(e -> { tagService.deleteByConnection(c.getId()); refreshDetail(); refreshMaster(); Notification.show("Deleted tags", 2500, Notification.Position.BOTTOM_END); });
        d.open();
    }

    private void confirmDeleteAllServers() {
        var all = connectionService.findAll();
        if (all.isEmpty()) return;
        ConfirmDialog d = new ConfirmDialog();
        d.setHeader("Delete ALL servers");
        d.setText("Удалить ВСЕ подключения (" + all.size() + ")?");
        d.setConfirmText("Delete " + all.size() + " servers");
        d.setConfirmButtonTheme("error primary");
        d.addConfirmListener(e -> {
            int removed = 0;
            for (OpcDaConnection c : all) { try { connectionService.delete(c.getId()); removed++; } catch (Exception ex) { Notification.show("Не удалось удалить '" + c.getName() + "'", 5000, Notification.Position.MIDDLE); } }
            refreshMaster(); refreshDetail();
            Notification.show("Deleted servers: " + removed, 2500, Notification.Position.BOTTOM_END);
        });
        d.open();
    }

    private void copyTagAction(Tag source) {
        try {
            Tag copy = tagService.copyTag(source.getId());
            refreshDetail(); refreshMaster();
            Notification.show("Копия создана: " + copy.getName(), 2000, Notification.Position.BOTTOM_END);
            editTag(copy.getId());
        } catch (Exception e) { Notification.show("Ошибка: " + e.getMessage(), 4000, Notification.Position.MIDDLE); }
    }

    private void copyServerDialog(OpcDaConnection source) {
        ConfirmDialog dialog = new ConfirmDialog();
        dialog.setHeader("Копировать сервер");
        dialog.setText("Создать копию '" + source.getName() + "'?");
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
        Notification.show("Копирование запущено…", 2000, Notification.Position.BOTTOM_END);
        executor.submitBackground(source.getId(), "copy-server", () -> connectionService.copyServer(source.getId(), withTags))
                .whenComplete((copy, ex) -> getUI().ifPresent(ui -> ui.access(() -> {
                    if (ex != null) Notification.show("Ошибка: " + ex.getMessage(), 5000, Notification.Position.MIDDLE);
                    else { refreshMaster(); refreshDetail(); Notification.show("Сервер скопирован", 3000, Notification.Position.BOTTOM_END); }
                })));
    }

    private void confirmDeleteServer(OpcDaConnection connection) {
        ConfirmDialog dialog = new ConfirmDialog();
        dialog.setHeader("Delete server");
        dialog.setText("Удалить '" + connection.getName() + "'?");
        dialog.setConfirmText("Delete");
        dialog.setConfirmButtonTheme("error primary");
        dialog.addConfirmListener(e -> { connectionService.delete(connection.getId()); refreshMaster(); refreshDetail(); Notification.show("Server deleted", 2000, Notification.Position.BOTTOM_END); });
        dialog.open();
    }

    private void openServerImportDialog() { new ConnectionCsvImportDialog(csvConnectionService, this::refreshMaster).open(); }
    private void openTagImportForServer(OpcDaConnection c) { getUI().ifPresent(ui -> ui.navigate(ImportExportView.class)); }
    private void openAutoImportDialog(OpcDaConnection c) { new AutoImportDialog(connectionManager, executor, tagService, c, () -> { refreshDetail(); refreshMaster(); }).open(); }
    private void openTagSearchDialog() { new TagSearchDialog(connectionService, connectionManager, executor, tagService, selectedServer, () -> { refreshDetail(); refreshMaster(); }).open(); }

    private void setAllVisibleTags(boolean enabled) {
        List<Long> ids = visibleTags().stream().map(Tag::getId).toList();
        if (ids.isEmpty()) return;
        int n = tagService.setEnabledMany(ids, enabled);
        Notification.show((enabled ? "Enabled" : "Disabled") + " tags: " + n, 2000, Notification.Position.BOTTOM_END);
        refreshDetail(); refreshMaster();
    }

    private void buildMasterGrid() {
        masterGrid.setSizeFull();
        masterGrid.setSelectionMode(Grid.SelectionMode.SINGLE);
        masterGrid.addColumn(OpcDaConnection::getName).setHeader("Name").setFlexGrow(2).setSortable(true).setResizable(true);
        masterGrid.addColumn(OpcDaConnection::getHost).setHeader("Host").setFlexGrow(1).setResizable(true);
        masterGrid.addColumn(OpcDaConnection::getProgIdOrClsid).setHeader("ProgID / CLSID").setFlexGrow(1).setResizable(true);
        masterGrid.addComponentColumn(this::statusBadge).setHeader("Status").setFlexGrow(1);
        masterGrid.addComponentColumn(this::tagCountBadge).setHeader("Tags Good/Total").setFlexGrow(1);
        masterGrid.addComponentColumn(this::serverActions).setHeader("Actions").setFlexGrow(0).setWidth("170px");
        masterGrid.setPartNameGenerator(this::masterRowClass);
        masterGrid.addSelectionListener(e ->
                e.getFirstSelectedItem().ifPresentOrElse(this::selectServer, this::clearServerSelection));
        masterProvider = new ListDataProvider<>(new ArrayList<>());
        masterGrid.setDataProvider(masterProvider);
    }

    private String masterRowClass(OpcDaConnection conn) {
        if (!Boolean.TRUE.equals(conn.getEnabled())) return "row-error";
        return switch (connectionService.getStatus(conn.getId())) {
            case CONNECTED -> null;
            case CONNECTING, RECONNECTING -> "row-warning";
            case DISCONNECTED, FAILED -> "row-error";
        };
    }

    private String detailRowClass(Tag tag) {
        if (alarmEnabledOf(tag) && hasActiveAlarm(tag)) return "row-alarm";
        String q = qualityOf(tag);
        if (q.startsWith("Bad")) return "row-error";
        if (q.startsWith("Uncertain")) return "row-warning";
        return null;
    }
    /** H-4: вход в ретроспективу прямо из строки тега. */
    private com.vaadin.flow.component.Component historyCell(Tag tag) {
        if (!Boolean.TRUE.equals(tag.getHistorize())) {
            Span dash = new Span("—");
            dash.getStyle().set("color", "var(--lumo-tertiary-text-color)");
            return dash;
        }
        Button b = new Button(VaadinIcon.CHART.create());
        b.addThemeVariants(ButtonVariant.LUMO_TERTIARY_INLINE, ButtonVariant.LUMO_SMALL);
        b.setTooltipText("История тега " + tag.getName());
        b.addClickListener(e ->
                new com.opcproxy.ui.views.HistoryChartDialog(historyQueryService, tag).open());
        return b;
    }
    private void buildDetailGrid() {
        detailGrid.setSizeFull();
        detailGrid.addColumn(Tag::getName).setHeader("Tag").setFlexGrow(2).setSortable(true).setResizable(true);
        detailGrid.addColumn(this::connectionNameOf).setHeader("Server").setFlexGrow(1).setResizable(true);
        detailGrid.addColumn(Tag::getSourceItemId).setHeader("ItemID").setFlexGrow(2).setResizable(true);
        detailGrid.addColumn(tag -> tag.getDataType() != null ? tag.getDataType().name() : "—").setHeader("Type").setFlexGrow(1).setResizable(true);
        detailGrid.addComponentColumn(this::tagValueSpan).setHeader("Value").setFlexGrow(1);
        detailGrid.addComponentColumn(this::qualityBadge).setHeader("Quality").setFlexGrow(1);
        detailGrid.addComponentColumn(this::statusIcons).setHeader("Status").setFlexGrow(0).setWidth("110px");
        detailGrid.addComponentColumn(this::historyCell).setHeader("История").setFlexGrow(0).setWidth("80px"); // ← ДОБАВИТЬ
        detailGrid.setPartNameGenerator(this::detailRowClass);
        detailGrid.setSelectionMode(Grid.SelectionMode.SINGLE);

        GridContextMenu<Tag> menu = detailGrid.addContextMenu();
        menu.addItem("Add new tag…", e -> openTagDialogForCreate(selectedServer));
        menu.addItem("Edit", e -> e.getItem().ifPresent(t -> editTag(t.getId())));
        menu.addItem("Delete", e -> e.getItem().ifPresent(this::confirmDeleteTag));
        menu.addItem("Copy tag…", e -> e.getItem().ifPresent(this::copyTagAction));
        menu.addComponent(new Hr());
        menu.addItem("Enable tag", e -> e.getItem().ifPresent(t -> toggleTag(t, true)));
        menu.addItem("Disable tag", e -> e.getItem().ifPresent(t -> toggleTag(t, false)));

        detailProvider = new ListDataProvider<>(new ArrayList<>());
        detailGrid.setDataProvider(detailProvider);

        // T-интерфейс: слушатель выбора тега для панели деталей
        detailGrid.asSingleSelect().addValueChangeListener(e -> updateTagDetails(e.getValue()));
    }
    private void openTagDialogForCreate(OpcDaConnection presetConnection) {
        // Очищаем правую панель
        tagDetailsPanel.removeAll();

        // Настраиваем поведение при нажатии "Отмена"
        tagDialog.setOnCancelCallback(() -> {
            tagDetailsPanel.removeAll();
            tagDetailsPanel.add(new Span("Выберите тег для просмотра деталей"));
            selectedDetailTag = null;
        });

        // Подготавливаем форму для НОВОГО тега
        tagDialog.edit(null, presetConnection);

        // Добавляем форму в панель
        tagDetailsPanel.add(tagDialog);
        tagDetailsPanel.expand(tagDialog);

        // Снимаем выделение с таблицы тегов, чтобы пользователь не путался
        detailGrid.deselectAll();
        selectedDetailTag = null;
    }

    /** MINI-ТЗ п.2: у тега настроены уставки? */
    private boolean hasAlarmConfig(Tag tag) {
        return TagAttributesConfig.parse(tag.getAttributes()).hasLevelAlarm();
    }

    private static boolean boolAttr(Map<String, Variant> attrs, String key) {
        Variant v = attrs != null ? attrs.get(key) : null;
        return v != null && v.asBoolean(false);
    }

    /** Цвет колокольчика: активная уставка → её цвет; иначе — цвет «нормы».
     *  Приоритет: HH > High > Low > LL (Q4). */
    private String alarmBellColor(Tag tag) {
        TagAttributesConfig cfg = TagAttributesConfig.parse(tag.getAttributes());
        var tv = tagRegistry.getTagValue(tag.getId()).orElse(null);
        if (tv == null) return cfg.effectiveNormalColor();
        Map<String, Variant> a = tv.getAttributes();
        if (boolAttr(a, LevelAlarmChainItem.HIGHHIGH_ALARM)) return cfg.effectiveHighHighColor();
        if (boolAttr(a, LevelAlarmChainItem.HIGH_ALARM))     return cfg.effectiveHighColor();
        if (boolAttr(a, LevelAlarmChainItem.LOW_ALARM))      return cfg.effectiveLowColor();
        if (boolAttr(a, LevelAlarmChainItem.LOWLOW_ALARM))   return cfg.effectiveLowLowColor();
        return cfg.effectiveNormalColor();
    }

    private String alarmTitle(Tag tag) {
        var tv = tagRegistry.getTagValue(tag.getId()).orElse(null);
        if (tv == null) return "Аларм: нет данных";
        Map<String, Variant> a = tv.getAttributes();
        StringBuilder sb = new StringBuilder();
        if (boolAttr(a, LevelAlarmChainItem.HIGHHIGH_ALARM)) sb.append("HIGH-HIGH ");
        if (boolAttr(a, LevelAlarmChainItem.HIGH_ALARM))     sb.append("HIGH ");
        if (boolAttr(a, LevelAlarmChainItem.LOW_ALARM))      sb.append("LOW ");
        if (boolAttr(a, LevelAlarmChainItem.LOWLOW_ALARM))   sb.append("LOW-LOW ");
        return sb.isEmpty() ? "Аларм: норма" : "Аларм активен: " + sb.toString().trim();
    }

    /**
     * MINI-ТЗ п.1 + п.2. Состав колонки Status:
     *  - SIM-чип (не кружок) — если simulated;
     *  - колокольчик — если настроены уставки, цвет = alarmBellColor();
     *  - кружок — ТОЛЬКО если useDefaultValue=true; цвет = качество ЦЕЛЕВОГО тега
     *    (Good → зелёный, иначе → красный). Без галочки кружка НЕТ.
     * Emoji 🟢/🔴/🔔 не использованы: они не перекрашиваются CSS — берём SVG-иконки.
     */
    /** Один тег = один режим = один индикатор (взаимоисключение). */
    /**
     * Индикаторы НЕЗАВИСИМЫ и складываются: у тега может быть 0–3 иконки.
     *  SIM  — simulated=true (флаг конфигурации, всегда);
     *  ●    — useDefaultValue=true; цвет = эффективное качество целевого тега
     *         (Good→зелёный; сервер «в отвале»→красный, FORCE_GOOD его не маскирует);
     *  🔔   — уставки заданы И аларм активен; цвет сработавшей уставки (HH>High>Low>LL).
     */
    private HorizontalLayout statusIcons(Tag tag) {
        HorizontalLayout icons = new HorizontalLayout();
        icons.setSpacing(false);
        icons.setPadding(false);
        icons.getStyle().set("gap", "4px");
        icons.setAlignItems(FlexComponent.Alignment.CENTER);

        if (Boolean.TRUE.equals(tag.getSimulated())) {
            Span sim = new Span("SIM");
            sim.getStyle()
                    .set("font-size", "var(--lumo-font-size-xxs)").set("font-weight", "700")
                    .set("color", "#1e88e5").set("border", "1px solid #1e88e5")
                    .set("border-radius", "4px").set("padding", "0 4px").set("line-height", "14px");
            sim.getElement().setProperty("title",
                    "Имитация: " + SimulationConfig.parse(tag.getSimulationConfig()).mode().name()
                            + " | реальный DA: " + underlyingQualityOf(tag.getId()));
            icons.add(sim);
        }

        if (Boolean.TRUE.equals(tag.getUseDefaultValue())) {
            String q = qualityOf(tag);
            boolean good = Quality.of(q).isGood();
            Icon dot = VaadinIcon.CIRCLE.create();
            dot.setSize("10px");
            dot.setColor(good ? "var(--lumo-success-color)" : "var(--lumo-error-color)");
            dot.getElement().setProperty("title", good
                    ? "Default: качество Good"
                    : "Default: качество " + q + " (подстановка/недоступен)");
            icons.add(dot);
        }

        // Колокольчик: включён аларм → виден ВСЕГДА.
        // Норма → цвет нормального режима; отклонение → цвет сработавшей уставки.
        if (alarmEnabledOf(tag)) {
            Icon bell = VaadinIcon.BELL.create();
            bell.setSize("14px");
            bell.setColor(alarmBellColor(tag));   // inactive → effectiveNormalColor()
            bell.getElement().setProperty("title", alarmTitle(tag));
            icons.add(bell);
        }

        if (icons.getComponentCount() == 0) icons.add(new Span("—"));
        return icons;
    }
    private Span statusIndicator(Tag tag) {
        Span icon = new Span();
        String quality = qualityOf(tag);

        if (hasActiveAlarm(tag)) {
            icon.setText("🔔");
            icon.getElement().setProperty("title", "Сработал алярм!");
            return icon;
        }
        // P0-22: simulated → голубой кружок (приоритет выше _status)
        if (Boolean.TRUE.equals(tag.getSimulated())) {
            icon.setText("🔵");
            icon.getElement().setProperty("title",
                    "Имитация: " + com.opcproxy.simulation.SimulationConfig
                            .parse(tag.getSimulationConfig()).mode().name()
                            + " | underlying DA: " + underlyingQualityOf(tag.getId()));
            return icon;
        }

        if (Boolean.TRUE.equals(tag.getUseDefaultValue())) {
            var stv = tagRegistry.getTagValueByName(tag.getName() + TagRegistry.STATUS_SUFFIX).orElse(null);
            boolean isGood = stv != null && Boolean.TRUE.equals(stv.getValue());
            icon.setText(isGood ? "🟢" : "🔴");
            icon.getElement().setProperty("title",
                    "Default Status: " + (isGood ? "Good" : "Bad/Substituted"));
        } else {
            boolean isGood = quality.startsWith("Good");
            icon.setText(isGood ? "🟢" : "🔴");
            icon.getElement().setProperty("title", "Quality: " + quality);
        }
        return icon;
    }

    private String underlyingQualityOf(Long tagId) {
        return tagRegistry.getSnapshot(tagId) != null
                ? tagRegistry.getSnapshot(tagId).underlyingQuality() : "—";
    }
    private void updateTagDetails(Tag tag) {
        selectedDetailTag = tag;
        tagDetailsPanel.removeAll();
        if (tag == null) {
            tagDetailsPanel.add(new Span("Выберите тег для просмотра деталей"));
            return;
        }

        H3 title = new H3(tag.getName());
        title.addClassNames(LumoUtility.Margin.Bottom.NONE, LumoUtility.Margin.Top.NONE);

        // --- СЕКЦИЯ 1: Идентификация ---
        FormLayout idForm = new FormLayout();
        idForm.setResponsiveSteps(new FormLayout.ResponsiveStep("0", 2));
        idForm.addFormItem(new Span(String.valueOf(tag.getId())), "ID тега");
        idForm.addFormItem(new Span("Tags/" + tag.getId()), "NodeId (UA)");
        idForm.addFormItem(new Span(tag.getSourceType().name()), "Source Type");
        idForm.addFormItem(new Span(tag.getDataType() != null ? tag.getDataType().name() : "—"), "Data Type");
        idForm.addFormItem(new Span(connectionNameOf(tag)), "Сервер / Подключение");
        idForm.addFormItem(new Span(tag.getSourceItemId() != null ? tag.getSourceItemId() : "—"), "ItemID / Формула");

        // --- СЕКЦИЯ 2: Текущее значение (привязываем к полям класса) ---
        TagValueSnapshot snap = tagRegistry.getSnapshot(tag.getId());
        FormLayout valForm = new FormLayout();
        valForm.setResponsiveSteps(new FormLayout.ResponsiveStep("0", 2));

        detailValueSpan = new Span("—");
        detailValueSpan.addClassNames(LumoUtility.FontWeight.BOLD, LumoUtility.FontSize.LARGE);

        detailStatusSpan = new Span("—");
        detailStatusSpan.addClassNames(LumoUtility.FontWeight.BOLD);

        valForm.addFormItem(detailValueSpan, "Текущее значение");
        valForm.addFormItem(detailStatusSpan, "Качество");

        String ts = (snap != null && snap.timestamp() != null)
                ? TS_FMT.format(snap.timestamp().atZone(ZoneId.systemDefault())) : "—";
        String sub = snap != null ? snap.subscriptionState().name() : "UNKNOWN";
        valForm.addFormItem(new Span(ts), "Timestamp (источник)");
        valForm.addFormItem(new Span(sub), "Состояние подписки");

        tagDetailsPanel.add(title, new Hr(), new H4("Идентификация"), idForm, new Hr(), new H4("Значение"), valForm);

        // --- СЕКЦИЯ 3: Симуляция (если включена) ---
        if (Boolean.TRUE.equals(tag.getSimulated())) {
            FormLayout simForm = new FormLayout();
            simForm.setResponsiveSteps(new FormLayout.ResponsiveStep("0", 2));
            SimulationConfig cfg = SimulationConfig.parse(tag.getSimulationConfig());
            simForm.addFormItem(new Span(cfg.mode().name()), "Режим имитации");
            String uQual = snap != null ? snap.underlyingQuality() : "—";
            String uVal = (snap != null && !snap.underlyingValue().isNull())
                    ? String.valueOf(snap.underlyingValue().getValue()) : "—";
            simForm.addFormItem(new Span(uVal + " (" + uQual + ")"), "Реальный DA (Underlying)");
            tagDetailsPanel.add(new Hr(), new H4("Имитация (Simulation)"), simForm);
        }

        // --- СЕКЦИЯ 4: Алармы (НОВОЕ) ---
        TagAttributesConfig cfg = TagAttributesConfig.parse(tag.getAttributes());
        if (cfg.effectiveAlarmEnabled() || cfg.hasLevelAlarm()) {
            FormLayout alarmForm = new FormLayout();
            alarmForm.setResponsiveSteps(new FormLayout.ResponsiveStep("0", 2));

            detailAlarmSpan = new Span("—");
            detailAlarmSpan.addClassNames(LumoUtility.FontWeight.BOLD);

            alarmForm.addFormItem(new Span(cfg.highPreset() != null ? cfg.highPreset().toString() : "—"), "High Preset");
            alarmForm.addFormItem(new Span(cfg.lowPreset() != null ? cfg.lowPreset().toString() : "—"), "Low Preset");
            alarmForm.addFormItem(detailAlarmSpan, "Состояние аларма");

            tagDetailsPanel.add(new Hr(), new H4("Алармы и Масштабирование"), alarmForm);
        }

        // --- СЕКЦИЯ 5: MQTT ---
        if (Boolean.TRUE.equals(tag.getPublishMqtt())) {
            FormLayout mqttForm = new FormLayout();
            mqttForm.setResponsiveSteps(new FormLayout.ResponsiveStep("0", 1));
            String topic = tag.getMqttTopicOverride() != null ? tag.getMqttTopicOverride() : "gateway/default/tags/" + tag.getName();
            mqttForm.addFormItem(new Span(topic), "MQTT Topic");
            tagDetailsPanel.add(new Hr(), new H4("MQTT"), mqttForm);
        }

        // --- Кнопки ---
        Button editBtn = new Button("Редактировать тег", new Icon(VaadinIcon.EDIT));
        editBtn.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        editBtn.addClickListener(e -> editTag(tag.getId()));
        Button historyBtn = new Button("История", new Icon(VaadinIcon.CHART));
        boolean historized = Boolean.TRUE.equals(selectedDetailTag.getHistorize());
        historyBtn.setEnabled(historized);
        historyBtn.setTooltipText(historized
                ? "Ретроспектива тега (tag_history / OPC UA HistoryRead)"
                : "Включите «Историзация» в карточке тега");
        historyBtn.addClickListener(e ->
                new com.opcproxy.ui.views.HistoryChartDialog(historyQueryService, selectedDetailTag).open());

        HorizontalLayout actions = new HorizontalLayout(editBtn, historyBtn);
        actions.setWidthFull();
        actions.setJustifyContentMode(FlexComponent.JustifyContentMode.CENTER);
        tagDetailsPanel.add(new Hr(), actions);

        // Первичное заполнение значений
        updateDetailPanelValues();
    }
    private void updateDetailPanelValues() {
        if (selectedDetailTag == null) return;
        var tv = tagRegistry.getTagValue(selectedDetailTag.getId()).orElse(null);

        if (detailValueSpan != null) {
            detailValueSpan.setText(tv != null && tv.getValue() != null ? String.valueOf(tv.getValue()) : "—");
        }
        if (detailStatusSpan != null && tv != null) {
            detailStatusSpan.setText(tv.getQuality());
            detailStatusSpan.getStyle().set("color", colorForQuality(tv.getQuality()));
        }
        if (detailAlarmSpan != null) {
            if (!alarmEnabledOf(selectedDetailTag)) {
                detailAlarmSpan.setText("Аларм выключен");
                detailAlarmSpan.getStyle().set("color", "var(--lumo-secondary-text-color)");
            } else if (tv != null) {
                boolean active = hasActiveAlarm(selectedDetailTag);
                detailAlarmSpan.setText(active
                        ? "🔔 СРАБОТАЛ — " + alarmTitle(selectedDetailTag)
                        : "Норма");
                detailAlarmSpan.getStyle().set("color", alarmBellColor(selectedDetailTag));
            }
        }
    }
    private void editTag(Long tagId) {
        tagService.findById(tagId).ifPresentOrElse(tag -> {
            tagDetailsPanel.removeAll();

            tagDialog.setOnCancelCallback(() -> {
                updateTagDetails(tag);
            });

            tagDialog.edit(tag);
            tagDetailsPanel.add(tagDialog);

            // ДОБАВИТЬ: заставляем форму занять всё доступное пространство
            tagDetailsPanel.expand(tagDialog);

        }, () -> Notification.show("Tag not found", 2000, Notification.Position.MIDDLE));
    }
    private boolean hasActiveAlarm(Tag tag) {
        var tv = tagRegistry.getTagValue(tag.getId()).orElse(null);
        if (tv == null || tv.getAttributes() == null) return false;
        return tv.getAttributes().entrySet().stream()
                .anyMatch(e -> e.getKey().endsWith(".alarm") && e.getValue().asBoolean());
    }
    private void toggleTag(Tag tag, boolean enabled) { tagService.setEnabled(tag.getId(), enabled); refreshDetail(); refreshMaster(); }

    private void confirmDeleteTag(Tag tag) {
        ConfirmDialog d = new ConfirmDialog();
        d.setHeader("Delete Tag");
        d.setText("Удалить '" + tag.getName() + "'?");
        d.setConfirmText("Delete");
        d.setConfirmButtonTheme("error primary");
        d.addConfirmListener(e -> { tagService.delete(tag.getId()); refreshDetail(); refreshMaster(); Notification.show("Tag deleted", 2000, Notification.Position.BOTTOM_END); });
        d.open();
    }

    private void selectServer(OpcDaConnection conn) { selectedServer = conn; refreshDetail(); }
    private void clearServerSelection() { selectedServer = null; refreshDetail(); }

    private void refreshDetail() {
        refreshTagSnapshot();
        tagValueSpans.clear();
        lastQualitySignature = 0;
        detailProvider.getItems().clear();
        detailProvider.getItems().addAll(visibleTags());
        detailProvider.refreshAll();
    }

    private List<Tag> currentTags() {
        List<Tag> tags = tagSnapshot;
        if (selectedServer != null) {
            tags = tags.stream().filter(t ->
                    t.getSourceType() == SourceType.CALC || // CALC видим всегда
                            (t.getConnection() != null && selectedServer.getId().equals(t.getConnection().getId()))
            ).toList();
        }
        return tags.stream().sorted(java.util.Comparator.comparing(Tag::getId, java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder()))).collect(Collectors.toList());
    }

    private List<Tag> visibleTags() {
        String f = tagFilter.getValue() == null ? "" : tagFilter.getValue().toLowerCase();
        boolean onlyGood = onlyGoodTags.getValue();
        return currentTags().stream()
                .filter(t -> f.isEmpty() || contains(t.getName(), f) || contains(t.getSourceItemId(), f))
                .filter(t -> !onlyGood || qualityOf(t).startsWith("Good"))
                .collect(Collectors.toList());
    }

    private String connectionNameOf(Tag tag) { return tag.getConnection() != null ? tag.getConnection().getName() : "—"; }

    private void refreshMaster() {
        refreshTagSnapshot();
        List<OpcDaConnection> all = connectionService.findAll();
        boolean onlyActive = onlyActiveServers.getValue();
        String f = serverFilter.getValue() == null ? "" : serverFilter.getValue().toLowerCase();
        ConnectionState statusFilter = serverStatusFilter.getValue();

        List<OpcDaConnection> filtered = all.stream()
                .filter(c -> !onlyActive || Boolean.TRUE.equals(c.getEnabled()))
                .filter(c -> f.isEmpty() || contains(c.getName(), f) || contains(c.getHost(), f) || contains(c.getProgIdOrClsid(), f))
                .filter(c -> statusFilter == null || connectionManager.getReportedState(c.getId()) == statusFilter)
                .sorted(java.util.Comparator.comparing(OpcDaConnection::getId)).toList();
        masterProvider.getItems().clear();
        masterProvider.getItems().addAll(filtered);
        masterProvider.refreshAll();
        if (selectedServer != null && filtered.stream().noneMatch(c -> c.getId().equals(selectedServer.getId()))) masterGrid.deselectAll();
    }

    private static boolean contains(String s, String lower) { return s != null && s.toLowerCase().contains(lower); }

    private String qualityOf(Tag tag) { return tagRegistry.getTagValue(tag.getId()).map(TagRegistry.TagValue::getQuality).orElse("Bad_NotRegistered"); }

    private Span statusBadge(OpcDaConnection conn) {
        boolean enabled = Boolean.TRUE.equals(conn.getEnabled());
        ConnectionState st = connectionService.getStatus(conn.getId());
        String text = !enabled ? "DISABLED" : (st == ConnectionState.CONNECTED ? "CONNECTED" : st.name());
        Span s = new Span(text);
        s.addClassNames(LumoUtility.Padding.Horizontal.SMALL, LumoUtility.FontSize.XSMALL, LumoUtility.FontWeight.BOLD, LumoUtility.BorderRadius.MEDIUM);
        s.getStyle().set("color", !enabled || st != ConnectionState.CONNECTED ? "var(--lumo-error-color)" : "var(--lumo-success-color)");
        return s;
    }

    private Span tagCountBadge(OpcDaConnection conn) {
        List<Tag> tags = tagSnapshot.stream().filter(t -> t.getConnection() != null && conn.getId().equals(t.getConnection().getId())).toList();
        long good = tags.stream().filter(t -> qualityOf(t).startsWith("Good")).count();
        Span s = new Span(good + "/" + tags.size());
        s.addClassNames(LumoUtility.FontSize.XSMALL);
        s.getStyle().set("color", good == tags.size() && !tags.isEmpty() ? "var(--lumo-success-color)" : "var(--lumo-warning-color)");
        return s;
    }

    private Span tagValueSpan(Tag tag) {
        Span span = new Span("—");
        span.addClassNames(LumoUtility.FontSize.SMALL);
        tagValueSpans.put(tag.getId(), span);
        applyValue(tag.getId());
        return span;
    }

    private void applyValue(Long tagId) {
        Span span = tagValueSpans.get(tagId);
        if (span == null) return;
        var tv = tagRegistry.getTagValue(tagId).orElse(null);
        Object v = tv != null ? tv.getValue() : null;
        String q = tv != null ? tv.getQuality() : "Bad";
        span.setText(v != null ? String.valueOf(v) : "—");
        span.getStyle().set("color", colorForQuality(q));
        if (tv != null && tv.getTimestamp() != null) span.getElement().setProperty("title", "Updated: " + TS_FMT.format(tv.getTimestamp().atZone(ZoneId.systemDefault())));
    }

    private String colorForQuality(String q) {
        return switch (Quality.of(q).level()) {
            case GOOD -> "var(--lumo-success-color)";
            case UNCERTAIN -> "var(--lumo-warning-color)";
            case BAD -> "var(--lumo-error-color)";
        };
    }

    private Span qualityBadge(Tag tag) {
        String q = qualityOf(tag);
        Span s = new Span(q);
        s.addClassNames(LumoUtility.Padding.Horizontal.SMALL, LumoUtility.FontSize.XSMALL, LumoUtility.FontWeight.BOLD, LumoUtility.BorderRadius.MEDIUM);
        s.getStyle().set("color", colorForQuality(q));
        return s;
    }

    private HorizontalLayout serverActions(OpcDaConnection conn) {
        boolean enabled = Boolean.TRUE.equals(conn.getEnabled());
        Button toggle = new Button(enabled ? "Disable" : "Enable");
        toggle.addThemeVariants(ButtonVariant.LUMO_SMALL, enabled ? ButtonVariant.LUMO_ERROR : ButtonVariant.LUMO_SUCCESS);
        toggle.addClickListener(e -> { connectionService.setEnabled(conn.getId(), !enabled); refreshMaster(); });

        boolean isForced = connectionManager.isForceDisconnected(conn.getId());
        Icon icon = new Icon(isForced ? VaadinIcon.PLUG : VaadinIcon.POWER_OFF);
        icon.setSize("20px");
        icon.setColor(isForced ? "var(--lumo-success-color)" : "var(--lumo-error-color)");

        Button forceDiscBtn = new Button(icon);
        forceDiscBtn.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        forceDiscBtn.setTooltipText(isForced ? "Восстановить DCOM-связь" : "Разорвать DCOM-связь");
        forceDiscBtn.addClickListener(e -> {
            connectionManager.toggleForceDisconnect(conn.getId());
            refreshMaster();
        });

        Button edit = new Button(new Icon(VaadinIcon.EDIT));
        edit.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        edit.addClickListener(e -> connectionsDialog.edit(connectionService.findById(conn.getId()).orElse(null)));

        Button reconnect = new Button(new Icon(VaadinIcon.REFRESH));
        reconnect.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        reconnect.addClickListener(e -> { connectionService.reconnect(conn.getId()); refreshMaster(); });

        HorizontalLayout h = new HorizontalLayout(forceDiscBtn, toggle, edit, reconnect);
        h.setSpacing(false);
        h.setJustifyContentMode(FlexComponent.JustifyContentMode.CENTER);
        return h;
    }

    private int qualitySignature() {
        return currentTags().stream().mapToInt(t -> Objects.hash(
                t.getId(),
                qualityOf(t),
                Boolean.TRUE.equals(t.getUseDefaultValue()),
                Boolean.TRUE.equals(t.getSimulated()),
                alarmEnabledOf(t),
                alarmEnabledOf(t) ? alarmBellColor(t) : null
        )).reduce(0, Integer::sum);
    }
    @Override
    protected void onAttach(AttachEvent event) {
        super.onAttach(event);
        UI ui = event.getUI();
        UiPollRegistry.acquire(ui, 1000);
        tagConfigUnsubscribe = tagConfigBroadcaster.subscribe(ev -> snapshotDirty = true);

        pollRegistration = ui.addPollListener(e -> {
            if (snapshotDirty) {
                snapshotDirty = false;
                refreshDetail();
                refreshMaster();
                return;
            }
            tagValueSpans.keySet().forEach(this::applyValue);
            updateDetailPanelValues(); // Обновляем панель деталей
            int sig = qualitySignature();
            if (sig != lastQualitySignature) {
                lastQualitySignature = sig;
                detailGrid.getDataProvider().refreshAll();
            }
            masterGrid.getDataProvider().refreshAll();
        });
        statusUnsubscribe = statusBroadcaster.subscribe(ev -> { /* без изменений */ });
    }

    @Override
    protected void onDetach(DetachEvent event) {
        if (pollRegistration != null) { pollRegistration.remove(); pollRegistration = null; }
        if (statusUnsubscribe != null) { statusUnsubscribe.run(); statusUnsubscribe = null; }
        if (tagConfigUnsubscribe != null) { tagConfigUnsubscribe.run(); tagConfigUnsubscribe = null; }
        UiPollRegistry.release(event.getUI());
        super.onDetach(event);
    }
    /** Мастер-галочка «Включить аларм» (легаси с уставками → включено). */
    private boolean alarmEnabledOf(Tag tag) {
        return TagAttributesConfig.parse(tag.getAttributes()).effectiveAlarmEnabled();
    }
}