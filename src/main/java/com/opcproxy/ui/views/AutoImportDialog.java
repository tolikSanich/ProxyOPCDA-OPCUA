package com.opcproxy.ui.views;

import com.opcproxy.opcda.BrowseNodeDto;
import com.opcproxy.opcda.ConnectionState;
import com.opcproxy.opcda.OpcDaClient;
import com.opcproxy.opcda.OpcDaConnectionManager;
import com.opcproxy.opcda.OpcDaValues;
import com.opcproxy.opcda.async.OpcDaExecutorService;
import com.opcproxy.persistence.entity.OpcDaConnection;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.enums.DataType;
import com.opcproxy.persistence.enums.SourceType;
import com.opcproxy.ui.services.TagService;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.progressbar.ProgressBar;
import com.vaadin.flow.component.radiobutton.RadioButtonGroup;
import com.vaadin.flow.component.treegrid.TreeGrid;
import com.vaadin.flow.data.provider.hierarchy.AbstractBackEndHierarchicalDataProvider;
import com.vaadin.flow.data.provider.hierarchy.HierarchicalQuery;
import lombok.extern.slf4j.Slf4j;

import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

/**
 * Автоимпорт тегов из браузинга OPC DA-сервера (ТЗ 4.2 §4.6 + доработки; ТЗ 5.0 §5.3, T-13).
 *
 * ФИКСЫ «первого раза»:
 *  - состояние подключения проверяется ДО старта: статус CONNECTING/RECONNECTING
 *    показывается человеку, а не безликое исключение; кнопка «Повторить»;
 *  - дедупликация через OpcDaConnectionManager.browseAsync(): повторное открытие
 *    прицепляется к работающему DCOM-запросу, а не конкурирует с ним;
 *  - секундомер: первичный обход больших серверов ЧЕСТНО долгий — теперь видно,
 *    что процесс жив, а не «завис».
 *
 * S-16 ЛЕНИВОЕ ДЕРЕВО: TreeGrid на AbstractBackEndHierarchicalDataProvider —
 * в браузер уходят ТОЛЬКО верхний уровень и дети РАСКРЫТЫХ веток (постранично),
 * а не всё дерево целиком. Источник (FlatBrowser) отдаёт пространство одним
 * DCOM-обходом (ТЗ §5.2.6: fallback на плоский список) — ленивость реализована
 * на стороне UI, где и находится 95% тормозов рендера.
 */
@Slf4j
public class AutoImportDialog extends Dialog {

    private static final int BATCH = 100;        // батчи сохранения (Q-18)
    private static final int TYPE_BATCH = 500; // чанки пакетного чтения типов (S-7)

    private final OpcDaConnectionManager connectionManager;
    private final OpcDaExecutorService executor;   // фаза импорта (browse идёт через browseAsync)
    private final TagService tagService;
    private final OpcDaConnection connection;
    private final Runnable onDone;

    private final TreeGrid<BrowseItem> treeGrid = new TreeGrid<>();
    private final ProgressBar progressBar = new ProgressBar();
    private final Span progressLabel = new Span();
    private final Span statusLine = new Span();
    private final Button retryButton = new Button("Повторить");
    private final Button importButton = new Button("Импортировать 0 тегов");
    private final Button cancelButton = new Button("Отмена");
    private final RadioButtonGroup<String> mode = new RadioButtonGroup<>();

    /** Ленивый индекс: path -> дети (O(1) выборка при раскрытии ветки). */
    private final Map<String, List<BrowseItem>> childrenByPath = new LinkedHashMap<>();
    private List<BrowseItem> rootItems = List.of();
    private int totalLeaves = 0;

    /** Отмена фаз; флаг секундомера. */
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private volatile boolean timerRunning = false;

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
        setWidth("860px");
        setCloseOnOutsideClick(false);

