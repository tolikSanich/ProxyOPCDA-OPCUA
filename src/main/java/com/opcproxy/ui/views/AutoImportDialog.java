package com.opcproxy.ui.views;

import com.opcproxy.opcda.*;
import com.opcproxy.opcda.async.OpcDaExecutorService;
import com.opcproxy.persistence.entity.HierarchyNode;
import com.opcproxy.persistence.entity.OpcDaConnection;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.enums.DataType;
import com.opcproxy.persistence.enums.SourceType;
import com.opcproxy.tags.TagAttributesConfig;
import com.opcproxy.ui.services.TagService;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.progressbar.ProgressBar;
import com.vaadin.flow.component.radiobutton.RadioButtonGroup;
import com.vaadin.flow.component.splitlayout.SplitLayout;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.component.treegrid.TreeGrid;
import com.vaadin.flow.data.provider.ListDataProvider;
import com.vaadin.flow.data.provider.hierarchy.TreeData;
import com.vaadin.flow.data.provider.hierarchy.TreeDataProvider;
import com.vaadin.flow.data.value.ValueChangeMode;
import lombok.extern.slf4j.Slf4j;

import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Автоимпорт тегов из OPC DA-сервера (ТЗ 5.0 §5.3).
 * Классический двухпанельный интерфейс:
 * слева TreeGrid с папками, справа Grid с тегами выбранной папки.
 */
@Slf4j
public class AutoImportDialog extends Dialog {

    private static final int BATCH = 100;        // батчи сохранения (Q-18)
    private static final int TYPE_BATCH = 500;   // чанки пакетного чтения типов (S-7)
    private final HierarchyNode bindNode;
    private final OpcDaConnectionManager connectionManager;
    private final OpcDaExecutorService executor;
    private final TagService tagService;
    private final OpcDaConnection connection;
    private final Runnable onDone;

    // UI Components
    private final TreeGrid<BrowseNodeDto> folderTree = new TreeGrid<>();
    private final Grid<BrowseNodeDto> tagGrid = new Grid<>();
    private final TextField searchField = new TextField();
    private final Span selectionInfo = new Span("Выбрано: 0");

    private final ProgressBar progressBar = new ProgressBar();
    private final Span progressLabel = new Span();
    private final Span statusLine = new Span();
    private final Button retryButton = new Button("Повторить", VaadinIcon.REFRESH.create());
    private final Button importButton = new Button("Импортировать 0 тегов");
    private final Button cancelButton = new Button("Отмена");
    private final RadioButtonGroup<String> mode = new RadioButtonGroup<>();

    // Data
    private final List<BrowseNodeDto> flatLeaves = new ArrayList<>();
    private TreeData<BrowseNodeDto> treeData;
    private ListDataProvider<BrowseNodeDto> gridDataProvider;

    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private volatile boolean timerRunning = false;

    public AutoImportDialog(OpcDaConnectionManager connectionManager,
                            OpcDaExecutorService executor,
                            TagService tagService,
                            OpcDaConnection connection,
                            Runnable onDone) {
        this(connectionManager, executor, tagService, connection, onDone, null);
    }

    public AutoImportDialog(OpcDaConnectionManager connectionManager,
                            OpcDaExecutorService executor,
                            TagService tagService,
                            OpcDaConnection connection,
                            Runnable onDone,
                            HierarchyNode bindNode) {
        this.connectionManager = connectionManager;
        this.executor = executor;
        this.tagService = tagService;
        this.connection = connection;
        this.onDone = onDone;
        this.bindNode = bindNode;
        setHeaderTitle("Выбор тегов: " + connection.getName()
                + (bindNode != null ? " → " + bindNode.getName() : ""));
        setWidth("1100px");
        setHeight("800px");
        setCloseOnOutsideClick(false);
        buildContent();
        startBrowse();
    }

