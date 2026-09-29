package com.opcproxy.ui.views;

import com.opcproxy.opcda.OpcDaClient;
import com.opcproxy.opcda.OpcDaConnectionManager;
import com.opcproxy.opcda.OpcDaValues;
import com.opcproxy.opcda.async.OpcDaExecutorService;
import com.opcproxy.persistence.entity.OpcDaConnection;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.enums.DataType;
import com.opcproxy.persistence.enums.SourceType;
import com.opcproxy.rest.dto.RestDtos.BrowseNodeDto;
import com.opcproxy.ui.services.TagService;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.progressbar.ProgressBar;
import com.vaadin.flow.component.radiobutton.RadioButtonGroup;
import com.vaadin.flow.component.treegrid.TreeGrid;
import com.vaadin.flow.data.provider.hierarchy.TreeData;
import com.vaadin.flow.data.provider.hierarchy.TreeDataProvider;
import lombok.extern.slf4j.Slf4j;

import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/**
 * Автоимпорт тегов из браузинга OPC DA-сервера (ТЗ 4.2 §4.6 + доработки п.1/п.2).
 *
 *  - TreeGrid MULTI: выбор branch рекурсивно выделяет потомков-листьев;
 *  - п.1: dataType — детект ЖИВЫМ чтением через рабочий клиент (readSync);
 *    описание — полный путь узла (breadcrumb), единственная доступная
 *    «описательная» информация FlatBrowser;
 *  - п.2: кнопка «Отмена»: анализ — немедленно; батчевый импорт — между батчами;
 *    атомарный режим — кнопка блокируется (одна транзакция);
 *  - режимы (Q-10): «Всё или ничего» / «Пропускать ошибочные» (батчи по 100);
 *  - загрузка дерева и импорт — только через OpcDaExecutorService (T-33).
 */
@Slf4j
public class AutoImportDialog extends Dialog {

    private static final int BATCH = 100;

    private final OpcDaConnectionManager connectionManager;
    private final OpcDaExecutorService executor;
    private final TagService tagService;
    private final OpcDaConnection connection;
    private final Runnable onDone;

    private final TreeGrid<BrowseNodeDto> treeGrid = new TreeGrid<>();
    private final ProgressBar progressBar = new ProgressBar();
    private final com.vaadin.flow.component.html.Span progressLabel =
            new com.vaadin.flow.component.html.Span();
    private final Button importButton = new Button("Импортировать 0 тегов");
    private final Button cancelButton = new Button("Отмена");
    private final RadioButtonGroup<String> mode = new RadioButtonGroup<>();

    /** Полный путь узла — идёт в description тега (п.1). */
    private final Map<BrowseNodeDto, String> pathsByNode = new LinkedHashMap<>();

    /** Флаг отмены: анализ/батчи проверяют его между шагами. */
    private final AtomicBoolean cancelled = new AtomicBoolean(false);

    private List<BrowseNodeDto> roots = List.of();

    public AutoImportDialog(OpcDaConnectionManager connectionManager,
                            OpcDaExecutorService executor,
                            TagService tagService,
                            OpcDaConnection connection,
                            Runnable onDone) {
        this.connectionManager = connectionManager;
        this.executor = executor;
        this.tagService = tagService;
        this.connection = connection;
        this.onDone = onDone;

        setHeaderTitle("Автоимпорт тегов: " + connection.getName());
        setWidth("820px");
        setCloseOnOutsideClick(false);

        buildContent();
        loadTreeAsync();
    }

    // ------------------------------------------------------------------
    // UI
    // ------------------------------------------------------------------

