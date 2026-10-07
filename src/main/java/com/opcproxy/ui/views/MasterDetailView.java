package com.opcproxy.ui.views;

import com.opcproxy.calc.CalcDependencyValidator;
import com.opcproxy.csv.CsvConnectionService;
import com.opcproxy.csv.CsvFormatService;
import com.opcproxy.csv.CsvTagService;
import com.opcproxy.opcda.ConnectionState;
import com.opcproxy.opcda.OpcDaConnectionManager;
import com.opcproxy.opcda.async.ConnectionTestService;
import com.opcproxy.opcda.async.OpcDaExecutorService;
import com.opcproxy.opcda.discovery.OpcDaDiscoveryService;
import com.opcproxy.persistence.entity.OpcDaConnection;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.repository.IntervalProfileRepository;
import com.opcproxy.persistence.repository.OpcDaConnectionRepository;
import com.opcproxy.security.PasswordCipher;
import com.opcproxy.tags.TagRegistry;
import com.opcproxy.ui.UiPollRegistry;
import com.opcproxy.ui.services.*;
import com.vaadin.flow.component.AttachEvent;
import com.vaadin.flow.component.DetachEvent;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.confirmdialog.ConfirmDialog;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.grid.contextmenu.GridContextMenu;
import com.vaadin.flow.component.html.Anchor;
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
import com.vaadin.flow.data.provider.ListDataProvider;
import com.vaadin.flow.data.value.ValueChangeMode;
import com.vaadin.flow.router.PageTitle;
import com.vaadin.flow.router.Route;
import com.vaadin.flow.shared.Registration;
import com.vaadin.flow.theme.lumo.LumoUtility;
import jakarta.annotation.security.PermitAll;
import lombok.extern.slf4j.Slf4j;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Master-Detail: слева — серверы (мастер), справа — теги выделенного сервера.
 * Без выделения — все теги. Живые значения, фильтры, цветовая индикация.
 * <p>
 * Live-обновления на poll (1 с):
 * - значения тегов — напрямую через span-ссылки;
 * - статусы серверов (мастер) — через refreshAll() (пересчёт partNameGenerator);
 * - качество тегов (detail) — refreshAll() только при изменении сигнатуры качеств.
 */
@Slf4j
@PageTitle("Servers & Tags")
@Route(value = "masterdetail", layout = com.opcproxy.ui.MainLayout.class)
@PermitAll
public class MasterDetailView extends VerticalLayout {
    private final TagConfigBroadcaster tagConfigBroadcaster;   // + параметр конструктора
    private volatile boolean snapshotDirty = false;
    private Runnable tagConfigUnsubscribe;

    private volatile List<Tag> tagSnapshot = List.of();
    private final OpcDaConnectionManager connectionManager;
    // --- Поле (вместо csvTagServic с опечаткой) + параметр конструктора ---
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

    private final ConnectionStatusBroadcaster statusBroadcaster;   // + в конструктор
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

    private OpcDaConnection selectedServer;      // null = показать все теги
    private ListDataProvider<Tag> detailProvider;
    private ListDataProvider<OpcDaConnection> masterProvider;
    private final OpcDaExecutorService executor;
    private final OpcDaDiscoveryService discoveryService;
    private final PasswordCipher passwordCipher;
    private final IntervalProfileRepository profileRepository;
    private final CalcDependencyValidator calcValidator;

    private final Map<Long, Span> tagValueSpans = new ConcurrentHashMap<>();
    private Registration pollRegistration;

    /**
     * Сигнатура качеств detail-выборки: меняем refreshAll только при изменении.
     */
    private volatile int lastQualitySignature = 0;

    public MasterDetailView(TagConfigBroadcaster tagConfigBroadcaster, OpcDaConnectionManager connectionManager,
                            CsvConnectionService csvConnectionService, CsvTagService csvTagService, CsvFormatService csvFormatService, ConnectionService connectionService, TagService tagService, TagRegistry tagRegistry, OpcDaConnectionRepository connectionRepository, ConnectionStatusBroadcaster statusBroadcaster, IntervalProfileRepository profileRepository, CalcDependencyValidator calcValidator, ConnectionTestService connectionTestService, UserOpcService userOpcService, OpcDaExecutorService executor, OpcDaDiscoveryService discoveryService, PasswordCipher passwordCipher) {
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
        this.connectionsDialog = new ConnectionsDialog(connectionService, connectionTestService, userOpcService, this::refreshMaster, discoveryService, passwordCipher);

        this.statusBroadcaster = statusBroadcaster;
        this.profileRepository = profileRepository;
        this.calcValidator = calcValidator;
        this.tagDialog = new TagDialog(tagService, connectionRepository, calcValidator, this::refreshDetail, profileRepository);

        addClassNames(LumoUtility.Padding.MEDIUM, LumoUtility.Gap.MEDIUM);
        setSizeFull();

        add(createHeader(), createFilters(), createSplit());
        createMasterContextMenu();
        refreshMaster();
    }
    private void refreshTagSnapshot() {
        tagSnapshot = tagService.findAll();       // ОДНА загрузка на poll/refresh
    }
    // ---------------- Header ----------------