    private void buildContent() {
        // ---- ЛЕВАЯ ПАНЕЛЬ (Дерево папок на TreeGrid) ----
        folderTree.setSizeFull();
        folderTree.addHierarchyColumn(BrowseNodeDto::name).setHeader("Папки").setAutoWidth(true).setResizable(true);

        folderTree.asSingleSelect().addValueChangeListener(e -> {
            if (searchField.isEmpty()) {
                showTagsForNode(e.getValue());
            }
        });

        // ---- ПРАВАЯ ПАНЕЛЬ (Таблица тегов) ----
        tagGrid.setSizeFull();
        tagGrid.setSelectionMode(Grid.SelectionMode.MULTI);
        tagGrid.addColumn(BrowseNodeDto::name).setHeader("Имя").setAutoWidth(true).setResizable(true);
        tagGrid.addColumn(BrowseNodeDto::itemId).setHeader("ItemID").setAutoWidth(true).setResizable(true);

        tagGrid.asMultiSelect().addSelectionListener(e -> updateImportButton());

        // ---- ПОИСК ----
        searchField.setPlaceholder("Быстрый поиск по всем тегам...");
        searchField.setPrefixComponent(VaadinIcon.SEARCH.create());
        searchField.setClearButtonVisible(true);
        searchField.setValueChangeMode(ValueChangeMode.LAZY);
        searchField.addValueChangeListener(e -> applyFilter(e.getValue()));

        SplitLayout split = new SplitLayout(folderTree, tagGrid);
        split.setSplitterPosition(35);
        split.setSizeFull();
        split.setHeight("550px");

        // ---- ТУЛБАР И КНОПКИ ----
        Button selectAllBtn = new Button("Выбрать все", e -> {
            if (gridDataProvider != null) {
                tagGrid.asMultiSelect().select(gridDataProvider.getItems());
            }
            updateImportButton();
        });
        selectAllBtn.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);