    private void buildContent() {
        treeGrid.setSizeFull();
        treeGrid.setHeight("420px");
        treeGrid.setSelectionMode(Grid.SelectionMode.MULTI);
        treeGrid.addColumn(BrowseNodeDto::name).setHeader("Узел").setResizable(true);
        treeGrid.addColumn(n -> n.itemId() != null ? n.itemId() : "—")
                .setHeader("ItemID").setResizable(true);

        // Diff-методы getAddedSelection()/getRemovedSelection() есть ТОЛЬКО у
        // MultiSelectionEvent => подписка через asMultiSelect().addMultiSelectionListener.
        // Терминация: добавляем/снимаем только ЛИСТЬЯ — повторное событие не
        // содержит branch => рекурсии нет.
        treeGrid.asMultiSelect().addSelectionListener(e -> {
            Set<BrowseNodeDto> addLeaves = new LinkedHashSet<>();
            Set<BrowseNodeDto> removeLeaves = new LinkedHashSet<>();
            e.getAddedSelection().stream().filter(BrowseNodeDto::isBranch)
                    .forEach(b -> collectLeaves(b, addLeaves));
            e.getRemovedSelection().stream().filter(BrowseNodeDto::isBranch)
                    .forEach(b -> collectLeaves(b, removeLeaves));
            if (!addLeaves.isEmpty() || !removeLeaves.isEmpty()) {
                treeGrid.asMultiSelect().updateSelection(addLeaves, removeLeaves);
            }
            updateImportButton();
        });

        Button selectAll = new Button("Выбрать все листья");
        selectAll.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        selectAll.addClickListener(e -> {
            Set<BrowseNodeDto> all = new LinkedHashSet<>();
            roots.forEach(r -> collectLeaves(r, all));
            treeGrid.asMultiSelect().updateSelection(all, Set.of());
            updateImportButton();
        });

        Button clearSel = new Button("Снять выделение");
        clearSel.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        clearSel.addClickListener(e -> {
            treeGrid.asMultiSelect().updateSelection(Set.of(),
                    new LinkedHashSet<>(treeGrid.asMultiSelect().getValue()));
            updateImportButton();
        });

        mode.setItems("Всё или ничего", "Пропускать ошибочные");
        mode.setValue("Всё или ничего");                       // Q-10: атомарно по умолчанию

        importButton.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        importButton.setEnabled(false);
        importButton.addClickListener(e -> doImport());

        cancelButton.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        cancelButton.addClickListener(e -> {
            cancelled.set(true);                               // батчи/анализ остановятся
            close();                                           // фоновая задача отбросит результат (getUI-guard)
        });

        progressBar.setVisible(false);
        progressBar.setIndeterminate(true);
        progressLabel.setVisible(false);

        HorizontalLayout toolbar = new HorizontalLayout(selectAll, clearSel, mode);
        toolbar.setAlignItems(FlexComponent.Alignment.END);

        VerticalLayout layout = new VerticalLayout(
                toolbar, treeGrid, progressBar, progressLabel,
                new HorizontalLayout(cancelButton, importButton));
        layout.setPadding(false);
        layout.setSpacing(false);
        layout.expand(treeGrid);
        add(layout);
    }

    private void updateImportButton() {
        int n = (int) treeGrid.asMultiSelect().getValue().stream()
                .filter(n2 -> !n2.isBranch()).count();
        importButton.setText("Импортировать " + n + " тегов");
        importButton.setEnabled(n > 0);
    }

    // ------------------------------------------------------------------
    // Загрузка дерева (фоновый VT — DCOM, не UI-поток)
    // ------------------------------------------------------------------

    private void loadTreeAsync() {
        progressBar.setVisible(true);
        progressLabel.setVisible(true);
        progressLabel.setText("Загрузка пространства имён…");
        treeGrid.setEnabled(false);

        executor.submitBackground(connection.getId(), "browse",
                        () -> {
                            try {
                                return connectionManager.browse(connection.getId());
                            } catch (Exception e) {
                                throw new RuntimeException(e);
                            }
                        })
                .whenComplete((result, ex) -> getUI().ifPresent(ui -> ui.access(() -> {
                    progressBar.setVisible(false);
                    progressLabel.setVisible(false);
                    treeGrid.setEnabled(true);
                    if (ex != null || cancelled.get()) {
                        if (ex != null) {
                            Notification0.show("Ошибка браузинга: " + ex.getMessage());
                        }
                        return;
                    }
                    roots = result;
                    pathsByNode.clear();
                    TreeData<BrowseNodeDto> data = new TreeData<>();
                    roots.forEach(r -> addRecursive(data, r, null));
                    treeGrid.setDataProvider(new TreeDataProvider<>(data));
                    int leaves = roots.stream().mapToInt(r -> {
                        Set<BrowseNodeDto> s = new LinkedHashSet<>();
                        collectLeaves(r, s);
                        return s.size();
                    }).sum();
                    Notification0.show("Загружено листьев: " + leaves + " (кеш 60 c)");
                })));
    }