    // ---------------- Header ----------------
    // Этап 3 (ТЗ 4.2 §4.1): кнопки перенесены НАД таблицами (в master/detail
    // панели) — header содержит только заголовок.
    private HorizontalLayout createHeader() {
        H2 title = new H2("Servers & Tags");
        title.addClassNames(LumoUtility.Margin.Bottom.NONE);
        HorizontalLayout h = new HorizontalLayout(title);
        h.setWidthFull();
        return h;
    }

    // ---------------- Filters ----------------

    private HorizontalLayout createFilters() {
        serverFilter.setPlaceholder("Name / host / ProgID / CLSID…");
        serverFilter.setClearButtonVisible(true);
        serverFilter.setValueChangeMode(ValueChangeMode.LAZY);
        serverFilter.addValueChangeListener(e -> masterGrid.getDataProvider().refreshAll());

        tagFilter.setPlaceholder("Tag name / ItemID…");
        tagFilter.setClearButtonVisible(true);
        tagFilter.setValueChangeMode(ValueChangeMode.LAZY);
        tagFilter.addValueChangeListener(e -> detailGrid.getDataProvider().refreshAll());

        onlyActiveServers.addValueChangeListener(e -> masterGrid.getDataProvider().refreshAll());
        onlyGoodTags.addValueChangeListener(e -> {
            lastQualitySignature = 0;   // форс-пересчёт при смене фильтра
            detailGrid.getDataProvider().refreshAll();
        });

        HorizontalLayout h = new HorizontalLayout(serverFilter, tagFilter, onlyActiveServers, onlyGoodTags);
        h.setWidthFull();
        h.setAlignItems(FlexComponent.Alignment.END);
        return h;
    }


    // ---------------- Master / Detail ----------------
    private SplitLayout createSplit() {
        buildMasterGrid();
        buildDetailGrid();


        // ---------- master-тулбар ----------
        Button addServer = iconBtn(VaadinIcon.PLUS_CIRCLE, "Add Server", ButtonVariant.LUMO_PRIMARY);
        addServer.addClickListener(e -> connectionsDialog.edit(null));

        Button editServer = iconBtn(VaadinIcon.EDIT, "Edit selected server", null);
        editServer.addClickListener(e -> withSelectedMaster(c ->
                connectionsDialog.edit(connectionService.findById(c.getId()).orElse(null))));

        Button copyServer = iconBtn(VaadinIcon.COPY, "Copy selected server", null);
        copyServer.addClickListener(e -> withSelectedMaster(this::copyServerDialog));

        Button reconnectServer = iconBtn(VaadinIcon.REFRESH, "Reconnect selected server", null);
        reconnectServer.addClickListener(e -> withSelectedMaster(c -> {
            connectionService.reconnect(c.getId());
            refreshMaster();
        }));

        Button enableServer = iconBtn(VaadinIcon.CHECK_CIRCLE, "Enable selected server",
                ButtonVariant.LUMO_SUCCESS);
        enableServer.addClickListener(e -> withSelectedMaster(c -> {
            connectionService.setEnabled(c.getId(), true);
            refreshMaster();
            refreshDetail();
        }));

        Button disableServer = iconBtn(VaadinIcon.CLOSE_CIRCLE, "Disable selected server",
                ButtonVariant.LUMO_ERROR);
        disableServer.addClickListener(e -> withSelectedMaster(c -> {
            connectionService.setEnabled(c.getId(), false);
            refreshMaster();
            refreshDetail();
        }));

        Button deleteServer = iconBtn(VaadinIcon.TRASH, "Delete selected server",
                ButtonVariant.LUMO_ERROR);
        deleteServer.addClickListener(e -> withSelectedMaster(this::confirmDeleteServer));

        enableAllServers.addThemeVariants(ButtonVariant.LUMO_SUCCESS, ButtonVariant.LUMO_SMALL);
        enableAllServers.addClickListener(e -> setAllServers(true));
        disableAllServers.addThemeVariants(ButtonVariant.LUMO_ERROR, ButtonVariant.LUMO_SMALL);
        disableAllServers.addClickListener(e -> setAllServers(false));

        Span masterSpacer = new Span();
        HorizontalLayout masterToolbar = new HorizontalLayout(
                addServer, editServer, copyServer, reconnectServer,
                enableServer, disableServer, deleteServer,
                masterSpacer, enableAllServers, disableAllServers);
        styleToolbar(masterToolbar, masterSpacer);

        VerticalLayout masterPanel = new VerticalLayout(masterToolbar, masterGrid);
        masterPanel.setSizeFull();
        masterPanel.setPadding(false);
        masterPanel.setSpacing(false);
        masterPanel.expand(masterGrid);   // ФИКС: грид flex-grow=1, тулбар — авто-высота

        // ---------- detail-тулбар ----------
        Button addTag = new Button(new Icon(VaadinIcon.PLUS));
        addTag.addThemeVariants(ButtonVariant.LUMO_PRIMARY, ButtonVariant.LUMO_SMALL);
        addTag.setTooltipText("Add Tag");
        addTag.addClickListener(e -> tagDialog.edit(null, selectedServer));

        Button editTagBtn = iconBtn(VaadinIcon.EDIT, "Edit selected tag", null);
        editTagBtn.addClickListener(e ->
                detailGrid.getSelectionModel().getFirstSelectedItem()
                        .ifPresent(t -> editTag(t.getId())));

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
        // ФИКС: copyTagBtn создавался, но НЕ добавлялся в тулбар — кнопка была невидима
        HorizontalLayout detailToolbar = new HorizontalLayout(tagsTitle, addTag, editTagBtn,
                copyTagBtn, enableTag, disableTag, deleteTag,
                detailSpacer, findTag, detailEnableAll, detailDisableAll);
        styleToolbar(detailToolbar, detailSpacer);

        VerticalLayout detailPanel = new VerticalLayout(detailToolbar, detailGrid);
        detailPanel.setSizeFull();
        detailPanel.setPadding(false);
        detailPanel.setSpacing(false);
        detailPanel.expand(detailGrid);   // ФИКС: симметрично master

        SplitLayout split = new SplitLayout(masterPanel, detailPanel);
        split.setSizeFull();
        split.setSplitterPosition(45);
        return split;
    }