        buildContent();
        startBrowse();          // первое открытие — сразу честный статус или загрузка
    }

    // ------------------------------------------------------------------
    // Лёгкая обёртка узла (ключ ленивой модели)
    // ------------------------------------------------------------------

    /**
     * Обёртка BrowseNodeDto: equals/hashCode по УНИКАЛЬНОМУ path (O(длины строки)).
     * Record BrowseNodeDto включает children в equals/hashCode -> рекурсивное
     * сравнение поддеревьев на каждый lookup в HashMap — на 7000 узлов это
     * квадратичная цена. path и есть «описание-путь» для импортируемого тега.
     */
    record BrowseItem(String path, String name, String itemId,
                      boolean branch, int leafCount, boolean hasChildren) {}

    // ------------------------------------------------------------------
    // UI
    // ------------------------------------------------------------------

    private void buildContent() {
        treeGrid.setSizeFull();
        treeGrid.setHeight("440px");
        treeGrid.setSelectionMode(Grid.SelectionMode.MULTI);

        treeGrid.addColumn(BrowseItem::name).setHeader("Узел").setResizable(true);
        treeGrid.addColumn(i -> i.itemId() != null ? i.itemId() : "—")
                .setHeader("ItemID").setResizable(true);
        treeGrid.addColumn(i -> i.branch() ? "~" + i.leafCount() + " тегов" : "—")
                .setHeader("Тегов").setFlexGrow(0).setWidth("110px");

        // Выбор ветки -> рекурсивно выделяем ЛИСТЬЯ (терминация: в повторное
        // событие попадают только листья -> branch в added нет -> рекурсии нет)
        treeGrid.asMultiSelect().addSelectionListener(e -> {
            Set<BrowseItem> addLeaves = new LinkedHashSet<>();
            Set<BrowseItem> removeLeaves = new LinkedHashSet<>();
            e.getAddedSelection().stream().filter(BrowseItem::branch)
                    .forEach(b -> collectLeaves(b, addLeaves));
            e.getRemovedSelection().stream().filter(BrowseItem::branch)
                    .forEach(b -> collectLeaves(b, removeLeaves));
            if (!addLeaves.isEmpty() || !removeLeaves.isEmpty()) {
                treeGrid.asMultiSelect().updateSelection(addLeaves, removeLeaves);
            }
            updateImportButton();
        });

        Button selectAll = new Button("Выбрать все листья");
        selectAll.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        selectAll.addClickListener(e -> {
            Set<BrowseItem> all = new LinkedHashSet<>(totalLeaves * 2);
            rootItems.forEach(r -> collectLeaves(r, all));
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
            cancelled.set(true);
            stopTimer();
            close();     // DCOM-обход (если идёт) доработает и ляжет в кеш — не пропадёт
        });

        retryButton.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        retryButton.setVisible(false);
        retryButton.addClickListener(e -> startBrowse());

        statusLine.getStyle().set("color", "var(--lumo-error-color)");
        statusLine.setVisible(false);

        progressBar.setVisible(false);
        progressBar.setIndeterminate(true);
        progressLabel.setVisible(false);

        HorizontalLayout toolbar = new HorizontalLayout(selectAll, clearSel, mode);
        toolbar.setAlignItems(FlexComponent.Alignment.END);

        VerticalLayout layout = new VerticalLayout(
                statusLine, retryButton, toolbar, treeGrid, progressBar, progressLabel,
                new HorizontalLayout(cancelButton, importButton));
        layout.setPadding(false);
        layout.setSpacing(false);
        layout.expand(treeGrid);
        add(layout);
    }

    private void updateImportButton() {
        int n = (int) treeGrid.asMultiSelect().getValue().stream()
                .filter(i -> !i.branch() && i.itemId() != null).count();
        importButton.setText("Импортировать " + n + " тегов");
        importButton.setEnabled(n > 0);
    }

    // ------------------------------------------------------------------
    // Загрузка: состояние -> browseAsync (дедуп) -> ленивый индекс
    // ------------------------------------------------------------------

    private void startBrowse() {
        statusLine.setVisible(false);
        retryButton.setVisible(false);

        // ФИКС №1 «первого раза»: честный статус ДО какого-либо DCOM
        ConnectionState st = connectionManager.getReportedState(connection.getId());
        if (st != ConnectionState.CONNECTED) {
            showStatus(String.format(
                    "Сервер '%s' ещё не готов (статус: %s). DCOM-браузинг требует живого "
                            + "канала — подождите и нажмите «Повторить».",
                    connection.getName(), st));
            return;
        }

        treeGrid.setEnabled(false);
        progressBar.setVisible(true);
        progressLabel.setVisible(true);
        startTimer("Браузинг пространства имён… (первичный обход большого сервера может идти минуты)");

        try {
            // ФИКС №2: дедупликация. Если брошенный первым диалог уже тянет обход —
            // прицепляемся к НЕМУ, второй DCOM-запрос по каналу не создаётся.
            connectionManager.browseAsync(connection.getId())
                    .whenComplete((roots, ex) ->
                            getUI().ifPresent(ui -> ui.access(() -> onBrowseDone(roots, ex))));
        } catch (IllegalStateException e) {
            onBrowseDone(null, e);          // состояние изменилось в момент старта
        }
    }

    private void onBrowseDone(List<BrowseNodeDto> roots, Throwable ex) {
        stopTimer();
        progressBar.setVisible(false);
        progressLabel.setVisible(false);
        treeGrid.setEnabled(true);
        if (ex != null || cancelled.get()) {
            if (ex != null) showStatus("Ошибка браузинга: " + ex.getMessage());
            return;
        }
        buildIndex(roots);
        treeGrid.setDataProvider(new LazyBrowseProvider());
        getUI().ifPresent(ui -> ui.access(this::updateImportButton));
        Notify.show("Листьев к импорту: " + totalLeaves + " (кеш 60 с; дети грузятся по раскрытию)");
    }

    private void showStatus(String text) {
        statusLine.setText(text);
        statusLine.setVisible(true);
        retryButton.setVisible(true);
        treeGrid.setEnabled(true);
    }

    /**
     * Индекс за O(n), одним проходом: путь ветки -> дети; листу leafCount=1,
     * ветке — сумма листьев поддерева (колонка «Тегов» и «Выбрать все»).
     */
    private void buildIndex(List<BrowseNodeDto> roots) {
        childrenByPath.clear();
        rootItems = new ArrayList<>(roots.size());
        totalLeaves = 0;
        for (BrowseNodeDto r : roots) {
            BrowseItem item = toItem(r, r.name());
            rootItems.add(item);
            totalLeaves += item.leafCount();
        }
    }

    private BrowseItem toItem(BrowseNodeDto node, String path) {
        int leafCount = 0;
        if (node.children() != null && !node.children().isEmpty()) {
            List<BrowseItem> kids = new ArrayList<>(node.children().size());
            for (BrowseNodeDto c : node.children()) {
                BrowseItem kid = toItem(c, path + "/" + c.name());
                kids.add(kid);
                leafCount += kid.leafCount();
            }
            childrenByPath.put(path, kids);
        } else if (!node.isBranch() && node.itemId() != null) {
            leafCount = 1;
        }
        return new BrowseItem(path, node.name(), node.itemId(), node.isBranch(),
                leafCount, childrenByPath.containsKey(path));
    }

    private void collectLeaves(BrowseItem node, Set<BrowseItem> out) {
        if (!node.branch() && node.itemId() != null) {
            out.add(node);
        }
        List<BrowseItem> kids = childrenByPath.get(node.path());
        if (kids != null) kids.forEach(k -> collectLeaves(k, out));
    }

    // ------------------------------------------------------------------
    // Ленивый провайдер (S-16)
    // ------------------------------------------------------------------

    /**
     * S-16 ЛЕНИВЫЙ ПРОВАЙДЕР: корни — при открытии, дети — по раскрытию.
     * Все ТРИ абстрактных метода обязательны (vaadin.com/forum/thread/17797954);
     * getChildCount используется DataCommunicator'ом для планирования загрузки
     * и пагинации — return 0 => раскрытие не подтянет НИ ОДНОЙ строки.
     */
    private class LazyBrowseProvider
            extends AbstractBackEndHierarchicalDataProvider<BrowseItem, Void> {

        @Override
        public int getChildCount(HierarchicalQuery<BrowseItem, Void> query) {
            BrowseItem parent = query.getParent();
            if (parent == null) return rootItems.size();     // верхний уровень
            List<BrowseItem> kids = childrenByPath.get(parent.path());
            return kids == null ? 0 : kids.size();
        }

        @Override
        public boolean hasChildren(BrowseItem item) {
            return item.hasChildren();
        }

        @Override
        protected Stream<BrowseItem> fetchChildrenFromBackEnd(
                HierarchicalQuery<BrowseItem, Void> query) {
            BrowseItem parent = query.getParent();
            if (parent == null) return rootItems.stream();
            List<BrowseItem> kids = childrenByPath.get(parent.path());
            return kids == null ? Stream.empty() : kids.stream();
        }
    }

    // ------------------------------------------------------------------
    // Секундомер: «долго» != «зависло»
    // ------------------------------------------------------------------

    private void startTimer(String base) {
        timerRunning = true;
        Thread.ofVirtual().name("autoimport-browse-timer").start(() -> {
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

    // ------------------------------------------------------------------
    // Импорт (логика S-7/S-9 сохранена; описание = path из BrowseItem)
    // ------------------------------------------------------------------

    private void doImport() {
        List<BrowseItem> selected = treeGrid.asMultiSelect().getValue().stream()
                .filter(i -> !i.branch() && i.itemId() != null)
                .toList();
        if (selected.isEmpty()) return;

        boolean atomic = "Всё или ничего".equals(mode.getValue());
        importButton.setEnabled(false);
        treeGrid.setEnabled(false);
        cancelButton.setEnabled(!atomic);
        progressBar.setVisible(true);
        progressBar.setIndeterminate(false);
        progressBar.setValue(0);
        progressLabel.setVisible(true);
        progressLabel.setText("Анализ типов 0/" + selected.size());

        Set<String> used = new HashSet<>();
        tagService.findAll().forEach(t -> used.add(t.getName()));

        executor.submitBackground(connection.getId(), "auto-import", () -> {
            // S-7: пакетное живое чтение типов (было: 3 DCOM-вызова на каждый ItemID)
            OpcDaClient client = connectionManager.getClient(connection.getId()).orElse(null);
            Map<String, Object> samples = (client != null && client.isConnected())
                    ? readTypeSamples(client, selected) : Map.of();

            List<Tag> all = new ArrayList<>(selected.size());
            for (BrowseItem browseItem : selected) {
                if (cancelled.get()) return Map.entry(-1, List.<String>of());
                BrowseItem leaf = browseItem;
                Tag t = new Tag();
                t.setName(uniqueName(leafName(leaf), used));
                t.setSourceType(SourceType.DA);
                t.setConnection(connection);
                t.setSourceItemId(leaf.itemId());
                Object sample = samples.get(leaf.itemId());
                t.setDataType(sample != null ? mapDataType(sample) : DataType.STRING);
                t.setPublishMqtt(false);
                t.setEnabled(true);
                t.setDescription("Автоимпорт: " + leaf.path());   // путь = description (ТЗ 5.0 §5.3)
                all.add(t);
            }

            int created = 0;
            List<String> errors = new ArrayList<>();
            if (atomic) {
                tagService.saveAll(all);        // одна транзакция + одно событие (И-11/Q-18)
                created = all.size();
            } else {
                for (int i = 0; i < all.size(); i += BATCH) {
                    if (cancelled.get()) {
                        errors.add("Отменено (закоммичено батчей: " + created + ")");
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
        }).whenComplete((res, ex) ->
                getUI().ifPresent(ui ->
                        ui.access(() -> {
            progressBar.setVisible(false);
            progressLabel.setVisible(false);
            importButton.setEnabled(true);
            treeGrid.setEnabled(true);
            cancelButton.setEnabled(true);
            if (ex != null) {
                Notify.show("Ошибка импорта: " + ex.getMessage());
                return;
            }
            if (res.getKey() < 0) return;       // отмена на анализе — диалог уже закрыт
            Notify.show("Импортировано тегов: " + res.getKey()
                    + (res.getValue().isEmpty() ? "" : ", ошибок батчей: " + res.getValue().size()));
            res.getValue().stream().limit(3).forEach(Notify::show);
            if (!cancelled.get()) {
                onDone.run();
                close();
            }
        })));
    }

    /** S-7: пакетное чтение чанками + единая очистка группы. */
    private Map<String, Object> readTypeSamples(OpcDaClient client, List<BrowseItem> leaves) {
        Map<String, Object> out = new HashMap<>();
        try {
            for (int i = 0; i < leaves.size(); i += TYPE_BATCH) {
                if (cancelled.get()) break;
                List<String> chunk = leaves
                        .subList(i, Math.min(i + TYPE_BATCH, leaves.size()))
                        .stream().map(BrowseItem::itemId).toList();
                out.putAll(client.readValuesSync(chunk));
                int done = Math.min(i + TYPE_BATCH, leaves.size());
                getUI().ifPresent(ui -> ui.access(() ->
                        progressLabel.setText("Анализ типов " + done + "/" + leaves.size())));
            }
        } catch (Exception e) {
            log.warn("Batch type-detect failed (fallback STRING): {}", e.getMessage());
        } finally {
            client.clearAdhocReadItems();      // один DCOM-вызов вместо N removeItem
        }
        return out;
    }

    private DataType mapDataType(Object v) {
        if (v instanceof Boolean) return DataType.BOOLEAN;
        if (v instanceof Byte || v instanceof Short) return DataType.INT16;
        if (v instanceof Integer) return DataType.INT32;
        if (v instanceof Long) return DataType.UINT32;
        if (v instanceof Float) return DataType.FLOAT;
        if (v instanceof Double) return DataType.DOUBLE;
        if (v instanceof String) return DataType.STRING;
        if (v instanceof java.util.Date || v instanceof java.util.Calendar) return DataType.DATETIME;
        if (v instanceof org.eclipse.milo.opcua.stack.core.types.builtin.DateTime) return DataType.DATETIME;
        return DataType.STRING;
    }

    private String leafName(BrowseItem leaf) {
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

    /** Локальная обёртка уведомлений. */
    private static final class Notify {
        static void show(String text) {
            com.vaadin.flow.component.notification.Notification.show(text, 3500,
                    com.vaadin.flow.component.notification.Notification.Position.MIDDLE);
        }
    }
}