    /**
     * ЕДИНСТВЕННАЯ версия метода (корневой фикс: дубль удалён).
     * Защита от повторной вставки: TreeData.addItem бросает IllegalArgumentException
     * при повторном добавлении того же элемента — блокируем через contains.
     */
    private void addRecursive(TreeData<BrowseNodeDto> data, BrowseNodeDto node, BrowseNodeDto parent) {
        String path = parent == null ? node.name()
                : pathsByNode.getOrDefault(parent, node.name()) + "/" + node.name();
        pathsByNode.put(node, path);
        if (!data.contains(node)) {
            data.addItem(parent, node);
        }
        if (node.children() != null) {
            node.children().forEach(c -> addRecursive(data, c, node));
        }
    }

    private void collectLeaves(BrowseNodeDto node, Set<BrowseNodeDto> out) {
        if (!node.isBranch() && node.itemId() != null) {
            out.add(node);
        }
        if (node.children() != null) {
            node.children().forEach(c -> collectLeaves(c, out));
        }
    }

    // ------------------------------------------------------------------
    // Импорт
    // ------------------------------------------------------------------

    private void doImport() {
        List<BrowseNodeDto> selected = treeGrid.asMultiSelect().getValue().stream()
                .filter(n -> !n.isBranch() && n.itemId() != null)
                .toList();
        if (selected.isEmpty()) return;

        boolean atomic = "Всё или ничего".equals(mode.getValue());
        importButton.setEnabled(false);
        treeGrid.setEnabled(false);
        cancelButton.setEnabled(!atomic);      // п.2: атомарная транзакция неотменяема
        progressBar.setVisible(true);
        progressBar.setIndeterminate(false);
        progressBar.setValue(0);
        progressLabel.setVisible(true);
        progressLabel.setText("Анализ типов 0/" + selected.size());

        Set<String> used = tagService.findAll().stream()
                .map(Tag::getName).collect(Collectors.toSet());

        executor.submitBackground(connection.getId(), "auto-import", () -> {
            // п.1: рабочий клиент для живого чтения типа (null/мертв => STRING)
            OpcDaClient client = connectionManager.getClient(connection.getId()).orElse(null);

            List<Tag> all = new ArrayList<>(selected.size());
            for (int i = 0; i < selected.size(); i++) {
                if (cancelled.get()) return Map.entry(-1, List.<String>of());   // отмена в анализе
                BrowseNodeDto leaf = selected.get(i);
                Tag t = new Tag();
                t.setName(uniqueName(leafName(leaf), used));
                t.setSourceType(SourceType.DA);
                t.setConnection(connection);
                t.setSourceItemId(leaf.itemId());
                t.setDataType(detectDataType(client, leaf.itemId()));           // п.1: тип
                t.setPublishMqtt(false);
                t.setEnabled(true);
                t.setDescription("Автоимпорт: " + pathsByNode.getOrDefault(leaf, leaf.itemId())); // п.1: путь
                all.add(t);
                int done = i + 1;
                if (done % 25 == 0) {
                    getUI().ifPresent(ui -> ui.access(() ->
                            progressLabel.setText("Анализ типов " + done + "/" + selected.size())));
                }
            }

            int created = 0;
            List<String> errors = new ArrayList<>();
            if (atomic) {
                tagService.saveAll(all);       // одна транзакция + одно событие (И-11)
                created = all.size();
            } else {
                for (int i = 0; i < all.size(); i += BATCH) {
                    if (cancelled.get()) {
                        errors.add("Отменено пользователем (закоммичено батчей: " + created + ")");
                        break;
                    }
                    List<Tag> batch = all.subList(i, Math.min(i + BATCH, all.size()));
                    try {
                        tagService.saveAll(batch);
                        created += batch.size();
                    } catch (Exception e) {
                        errors.add("Батч " + (i / BATCH + 1) + ": " + e.getMessage());
                    }
                    int done = Math.min(i + BATCH, all.size());
                    getUI().ifPresent(ui -> ui.access(() -> {
                        progressBar.setValue((double) done / all.size());
                        progressLabel.setText("Импорт " + done + "/" + all.size());
                    }));
                }
            }
            return Map.entry(created, errors);
        }).whenComplete((res, ex) -> getUI().ifPresent(ui -> ui.access(() -> {
            progressBar.setVisible(false);
            progressLabel.setVisible(false);
            importButton.setEnabled(true);
            treeGrid.setEnabled(true);
            cancelButton.setEnabled(true);
            if (ex != null) {
                Notification0.show("Ошибка импорта: " + ex.getMessage());
                return;
            }
            if (res.getKey() < 0) return;      // отмена на этапе анализа — диалог уже закрыт
            int created = res.getKey();
            List<String> errors = res.getValue();
            Notification0.show("Импортировано тегов: " + created
                    + (errors.isEmpty() ? "" : ", ошибок батчей: " + errors.size()));
            errors.stream().limit(3).forEach(Notification0::show);
            if (!cancelled.get()) {
                onDone.run();
                close();
            }
        })));
    }