    /**
     * П.1.2 + Этап 3: bulk-переключение всех серверов. Каскад на теги —
     * внутри ConnectionService.setEnabled (Bad_Disabled для каждого тега сервера).
     * Вызывается кнопками Enable All / Disable All Servers в master-тулбаре.
     */
    private void setAllServers(boolean enabled) {
        int n = 0;
        for (OpcDaConnection c : connectionService.findAll()) {
            if (Boolean.TRUE.equals(c.getEnabled()) != enabled) n++;
            connectionService.setEnabled(c.getId(), enabled);   // каскад на теги внутри
        }
        Notification.show((enabled ? "Enabled" : "Disabled") + " servers: " + n,
                2000, Notification.Position.BOTTOM_END);
        refreshMaster();
        refreshDetail();
    }

    // ---------- хелперы тулбаров (дизайн п.8: small-иконки, tooltip, разделитель) ----------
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
        toolbar.expand(spacer);                       // действия слева, bulk-кнопки справа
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

        menu.addItem("Edit", e -> e.getItem().ifPresent(c ->
                connectionsDialog.edit(connectionService.findById(c.getId()).orElse(null))));
        menu.addItem("Copy server…", e -> e.getItem().ifPresent(this::copyServerDialog));
        menu.addItem("Delete server", e -> e.getItem().ifPresent(this::confirmDeleteServer));

        // --- НОВОЕ: массовые удаления (обязательно через ConfirmDialog) ---
        menu.addItem("Delete all tags of server",
                e -> e.getItem().ifPresent(this::confirmDeleteAllTagsOfServer));
        menu.addItem("Delete ALL servers", e -> confirmDeleteAllServers());
        menu.addComponent(new com.vaadin.flow.component.html.Hr());

        menu.addItem("Import server from CSV…", e -> openServerImportDialog());
        menu.addItem("Import tags from CSV…", e ->
                e.getItem().ifPresent(this::openTagImportForServer));
        menu.addItem("Auto-import tags…", e -> e.getItem().ifPresent(this::openAutoImportDialog));

        // --- НОВОЕ: экспорт (серверов / тегов выбранного сервера или всех) ---
        menu.addItem("Export servers to CSV…", e -> exportServersCsv());
        menu.addItem("Export tags to CSV…", e -> e.getItem()
                .ifPresentOrElse(this::exportTagsOfServerCsv, this::exportAllTagsCsv));
        menu.addComponent(new com.vaadin.flow.component.html.Hr());