        Button clearBtn = new Button("Снять выделение", e -> {
            tagGrid.deselectAll();
            updateImportButton();
        });
        clearBtn.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);

        mode.setItems("Всё или ничего", "Пропускать ошибочные");
        mode.setValue("Всё или ничего");

        HorizontalLayout tools = new HorizontalLayout(searchField, selectAllBtn, clearBtn, new Span(), mode, selectionInfo);
        tools.setWidthFull();
        tools.setAlignItems(FlexComponent.Alignment.CENTER);
        tools.expand(searchField);
        tools.setFlexGrow(1, searchField);

        importButton.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        importButton.setEnabled(false);
        importButton.addClickListener(e -> doImport());

        cancelButton.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        cancelButton.addClickListener(e -> {
            cancelled.set(true);
            stopTimer();
            close();
        });

        retryButton.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        retryButton.setVisible(false);
        retryButton.addClickListener(e -> startBrowse());

        statusLine.getStyle().set("color", "var(--lumo-error-color)");
        statusLine.setVisible(false);
        progressBar.setVisible(false);
        progressBar.setIndeterminate(true);
        progressLabel.setVisible(false);

        HorizontalLayout actions = new HorizontalLayout(cancelButton, importButton);
        actions.setWidthFull();
        actions.setJustifyContentMode(FlexComponent.JustifyContentMode.END);

        VerticalLayout layout = new VerticalLayout(
                statusLine, retryButton, tools, split, progressBar, progressLabel, actions);
        layout.setPadding(false);
        layout.setSpacing(true);
        layout.setSizeFull();
        layout.expand(split);
        add(layout);
    }

    private void updateImportButton() {
        int selected = tagGrid.getSelectedItems().size();
        if (selected > 0) {
            selectionInfo.setText("Выбрано: " + selected);
            importButton.setText("Импортировать " + selected + " тегов");
            importButton.setEnabled(true);
        } else if (gridDataProvider != null && !gridDataProvider.getItems().isEmpty()) {
            int total = gridDataProvider.getItems().size();
            selectionInfo.setText("Будет импортировано всё: " + total);
            importButton.setText("Импортировать " + total + " тегов");
            importButton.setEnabled(true);
        } else {
            selectionInfo.setText("Выбрано: 0");
            importButton.setText("Импортировать 0 тегов");
            importButton.setEnabled(false);
        }
    }

    private void startBrowse() {
        statusLine.setVisible(false);
        retryButton.setVisible(false);

        ConnectionState st = connectionManager.getReportedState(connection.getId());
        if (st != ConnectionState.CONNECTED) {
            showStatus(String.format("Сервер '%s' не готов (статус: %s). Подождите и нажмите «Повторить».", connection.getName(), st));
            return;
        }

        folderTree.setEnabled(false);
        tagGrid.setEnabled(false);
        progressBar.setVisible(true);
        progressLabel.setVisible(true);
        startTimer("Браузинг пространства имён…");

        try {
            connectionManager.invalidateBrowseCache(connection.getId());
            connectionManager.browseAsync(connection.getId())
                    .whenComplete((roots, ex) ->
                            getUI().ifPresent(ui -> ui.access(() -> onBrowseDone(roots, ex))));
        } catch (IllegalStateException e) {
            onBrowseDone(null, e);
        }
    }

    private void onBrowseDone(List<BrowseNodeDto> roots, Throwable ex) {
        stopTimer();
        progressBar.setVisible(false);
        progressLabel.setVisible(false);
        folderTree.setEnabled(true);
        tagGrid.setEnabled(true);

        if (ex != null || cancelled.get()) {
            if (ex != null) showStatus("Ошибка: " + ex.getMessage());
            return;
        }

        // Строим данные для TreeGrid
        treeData = new TreeData<>();
        flatLeaves.clear();
        buildTreeData(roots);

        // Настраиваем TreeGrid
        folderTree.setDataProvider(new TreeDataProvider<>(treeData));

        // Автоматически раскрываем все корневые ветки
        List<BrowseNodeDto> rootBranches = roots.stream().filter(BrowseNodeDto::isBranch).toList();
        if (!rootBranches.isEmpty()) {
            rootBranches.forEach(folderTree::expand);
            folderTree.select(rootBranches.get(0));
            showTagsForNode(rootBranches.get(0));
        } else if (!flatLeaves.isEmpty()) {
            // Плоский namespace (MatrikonOPC и др.) — нет папок, показываем все теги напрямую
            gridDataProvider = new ListDataProvider<>(flatLeaves);
            tagGrid.setDataProvider(gridDataProvider);
            updateImportButton();
        }
    }

    private void buildTreeData(List<BrowseNodeDto> nodes) {
        for (BrowseNodeDto node : nodes) {
            if (node.isBranch()) {
                treeData.addRootItems(node);
                addBranchChildren(node);
            } else if (node.itemId() != null) {
                flatLeaves.add(node);
            }
        }
    }

    private void addBranchChildren(BrowseNodeDto parent) {
        if (parent.children() == null || parent.children().isEmpty()) return;
        for (BrowseNodeDto child : parent.children()) {
            if (child.isBranch()) {
                treeData.addItems(parent, child);
                addBranchChildren(child);
            } else if (child.itemId() != null) {
                flatLeaves.add(child);
            }
        }
    }

    /** Получить ВСЕ листья выбранной ветки (включая подпапки). */
    private List<BrowseNodeDto> getAllLeaves(BrowseNodeDto node) {
        List<BrowseNodeDto> result = new ArrayList<>();
        if (node == null) return result;
        collectLeaves(node, result);
        return result;
    }

    private void collectLeaves(BrowseNodeDto node, List<BrowseNodeDto> out) {
        if (!node.isBranch() && node.itemId() != null) {
            out.add(node);
        } else if (node.children() != null) {
            for (BrowseNodeDto c : node.children()) {
                collectLeaves(c, out);
            }
        }
    }

    private void showTagsForNode(BrowseNodeDto node) {
        if (node == null) {
            tagGrid.setItems(List.of());
            updateImportButton();
            return;
        }

        List<BrowseNodeDto> leaves = getAllLeaves(node);
        if (leaves.isEmpty() && !node.isBranch() && node.itemId() != null) {
            leaves = List.of(node);
        }

        gridDataProvider = new ListDataProvider<>(leaves);
        tagGrid.setDataProvider(gridDataProvider);
        tagGrid.deselectAll();
        updateImportButton();
    }

    private void applyFilter(String text) {
        if (text == null || text.isBlank()) {
            BrowseNodeDto selected = folderTree.asSingleSelect().getValue();
            showTagsForNode(selected);
            return;
        }

        String lower = text.toLowerCase().trim();
        List<BrowseNodeDto> matched = new ArrayList<>();
        for (BrowseNodeDto leaf : flatLeaves) {
            if (leaf.name().toLowerCase().contains(lower) ||
                    (leaf.itemId() != null && leaf.itemId().toLowerCase().contains(lower))) {
                matched.add(leaf);
            }
        }
        gridDataProvider = new ListDataProvider<>(matched);
        tagGrid.setDataProvider(gridDataProvider);
        tagGrid.deselectAll();
        updateImportButton();
    }

    private void showStatus(String text) {
        statusLine.setText(text);
        statusLine.setVisible(true);
        retryButton.setVisible(true);
        folderTree.setEnabled(true);
        tagGrid.setEnabled(true);
    }
    // ------------------------------------------------------------------
    // Импорт
    // ------------------------------------------------------------------
    /** Результат импорта: создано / обновлено / уже было. */
    private record ImportOutcome(int created, int updated, int skipped, List<String> errors) {}

    private void doImport() {
        Collection<BrowseNodeDto> toImport = tagGrid.getSelectedItems();
        if (toImport.isEmpty()) {
            if (gridDataProvider != null) {
                toImport = gridDataProvider.getItems();
            }
        }
        if (toImport.isEmpty()) return;
        List<BrowseNodeDto> finalList = new ArrayList<>(toImport);
        boolean atomic = "Всё или ничего".equals(mode.getValue());
        importButton.setEnabled(false);
        folderTree.setEnabled(false);
        tagGrid.setEnabled(false);
        cancelButton.setEnabled(!atomic);
        progressBar.setVisible(true);
        progressBar.setIndeterminate(false);
        progressBar.setValue(0);
        progressLabel.setVisible(true);
        progressLabel.setText("Анализ типов 0/" + finalList.size());

        // Дедупликация по (подключение, ItemID), а не по имени: повторный
        // автоимпорт того же item обновляет существующий тег, а не плодит _1/_2.
        Map<String, Tag> byItem = new HashMap<>();
        Set<String> used = new HashSet<>();
        for (Tag ex : tagService.findAll()) {
            used.add(ex.getName());
            if (ex.getConnection() != null
                    && Objects.equals(connection.getId(), ex.getConnection().getId())
                    && ex.getSourceItemId() != null) {
                byItem.putIfAbsent(ex.getSourceItemId().toLowerCase(Locale.ROOT), ex);
            }
        }

        executor.submitBackground(connection.getId(), "auto-import", () -> {
            OpcDaClient client = connectionManager.getClient(connection.getId()).orElse(null);
            Map<String, Object> samples = (client != null && client.isConnected())
                    ? readTypeSamples(client, finalList) : Map.of();
            Map<String, ItemMetadata> metadata = (client != null && client.isConnected())
                    ? readItemMetadata(client, finalList) : Map.of();

            List<Tag> toSave = new ArrayList<>(finalList.size());
            int created = 0, updated = 0, skipped = 0, descApplied = 0;

            for (BrowseNodeDto node : finalList) {
                if (cancelled.get()) {
                    return new ImportOutcome(-1, 0, 0, List.of());
                }
                String key = node.itemId() == null ? "" : node.itemId().toLowerCase(Locale.ROOT);
                Tag existing = byItem.get(key);
                ItemMetadata meta = metadata.getOrDefault(node.itemId(), ItemMetadata.EMPTY);

                if (existing != null) {
                    // Существующий тег: дозаполняем ТОЛЬКО пустое Description.
                    // Имя, уставки, MQTT, enabled — пользовательские, не трогаем.
                    boolean blankDesc = existing.getDescription() == null
                            || existing.getDescription().isBlank();
                    if (meta.hasDescription() && blankDesc) {
                        existing.setDescription(meta.description());
                        toSave.add(existing);
                        updated++;
                        descApplied++;
                    } else {
                        skipped++;
                    }
                    continue;
                }

                Tag t = new Tag();
                t.setName(uniqueName(leafName(node), used));
                t.setConnection(connection);
                t.setSourceItemId(node.itemId());
                t.setSourceType(SourceType.DA);
                if (bindNode != null) {
                    t.setHierarchyNode(bindNode);
                }
                Object sample = samples.get(node.itemId());
                DataType canonical = meta.canonicalVariantType() != null
                        ? mapVariantType(meta.canonicalVariantType()) : null;
                DataType live = mapDataType(sample);
                DataType dt;
                if (canonical != null && (live == null || DaTypeMapper.compatible(canonical, sample))) {
                    dt = canonical;
                } else if (live != null) {
                    dt = live;
                } else {
                    dt = DataType.STRING;
                    log.debug("AutoImport: тип не определён для '{}' (canonical VT={}, sample={}) "
                                    + "→ STRING; уточнится TagTypeAutoCorrector по факту значения",
                            node.itemId(), meta.canonicalVariantType(),
                            sample == null ? "null" : sample.getClass().getSimpleName());
                }
                t.setDataType(dt);
                if (meta.hasDescription()) {
                    t.setDescription(meta.description());
                    descApplied++;
                }
                // D-EU-HINT: EURange — подсказка, но НЕ включает технологические аварии.
                if (meta.hasEURange() && isNumeric(dt)) {
                    TagAttributesConfig cfg = new TagAttributesConfig(
                            meta.highEU(), Boolean.FALSE,
                            meta.lowEU(),  Boolean.FALSE,
                            null, null, null, null, null, null,
                            null, null, null, Boolean.FALSE)
                            .withEuRange(meta.highEU(), meta.lowEU());
                    t.setAttributes(cfg.toJson());
                }
                toSave.add(t);
                byItem.put(key, t);   // защита от дублей внутри самой выборки
                created++;
            }

            log.info("AutoImport '{}': создано={}, обновлено={}, уже было={}, описаний применено={}",
                    connection.getName(), created, updated, skipped, descApplied);

            List<String> errors = new ArrayList<>();
            if (toSave.isEmpty()) {
                return new ImportOutcome(0, 0, skipped, errors);
            }
            if (atomic) {
                tagService.saveAll(toSave);
            } else {
                int done = 0;
                for (int i = 0; i < toSave.size(); i += BATCH) {
                    if (cancelled.get()) {
                        errors.add("Отменено (закоммичено: " + done + ")");
                        break;
                    }
                    List<Tag> batch = toSave.subList(i, Math.min(i + BATCH, toSave.size()));
                    try {
                        tagService.saveAll(batch);
                        done += batch.size();
                    } catch (Exception e) {
                        errors.add("Батч " + (i / BATCH + 1) + ": " + e.getMessage());
                    }
                    int finalDone = done;
                    getUI().ifPresent(ui -> ui.access(() -> {
                        progressBar.setValue((double) finalDone / toSave.size());
                        progressLabel.setText("Импорт " + finalDone + "/" + toSave.size());
                    }));
                }
            }
            return new ImportOutcome(created, updated, skipped, errors);
        }).whenComplete((res, ex) ->
                getUI().ifPresent(ui -> ui.access(() -> {
                    progressBar.setVisible(false);
                    progressLabel.setVisible(false);
                    importButton.setEnabled(true);
                    folderTree.setEnabled(true);
                    tagGrid.setEnabled(true);
                    cancelButton.setEnabled(true);
                    if (ex != null) {
                        Notify.show("Ошибка импорта: " + ex.getMessage());
                        return;
                    }
                    if (res.created() < 0) return;
                    StringBuilder msg = new StringBuilder("Создано: ").append(res.created())
                            .append(", обновлено: ").append(res.updated())
                            .append(", уже было: ").append(res.skipped());
                    if (!res.errors().isEmpty()) {
                        msg.append(", ошибок: ").append(res.errors().size());
                    }
                    Notify.show(msg.toString());
                    res.errors().stream().limit(3).forEach(Notify::show);
                    if (!cancelled.get()) {
                        onDone.run();
                        close();
                    }
                })));
    }
    /** Параллельный readValuesSync — метаданные OPC (description/type/EU). */
    private Map<String, ItemMetadata> readItemMetadata(OpcDaClient client,
                                                       List<BrowseNodeDto> leaves) {
        Map<String, ItemMetadata> out = new HashMap<>();
        try {
            for (int i = 0; i < leaves.size(); i += TYPE_BATCH) {
                if (cancelled.get()) break;
                List<String> chunk = leaves.subList(i, Math.min(i + TYPE_BATCH, leaves.size()))
                        .stream().map(BrowseNodeDto::itemId).toList();
                out.putAll(client.readItemMetadata(chunk));
                int done = Math.min(i + TYPE_BATCH, leaves.size());
                getUI().ifPresent(ui -> ui.access(() ->
                        progressLabel.setText("Metadata " + done + "/" + leaves.size())));
            }
        } catch (Exception e) {
            log.warn("Metadata read failed (fallback: Автоимпорт: itemId): {}", e.getMessage());
        }
        return out;
    }

    /**
     * VT_* (OPC DA) → DataType. Делегирует каноническому мапперу пакета opcda.
     * null = тип не определён/не поддерживается (массив, VT_NULL, dispatch).
     * Прежняя реализация теряла VT_I8/VT_UI8/VT_CY/VT_DECIMAL и подставляла
     * STRING вместо «неизвестно» — именно это ломало типы на стенде.
     */
    private DataType mapVariantType(short vt) {
        return DaTypeMapper.fromVariantType(vt);
    }

    private boolean isNumeric(DataType dt) {
        return switch (dt) {
            case INT16, UINT16, INT32, UINT32, FLOAT, DOUBLE, BYTE, SBYTE -> true;
            default -> false;
        };
    }
    private Map<String, Object> readTypeSamples(OpcDaClient client, List<BrowseNodeDto> leaves) {
        Map<String, Object> out = new HashMap<>();
        try {
            for (int i = 0; i < leaves.size(); i += TYPE_BATCH) {
                if (cancelled.get()) break;
                List<String> chunk = leaves.subList(i, Math.min(i + TYPE_BATCH, leaves.size()))
                        .stream().map(BrowseNodeDto::itemId).toList();
                out.putAll(client.readValuesSync(chunk));
                int done = Math.min(i + TYPE_BATCH, leaves.size());
                getUI().ifPresent(ui -> ui.access(() ->
                        progressLabel.setText("Анализ типов " + done + "/" + leaves.size())));
            }
        } catch (Exception e) {
            log.warn("Batch type-detect failed (fallback: canonical VT_* / STRING): {}", e.getMessage());
        } finally {
            client.clearAdhocReadItems();
        }
        return out;
    }

    /**
     * Класс живого значения → DataType. Fallback, когда canonical недоступен.
     * Добавлены BigDecimal/BigInteger (VT_CY), Long → DOUBLE (VT_I8/UI8),
     * Instant/LocalDateTime/Milo DateTime; массивы → null.
     */
    private DataType mapDataType(Object v) {
        return DaTypeMapper.fromLiveValue(v);
    }

    private String leafName(BrowseNodeDto leaf) {
        String[] parts = leaf.itemId().split("[\\\\/]");
        String base = parts[parts.length - 1].trim();
        return base.isBlank() ? leaf.name() : base;
    }

    private String uniqueName(String base, Set<String> used) {
        String name = base;
        int i = 1;
        while (!used.add(name)) name = base + "_" + i++;
        return name;
    }

    private void startTimer(String base) {
        timerRunning = true;
        Thread.ofVirtual().name("autoimport-timer").start(() -> {
            long t0 = System.currentTimeMillis();
            while (timerRunning && isOpened()) {
                long sec = (System.currentTimeMillis() - t0) / 1000;
                getUI().ifPresent(ui -> ui.access(() -> {
                    if (timerRunning) progressLabel.setText(base + " " + sec + " с");
                }));
                try { Thread.sleep(1000); } catch (InterruptedException e) { return; }
            }
        });
    }

    private void stopTimer() {
        timerRunning = false;
    }

    private static final class Notify {
        static void show(String text) {
            com.vaadin.flow.component.notification.Notification.show(text, 3500,
                    com.vaadin.flow.component.notification.Notification.Position.MIDDLE);
        }
    }
}