    // ------------------------------------------------------------------
    // п.1: определение типа данных живым чтением
    // ------------------------------------------------------------------

    private DataType mapDataType(Object v) {
        if (v instanceof Boolean) return DataType.BOOLEAN;
        if (v instanceof Byte || v instanceof Short) return DataType.INT16;
        if (v instanceof Integer) return DataType.INT32;
        if (v instanceof Long) return DataType.UINT32;
        if (v instanceof Float) return DataType.FLOAT;
        if (v instanceof Double) return DataType.DOUBLE;
        if (v instanceof String) return DataType.STRING;
        // ФИКС DateTime: Utgard разворачивает VT_DATE в java.util.Date (иногда Calendar).
        // Мёртвая ветка org.eclipse.milo...DateTime удалена — из ItemState она не приходит.
        if (v instanceof java.util.Date) return DataType.DATETIME;
        if (v instanceof java.util.Calendar) return DataType.DATETIME;
        return DataType.STRING;
    }

    /** readSync на РАБОЧЕМ клиенте; временный item удаляем из группы. */
    private DataType detectDataType(OpcDaClient client, String itemId) {
        if (client == null || !client.isConnected()) return DataType.STRING;
        try {
            org.openscada.opc.lib.da.ItemState st = client.readSync(itemId);
            String q = OpcDaValues.parseOpcQuality(st.getQuality());
            Object v = q.startsWith("Good") ? OpcDaValues.unwrapVariant(st.getValue()) : null;
            return v != null ? mapDataType(v) : DataType.STRING;
        } catch (Exception e) {
            return DataType.STRING;
        } finally {
            try { client.removeItem(itemId); } catch (Exception ignore) { /* группы могло уже не быть */ }
        }
    }

    // ------------------------------------------------------------------

    private String leafName(BrowseNodeDto leaf) {
        String[] parts = leaf.itemId().split("[\\\\/]");
        String base = parts[parts.length - 1].trim();
        return base.isBlank() ? leaf.name() : base;
    }

    private String uniqueName(String base, Set<String> used) {
        String name = base;
        int i = 1;
        while (!used.add(name)) {
            name = base + "_" + i++;
        }
        return name;
    }

    /** Локальная обёртка уведомлений — чтобы не таскать Vaadin-import в каждый call-site. */
    private static final class Notification0 {
        static void show(String text) {
            com.vaadin.flow.component.notification.Notification.show(text, 3500,
                    com.vaadin.flow.component.notification.Notification.Position.MIDDLE);
        }
    }
}