        menu.addItem("Enable server", e -> e.getItem().ifPresent(c -> {
            connectionService.setEnabled(c.getId(), true);
            refreshMaster(); refreshDetail();
        }));
        menu.addItem("Disable server", e -> e.getItem().ifPresent(c -> {
            connectionService.setEnabled(c.getId(), false);
            refreshMaster(); refreshDetail();
        }));
        menu.addItem("Enable all tags of server", e -> e.getItem().ifPresent(c -> {
            int n = tagService.setEnabledByConnection(c.getId(), true);
            Notification.show("Enabled tags: " + n, 2000, Notification.Position.BOTTOM_END);
            refreshDetail(); refreshMaster();
        }));
        menu.addItem("Disable all tags of server", e -> e.getItem().ifPresent(c -> {
            int n = tagService.setEnabledByConnection(c.getId(), false);
            Notification.show("Disabled tags: " + n, 2000, Notification.Position.BOTTOM_END);
            refreshDetail(); refreshMaster();
        }));
    }
    /** Отдача байтов пользователю как файла (Anchor + StreamResource, программный клик). */
    private void downloadCsv(String filename, byte[] bytes) {
        var res = new com.vaadin.flow.server.StreamResource(filename,
                () -> new java.io.ByteArrayInputStream(bytes));
        Anchor anchor = new Anchor(res, "");
        anchor.getElement().setAttribute("download", true);
        add(anchor);
        anchor.getElement().executeJs("this.click()")
                .then(r -> remove(anchor));   // убрать из DOM после клика
    }

    private void exportServersCsv() {
        try {
            downloadCsv("connections.csv",
                    csvConnectionService.exportAll(csvFormatService.current()));
        } catch (Exception e) {
            Notification.show("Ошибка экспорта: " + e.getMessage(), 4000, Notification.Position.MIDDLE);
        }
    }

    private void exportTagsOfServerCsv(OpcDaConnection c) { exportTagsCsv(c); }
    private void exportAllTagsCsv() { exportTagsCsv(null); }

    /** ТОЧКА ИНТЕГРАЦИИ: нужен листинг CsvTagService — см. §6. Сигнатура предполагается
     *  exportAll(CsvFormat) по образцу CsvConnectionService. */
    private void exportTagsCsv(OpcDaConnection server) {
        try {
            byte[] bytes = server != null
                    ? csvTagService.exportOfConnection(server.getName(), csvFormatService.current())
                    : csvTagService.exportAll(csvFormatService.current());
            downloadCsv(server != null ? "tags-" + server.getName() + ".csv" : "tags.csv", bytes);
        } catch (Exception e) {
            Notification.show("Ошибка экспорта: " + e.getMessage(), 4000, Notification.Position.MIDDLE);
        }
    }
    /** Удаление ВСЕХ тегов сервера (подтверждение с количеством; D1: одна транзакция). */
    private void confirmDeleteAllTagsOfServer(OpcDaConnection c) {
        long count = tagService.findAll().stream()
                .filter(t -> t.getConnection() != null
                        && c.getId().equals(t.getConnection().getId()))
                .count();
        if (count == 0) {
            Notification.show("У сервера нет тегов", 2000, Notification.Position.BOTTOM_END);
            return;
        }
        ConfirmDialog d = new ConfirmDialog();
        d.setHeader("Delete tags");
        d.setText("Удалить ВСЕ теги (" + count + ") сервера '" + c.getName() + "'? Отменить будет нельзя.");
        d.setConfirmText("Delete " + count);
        d.setConfirmButtonTheme("error primary");
        d.addConfirmListener(e -> {
            int n = tagService.deleteByConnection(c.getId());   // одна транзакция + одно событие
            refreshDetail();
            refreshMaster();
            Notification.show("Deleted tags: " + n, 2500, Notification.Position.BOTTOM_END);
        });
        d.open();
    }


    /**
     * Удаление ВСЕХ серверов (теги и привязки каскадом внутри delete — Fix 3).
     * ФИКС битого мержа: тело удаляло selectedServer (один, с NPE без выделения).
     */
    private void confirmDeleteAllServers() {
        var all = connectionService.findAll();
        if (all.isEmpty()) return;
        ConfirmDialog d = new ConfirmDialog();
        d.setHeader("Delete ALL servers");
        d.setText("Удалить ВСЕ подключения (" + all.size() + ")? Их теги и привязки учёток будут удалены.");
        d.setConfirmText("Delete " + all.size() + " servers");
        d.setConfirmButtonTheme("error primary");
        d.addConfirmListener(e -> {
            int removed = 0;
            for (OpcDaConnection c : all) {
                try {
                    connectionService.delete(c.getId());
                    removed++;
                } catch (Exception ex) {
                    Notification.show("Не удалось удалить '" + c.getName() + "': " + ex.getMessage(),
                            5000, Notification.Position.MIDDLE);
                }
            }
            refreshMaster();
            refreshDetail();
            Notification.show("Deleted servers: " + removed, 2500, Notification.Position.BOTTOM_END);
        });
        d.open();
    }
    /**
     * A-п.1: копия на том же сервере + СРАЗУ открыть диалог правки копии.
     */
    private void copyTagAction(Tag source) {
        try {
            Tag copy = tagService.copyTag(source.getId());
            refreshDetail();
            refreshMaster();
            Notification.show("Копия создана: " + copy.getName(), 2000,
                    Notification.Position.BOTTOM_END);
            editTag(copy.getId());          // подкорректировать сразу
        } catch (Exception e) {
            Notification.show("Ошибка копирования: " + e.getMessage(), 4000,
                    Notification.Position.MIDDLE);
        }
    }

    /**
     * Диалог копирования: Confirm с третьей веткой — Cancel закрывает без действий.
     */
    private void copyServerDialog(OpcDaConnection source) {
        ConfirmDialog dialog = new ConfirmDialog();
        dialog.setHeader("Копировать сервер");
        dialog.setText("Создать копию '" + source.getName() + "'? Копия будет выключена.");
        dialog.setConfirmText("С тегами");
        dialog.setRejectText("Только подключение");   // reject = второе действие
        dialog.setCancelText("Отмена");
        dialog.setCancelable(true);
        dialog.setRejectable(true);
        dialog.addConfirmListener(e -> doCopyServer(source, true));
        dialog.addRejectListener(e -> doCopyServer(source, false));
        dialog.open();
    }

    /**
     * T-32: копирование НЕ блокирует UI — транзакция БД уходит в фоновый VT
     * (OpcDaExecutorService), результат — через ui.access. DCOM-подключения
     * копии нет (enabled=false), lifecycle не задействован.
     */
    private void doCopyServer(OpcDaConnection source, boolean withTags) {
        Notification.show("Копирование запущено…", 2000, Notification.Position.BOTTOM_END);
        executor.submitBackground(source.getId(), "copy-server", () ->
                        connectionService.copyServer(source.getId(), withTags))
                .whenComplete((copy, ex) -> getUI()
                        .ifPresent(ui -> ui.access(() -> {
                            if (ex != null) {
                                Notification.show("Ошибка копирования: " + ex.getMessage(), 5000, Notification.Position.MIDDLE);
                            } else {
                                refreshMaster();
                                refreshDetail();
                                Notification.show("Сервер скопирован" + (withTags ? " с тегами" : "") + ": " + copy.getName(), 3000, Notification.Position.BOTTOM_END);
                            }
                        })));
    }

    private void confirmDeleteServer(OpcDaConnection connection) {
        ConfirmDialog dialog = new ConfirmDialog();
        dialog.setHeader("Delete server");
        dialog.setText("Удалить '" + connection.getName() + "'? Привязка учётки и теги будут удалены.");
        dialog.setConfirmText("Delete");
        dialog.setConfirmButtonTheme("error primary");
        dialog.addConfirmListener(e -> {
            connectionService.delete(connection.getId());   // запись сразу, disconnect в фоне
            refreshMaster();
            refreshDetail();
            Notification.show("Server deleted", 2000, Notification.Position.BOTTOM_END);
        });
        dialog.open();
    }

    /**
     * Этап 5 (T-06/T-07): импорт подключений из CSV.
     */
    private void openServerImportDialog() {
        new ConnectionCsvImportDialog(csvConnectionService, this::refreshMaster).open();
    }

    /**
     * Этап 6: импорт тегов из CSV — уводим на страницу Import/Export
     * (там уже работает теговый импорт; предвыбор сервера в CSV-файле).
     */
    private void openTagImportForServer(OpcDaConnection c) {
        Notification.show("Импорт тегов: используйте вкладку Import/Export "
                + "(connectionName = '" + c.getName() + "')", 4000, Notification.Position.MIDDLE);
        getUI().ifPresent(ui -> ui.navigate(ImportExportView.class));
    }

    /**
     * Этап 6 (T-13): автоимпорт тегов выбранного сервера.
     */
    private void openAutoImportDialog(OpcDaConnection c) {
        new AutoImportDialog(connectionManager, executor, tagService, c,
                () -> {
                    refreshDetail();
                    refreshMaster();
                }).open();
    }

    /**
     * Этап 6 (T-14): поиск тегов; предвыбор — выделенный в master сервер.
     */
    private void openTagSearchDialog() {
        new TagSearchDialog(connectionService, connectionManager, executor, tagService,
                selectedServer,
                () -> {
                    refreshDetail();
                    refreshMaster();
                }).open();
    }

    private void setAllVisibleTags(boolean enabled) {
        List<Long> ids = visibleTags().stream().map(Tag::getId).toList();
        if (ids.isEmpty()) return;
        int n = tagService.setEnabledMany(ids, enabled);
        Notification.show((enabled ? "Enabled" : "Disabled") + " tags: " + n, 2000, Notification.Position.BOTTOM_END);
        refreshDetail();
        refreshMaster();
    }

    private void buildMasterGrid() {
        masterGrid.setSizeFull();
        masterGrid.setSelectionMode(Grid.SelectionMode.SINGLE);

        masterGrid.addColumn(OpcDaConnection::getName)
                .setHeader("Name").setFlexGrow(2).setSortable(true).setResizable(true);
        masterGrid.addColumn(OpcDaConnection::getHost)
                .setHeader("Host").setFlexGrow(1).setResizable(true);
        masterGrid.addColumn(OpcDaConnection::getProgIdOrClsid)
                .setHeader("ProgID / CLSID").setFlexGrow(1).setResizable(true);
        masterGrid.addComponentColumn(this::statusBadge)
                .setHeader("Status").setFlexGrow(1);
        masterGrid.addComponentColumn(this::tagCountBadge)
                .setHeader("Tags Good/Total").setFlexGrow(1);
        masterGrid.addComponentColumn(this::serverActions)
                .setHeader("Actions").setFlexGrow(0).setWidth("170px");

        masterGrid.setPartNameGenerator(this::masterRowClass);

        masterGrid.addSelectionListener(e -> e.getFirstSelectedItem()
                        .ifPresentOrElse(this::selectServer, this::clearServerSelection));
        masterProvider = new ListDataProvider<>(new java.util.ArrayList<>());
        masterGrid.setDataProvider(masterProvider);
    }

    /**
     * Трёхцветная индикация строки мастера (Этап 3):
     * зелёный (умолчание) — CONNECTED;
     * жёлтый  — CONNECTING/RECONNECTING;
     * красный — DISCONNECTED/FAILED и выключенный сервер (И-03: DISABLED
     * в enum нет — «отключено» различаем по enabled=false).
     * Вызывается Grid'ом на каждом refreshAll() — poll (1 c) перекрашивает
     * автоматически, broadcaster-событие — мгновенно.
     */
    private String masterRowClass(OpcDaConnection conn) {
        if (!Boolean.TRUE.equals(conn.getEnabled())) return "row-error";
        return switch (connectionService.getStatus(conn.getId())) {
            case CONNECTED -> null;                                   // зелёный
            case CONNECTING, RECONNECTING -> "row-warning";           // жёлтый
            case DISCONNECTED, FAILED -> "row-error";                 // красный
        };
    }

    /**
     * Part-имя строки detail-таблицы: красная — Bad, жёлтая — Uncertain.
     * null = без подсветки.
     */
    private String detailRowClass(Tag tag) {
        String q = qualityOf(tag);
        if (q.startsWith("Bad")) {
            return "row-error";
        }
        if (q.startsWith("Uncertain")) {
            return "row-warning";
        }
        return null;
    }

    private void buildDetailGrid() {
        detailGrid.setSizeFull();
        detailGrid.addColumn(Tag::getName)
                .setHeader("Tag").setFlexGrow(2).setSortable(true).setResizable(true);
        detailGrid.addColumn(this::connectionNameOf)
                .setHeader("Server").setFlexGrow(1).setResizable(true);
        detailGrid.addColumn(Tag::getSourceItemId)
                .setHeader("ItemID").setFlexGrow(2).setResizable(true);
        detailGrid.addColumn(tag -> tag.getDataType() != null ? tag.getDataType().name() : "—")
                .setHeader("Type").setFlexGrow(1).setResizable(true);
        detailGrid.addComponentColumn(this::tagValueSpan).setHeader("Value").setFlexGrow(1);
        detailGrid.addComponentColumn(this::qualityBadge).setHeader("Quality").setFlexGrow(1);

        detailGrid.setPartNameGenerator(this::detailRowClass);
        detailGrid.setSelectionMode(Grid.SelectionMode.SINGLE);

        // п.3: контекстное меню — полный набор с разделителями
        GridContextMenu<Tag> menu = detailGrid.addContextMenu();
        menu.addItem("Edit", e -> e.getItem().ifPresent(t -> editTag(t.getId())));
        menu.addItem("Delete", e -> e.getItem().ifPresent(this::confirmDeleteTag));
        menu.addItem("Copy tag…",
                e -> e.getItem().ifPresent(this::copyTagAction));
        menu.addComponent(new com.vaadin.flow.component.html.Hr());
        menu.addItem("Enable tag", e -> e.getItem().ifPresent(t -> toggleTag(t, true)));
        menu.addItem("Disable tag", e -> e.getItem().ifPresent(t -> toggleTag(t, false)));

        // ФИКС 3: МУТИРУЕМАЯ стартовая коллекция — refreshDetail() меняет её на месте
        detailProvider = new ListDataProvider<>(new ArrayList<>());
        detailGrid.setDataProvider(detailProvider);
    }

    /**
     * Правка по id — из БД, не устаревший detached из Grid (@Version).
     */
    private void editTag(Long tagId) {
        tagService.findById(tagId).ifPresentOrElse(tagDialog::edit,
                () -> Notification.show("Tag not found", 2000, Notification.Position.MIDDLE));
    }

    private void toggleTag(Tag tag, boolean enabled) {
        tagService.setEnabled(tag.getId(), enabled);
        refreshDetail();
        refreshMaster();
    }

    private void confirmDeleteTag(Tag tag) {
        com.vaadin.flow.component.confirmdialog.ConfirmDialog d = new com.vaadin.flow.component.confirmdialog.ConfirmDialog();
        d.setHeader("Delete Tag");
        d.setText("Удалить '" + tag.getName() + "'?");
        d.setConfirmText("Delete");
        d.setConfirmButtonTheme("error primary");
        d.addConfirmListener(e -> {
            tagService.delete(tag.getId());
            refreshDetail();
            refreshMaster();
            Notification.show("Tag deleted", 2000, Notification.Position.BOTTOM_END);
        });
        d.open();
    }
    // ---------------- Selection ----------------

    private void selectServer(OpcDaConnection conn) {
        selectedServer = conn;
        refreshDetail();
    }

    private void clearServerSelection() {
        selectedServer = null;
        refreshDetail();
    }

    private void refreshDetail() {
        // ФИКС 3: мутируем коллекцию провайдера (как в мастере, П.1.1):
        // порядок стабилен, ВЫДЕЛЕНИЕ не сбрасывается — кнопки тулбара,
        // действующие на selected, продолжают работать после enable/disable.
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
            tags = tags.stream()
                    .filter(t -> t.getConnection() != null
                            && selectedServer.getId().equals(t.getConnection().getId()))
                    .toList();
        }
        // Дефолтный порядок = id = порядок вставки (PostgreSQL без ORDER BY порядок не гарантирует)
        return tags.stream()
                .sorted(java.util.Comparator.comparing(
                        Tag::getId, java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder())))
                .collect(Collectors.toList());
    }

    private List<Tag> visibleTags() {
        String f = tagFilter.getValue() == null ? "" : tagFilter.getValue().toLowerCase();
        boolean onlyGood = onlyGoodTags.getValue();
        return currentTags().stream()
                .filter(t -> f.isEmpty()
                        || contains(t.getName(), f)
                        || contains(t.getSourceItemId(), f))
                .filter(t -> !onlyGood || qualityOf(t).startsWith("Good"))
                .collect(Collectors.toList());   // порядок уже стабилизирован в currentTags
    }

    private String connectionNameOf(Tag tag) {
        return tag.getConnection() != null ? tag.getConnection().getName() : "—";
    }

    // ---------------- Refresh ----------------

    private void refreshMaster() {
        refreshTagSnapshot();
        List<OpcDaConnection> all = connectionService.findAll();
        boolean onlyActive = onlyActiveServers.getValue();
        String f = serverFilter.getValue() == null ? "" : serverFilter.getValue().toLowerCase();

        List<OpcDaConnection> filtered = all.stream()
                .filter(c -> !onlyActive || Boolean.TRUE.equals(c.getEnabled()))
                .filter(c -> f.isEmpty() || contains(c.getName(), f)
                        || contains(c.getHost(), f) || contains(c.getProgIdOrClsid(), f))
                // ФИКС 3: стабильный дефолт — id (порядок вставки); после Edit строка не «уезжает»
                .sorted(java.util.Comparator.comparing(OpcDaConnection::getId))
                .toList();

        // П.1.1 КЛЮЧ: мутируем коллекцию провайдера, а не подменяем провайдер —
        // setDataProvider() сбрасывает выделение, refreshAll() — сохраняет.
        masterProvider.getItems().clear();
        masterProvider.getItems().addAll(filtered);
        masterProvider.refreshAll();

        if (selectedServer != null && filtered.stream().noneMatch(c -> c.getId().equals(selectedServer.getId()))) {
            masterGrid.deselectAll();
        }
    }


    private static boolean contains(String s, String lower) {
        return s != null && s.toLowerCase().contains(lower);
    }

    // ---------------- Badges / colors ----------------

    private String qualityOf(Tag tag) {
        return tagRegistry.getTagValue(tag.getId()).map(TagRegistry.TagValue::getQuality).orElse("Bad_NotRegistered");
    }

    private Span statusBadge(OpcDaConnection conn) {
        boolean enabled = Boolean.TRUE.equals(conn.getEnabled());
        ConnectionState st = connectionService.getStatus(conn.getId());
        String text = !enabled ? "DISABLED" : st == ConnectionState.CONNECTED ? "CONNECTED" : st.name();
        Span s = new Span(text);
        s.addClassNames(LumoUtility.Padding.Horizontal.SMALL, LumoUtility.FontSize.XSMALL, LumoUtility.FontWeight.BOLD, LumoUtility.BorderRadius.MEDIUM);
        String color = !enabled || st != ConnectionState.CONNECTED ? "var(--lumo-error-color)" : "var(--lumo-success-color)";
        s.getStyle().set("color", color);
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
        if (tv != null && tv.getTimestamp() != null) {
            span.getElement().setProperty("title", "Updated: " + TS_FMT.format(tv.getTimestamp().atZone(ZoneId.systemDefault())));
        }
    }

    private String colorForQuality(String q) {
        if (q.startsWith("Good")) return "var(--lumo-success-color)";
        if (q.startsWith("Uncertain")) return "var(--lumo-warning-color)";
        return "var(--lumo-error-color)";
    }

    private Span qualityBadge(Tag tag) {
        String q = qualityOf(tag);
        Span s = new Span(q);
        s.addClassNames(LumoUtility.Padding.Horizontal.SMALL, LumoUtility.FontSize.XSMALL, LumoUtility.FontWeight.BOLD, LumoUtility.BorderRadius.MEDIUM);
        s.getStyle().set("color", colorForQuality(q));
        return s;
    }

    // ---------------- Actions ----------------

    private HorizontalLayout serverActions(OpcDaConnection conn) {
        boolean enabled = Boolean.TRUE.equals(conn.getEnabled());

        Button toggle = new Button(enabled ? "Disable" : "Enable");
        toggle.addThemeVariants(ButtonVariant.LUMO_SMALL, enabled ? ButtonVariant.LUMO_ERROR : ButtonVariant.LUMO_SUCCESS);
        toggle.addClickListener(e -> {
            connectionService.setEnabled(conn.getId(), !enabled);
            refreshMaster();
        });

        Button edit = new Button(new Icon(VaadinIcon.EDIT));
        edit.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        edit.addClickListener(e -> connectionsDialog.edit(connectionService.findById(conn.getId()).orElse(null)));

        Button reconnect = new Button(new Icon(VaadinIcon.REFRESH));
        reconnect.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        reconnect.addClickListener(e -> {
            connectionService.reconnect(conn.getId());
            refreshMaster();
        });

        HorizontalLayout h = new HorizontalLayout(toggle, edit, reconnect);
        h.setSpacing(false);
        h.setJustifyContentMode(FlexComponent.JustifyContentMode.CENTER);
        return h;
    }

//    private HorizontalLayout tagActions(Tag tag) {
//        boolean enabled = Boolean.TRUE.equals(tag.getEnabled());
//
//        Button toggle = new Button(enabled ? "Disable" : "Enable");
//        toggle.addThemeVariants(ButtonVariant.LUMO_SMALL, enabled ? ButtonVariant.LUMO_ERROR : ButtonVariant.LUMO_SUCCESS);
//        toggle.addClickListener(e -> {
//            tagService.setEnabled(tag.getId(), !enabled);
//            refreshDetail();
//            refreshMaster(); // счётчик тегов тоже меняется
//        });
//
//        Button edit = new Button(new Icon(VaadinIcon.EDIT));
//        edit.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
//        edit.addClickListener(e -> tagService.findById(tag.getId()).ifPresentOrElse(tagDialog::edit, () -> Notification.show("Tag not found", 2000, Notification.Position.MIDDLE)));
//
//        HorizontalLayout h = new HorizontalLayout(toggle, edit);
//        h.setSpacing(false);
//        h.setJustifyContentMode(FlexComponent.JustifyContentMode.CENTER);
//        return h;
//    }

    // ---------------- Quality signature (для умного refresh) ----------------

    /**
     * Сумма хэшей (tagId + quality) — меняется при любом изменении качества видимых тегов.
     */
    private int qualitySignature() {
        return currentTags().stream().mapToInt(t -> Objects.hash(t.getId(), qualityOf(t))).reduce(0, Integer::sum);
    }

    // ---------------- Live updates ----------------

    @Override
    protected void onAttach(AttachEvent event) {
        super.onAttach(event);
        UI ui = event.getUI();
        UiPollRegistry.acquire(ui, 1000);

        // S-6: событие конфигурации -> только флаг (перезагрузку делает poll-тик)
        tagConfigUnsubscribe = tagConfigBroadcaster.subscribe(ev -> snapshotDirty = true);

        pollRegistration = ui.addPollListener(e -> {
            // 0. S-6: конфигурация менялась -> ОДНА перезагрузка снапшота не чаще 1/с
            if (snapshotDirty) {
                snapshotDirty = false;
                refreshDetail();
                refreshMaster();
                return;
            }
            // 1. Значения — из TagRegistry (память), без БД
            tagValueSpans.keySet().forEach(this::applyValue);
            // 2. Quality-бейджи/подсветка — только при изменении сигнатуры
            int sig = qualitySignature();
            if (sig != lastQualitySignature) {
                lastQualitySignature = sig;
                detailGrid.getDataProvider().refreshAll();
            }
            // 3. Статусы серверов (мастер, 15 строк) — пересчёт partNameGenerator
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
}