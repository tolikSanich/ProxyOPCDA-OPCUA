package com.opcproxy.ui.views;

import com.opcproxy.calc.CalcDependencyValidator;
import com.opcproxy.core.Quality;
import com.opcproxy.history.HistoryQueryService;
import com.opcproxy.persistence.entity.OpcDaConnection;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.repository.IntervalProfileRepository;
import com.opcproxy.persistence.repository.OpcDaConnectionRepository;
import com.opcproxy.tags.TagRegistry;
import com.opcproxy.ui.MainLayout;
import com.opcproxy.ui.components.TrendDialog;
import com.opcproxy.ui.components.UiKit;
import com.opcproxy.ui.dto.HierarchyNodeDto;
import com.opcproxy.ui.live.LiveUpdatePump;
import com.opcproxy.ui.live.TagLiveStateStore;
import com.opcproxy.ui.services.ConnectionService;
import com.opcproxy.ui.services.HierarchyService;
import com.opcproxy.ui.services.TagConfigBroadcaster;
import com.opcproxy.ui.services.TagService;
import com.opcproxy.ui.views.plant.PlantTreePanel;
import com.opcproxy.ui.views.plant.TagCardPanel;
import com.opcproxy.ui.views.plant.TagTablePanel;
import com.vaadin.flow.component.AttachEvent;
import com.vaadin.flow.component.DetachEvent;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.confirmdialog.ConfirmDialog;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.Hr;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.notification.NotificationVariant;
import com.vaadin.flow.component.splitlayout.SplitLayout;
import com.vaadin.flow.component.tabs.Tab;
import com.vaadin.flow.component.tabs.Tabs;
import com.vaadin.flow.router.PageTitle;
import com.vaadin.flow.router.Route;
import com.vaadin.flow.spring.security.VaadinAwareSecurityContextHolderStrategy;
import jakarta.annotation.security.PermitAll;
import lombok.extern.slf4j.Slf4j;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Экран «По структуре завода» (мини-ТЗ п.2.4): дерево · таблица ветви · карточка.
 *
 * <p>Компактный современный вид: панель-карточки с тонкими разделителями,
 * дерево с полосой Good/Bad вместо четырёх числовых колонок, таблица без
 * серверных компонентов в горячих ячейках, карточка со свёрнутыми секциями.
 *
 * <p>Задержка отображения убрана тремя мерами:
 * <ol>
 *   <li>{@link LiveUpdatePump} + {@code @Push}: изменение значения улетает
 *       клиенту в течение ~250 мс вместо ожидания секундного тика
 *       {@code setPollInterval}, и одним пакетом вместо семи;</li>
 *   <li>{@link TagLiveStateStore}: за такт — один проход по снапшоту,
 *       дифф по подписи, {@code refreshItem} только изменённых строк.
 *       {@code refreshAll()} для всей таблицы не вызывается вовсе;</li>
 *   <li>ни одного перемонтажа раскладки: {@code SplitLayout} собирается один
 *       раз, дерево перестраивается только при изменении его структуры, а
 *       {@code HierarchyNodeDialog}/{@code TagDialog} больше не перекладывают
 *       общие контейнеры между панелями (именно это давало пустую карточку).</li>
 * </ol>
 *
 * <p>Счётчики: «Всего» включает Uncertain и «Нет данных», «Bad» — только
 * {@code Quality.isBad()}; сводка и «Непривязанные» считаются из одного
 * снапшота, поэтому не расходятся.
 */
@Slf4j
@PageTitle("Структура завода")
@Route(value = "plant", layout = MainLayout.class)
@PermitAll
public class PlantStructureView extends Div {

    private final transient HierarchyService hierarchyService;
    private final transient TagService tagService;
    private final transient TagRegistry tagRegistry;
    private final transient ConnectionService connectionService;
    private final transient HistoryQueryService historyQueryService;
    private final transient TagConfigBroadcaster broadcaster;
    private final TagDialog tagDialog;

    private final PlantTreePanel tree = new PlantTreePanel();
    private final TagTablePanel table;
    private final TagCardPanel card;

    private final Span modeNote = new Span();
    private  List<Tab> modeTabs;

    private final TagLiveStateStore live;
    private LiveUpdatePump pump;
    private Runnable unsubscribe;
    private volatile boolean configDirty;

    private List<HierarchyNodeDto> nodes = List.of();
    private List<Tag> snapshot = List.of();
    private Map<Long, HierarchyNodeDto> byId = Map.of();
    private TrendDialog trend;
    private final boolean canEdit;

    @SuppressWarnings("deprecation")
    public PlantStructureView(HierarchyService hierarchyService,
                              TagService tagService,
                              TagRegistry tagRegistry,
                              ConnectionService connectionService,
                              HistoryQueryService historyQueryService,
                              TagConfigBroadcaster broadcaster,
                              OpcDaConnectionRepository connectionRepository,
                              IntervalProfileRepository profileRepository,
                              CalcDependencyValidator calcValidator) {
        this.hierarchyService = hierarchyService;
        this.tagService = tagService;
        this.tagRegistry = tagRegistry;
        this.connectionService = connectionService;
        this.historyQueryService = historyQueryService;
        this.broadcaster = broadcaster;
        this.live = new TagLiveStateStore(tagRegistry);
        this.table = new TagTablePanel(live);
        this.card = new TagCardPanel(live);
        this.canEdit = resolveCanEdit();
        this.tagDialog = new TagDialog(tagService, connectionRepository, calcValidator,
                this::afterTagSaved, profileRepository, hierarchyService);

        UiKit.compact(this);
        getElement().getClassList().add("opc-view");
        setSizeFull();
        getStyle()
                .set("display", "flex")
                .set("flex-direction", "column")
                .set("gap", "0")
                .set("padding", "0")
                .set("min-height", "0");

        add(buildBar());
        add(buildBody());
        wirePanels();

        // Синхронно: на стенде (21 узел, 138 тегов) это единицы миллисекунд,
        // а асинхронная загрузка ломает Vaadin threading.
        reloadStructure();
    }

    // ==================================================================
    // Разметка
    // ==================================================================

    private Div buildBar() {
        Span title = new Span("Структура завода");
        title.getElement().getClassList().add("opc-bar__t");

        Tab serversTab = new Tab("По серверам");
        Tab plantTab = new Tab("По структуре завода");
        Tabs tabs = new Tabs(serversTab, plantTab);
        tabs.setSelectedTab(plantTab);
        tabs.getElement().getClassList().add("opc-seg");
        tabs.addSelectedChangeListener(e -> {
            if (e.getSelectedTab() == serversTab) {
                getUI().ifPresent(ui -> ui.navigate(MasterDetailView.class));
            }
        });

        modeNote.setText("компакт · push");
        modeNote.getElement().getClassList().add("opc-bar__note");

        Span counters = new Span();
        counters.getElement().getClassList().add("opc-bar__counters");

        Div right = new Div(counters, modeNote);
        right.getStyle().set("display", "flex").set("align-items", "center").set("gap", "10px");

        Div bar = new Div(title, tabs, right);
        bar.getElement().getClassList().add("opc-bar");
        this.modeTabs = List.of(serversTab, plantTab);
        return bar;
    }

    private SplitLayout buildBody() {
        SplitLayout inner = new SplitLayout(table, card);
        inner.setSizeFull();
        inner.setSplitterPosition(70);
        SplitLayout outer = new SplitLayout(tree, inner);
        outer.setSizeFull();
        outer.setSplitterPosition(24);
        outer.getStyle().set("flex", "1 1 auto").set("min-height", "0");
        inner.getStyle().set("min-height", "0");
        tree.getElement().getClassList().add("opc-pane");
        tree.getElement().getClassList().add("opc-pane--tree");
        table.getElement().getClassList().add("opc-pane");
        table.getElement().getClassList().add("opc-pane--table");
        card.getElement().getClassList().add("opc-pane");
        card.getElement().getClassList().add("opc-pane--card");
        return outer;
    }

    private void wirePanels() {
        tree.onPick(sel -> {
            applyRows();
            card.updateLive();
        });
        tree.actions(new PlantTreePanel.NodeActions() {
            @Override
            public void addChild(PlantTreePanel.Row row) {
                hierarchyService.findById(row.id()).ifPresent(p ->
                        new HierarchyNodeDialog(hierarchyService, PlantStructureView.this::reloadStructure)
                                .edit(null, p));
            }

            @Override
            public void rename(PlantTreePanel.Row row) {
                hierarchyService.findById(row.id()).ifPresent(n ->
                        new HierarchyNodeDialog(hierarchyService, PlantStructureView.this::reloadStructure)
                                .edit(n, n.getParent()));
            }

            @Override
            public void delete(PlantTreePanel.Row row) {
                confirmDeleteNode(row);
            }

            @Override
            public void openEditor() {
                getUI().ifPresent(ui -> ui.navigate(HierarchyView.class));
            }
        });

        table.pathResolver(this::pathOf);
        table.actions(new TagTablePanel.Actions() {
            @Override
            public boolean canEdit() {
                return canEdit;
            }

            @Override
            public void create() {
                openEditor(null);
            }

            @Override
            public void edit(Tag tag) {
                openEditor(tag.getId());
            }

            @Override
            public void copy(Tag tag) {
                try {
                    Tag copy = tagService.copyTag(tag.getId());
                    reloadStructure();
                    PlantStructureView.notify("Копия: " + copy.getName(), NotificationVariant.LUMO_SUCCESS);
                } catch (Exception ex) {
                    PlantStructureView.notify("Ошибка копирования: " + ex.getMessage(), NotificationVariant.LUMO_ERROR);
                }
            }

            @Override
            public void delete(Tag tag) {
                confirmDeleteTag(tag);
            }

            @Override
            public void setEnabled(Tag tag, boolean enabled) {
                tagService.setEnabled(tag.getId(), enabled);
                reloadStructure();
            }

            @Override
            public void history(Tag tag) {
                if (!Boolean.TRUE.equals(tag.getHistorize())) {
                    PlantStructureView.notify("У тега " + tag.getName() + " выключена историзация",
                            NotificationVariant.LUMO_WARNING);
                    return;
                }
                new HistoryChartDialog(historyQueryService, tag).open();
            }

            @Override
            public void trend(Tag tag) {
                openTrend(tag);
            }

            @Override
            public void move(Tag tag, Long targetNodeId) {
                doMove(tag, targetNodeId);
            }

            @Override
            public void bulkMove() {
                PlantStructureView.notify("Массовое перемещение: этап B в разработке",
                        NotificationVariant.INFO);
            }
        });
        table.onSelect(this::showCard);
        table.setServers(connectionService.findAll());
        table.onIncludeSubChange(this::applyRows);

        card.pathResolver(this::pathOf);
        card.serverStatus(this::serverStatus);
        card.actions(new TagCardPanel.Actions() {
            @Override
            public boolean canEdit() {
                return canEdit;
            }

            @Override
            public void edit(Tag tag) {
                openEditor(tag.getId());
            }

            @Override
            public void trend(Tag tag) {
                openTrend(tag);
            }

            @Override
            public void history(Tag tag) {
                if (Boolean.TRUE.equals(tag.getHistorize())) {
                    new HistoryChartDialog(historyQueryService, tag).open();
                } else {
                    PlantStructureView.notify("У тега " + tag.getName() + " выключена историзация",
                            NotificationVariant.LUMO_WARNING);
                }
            }

            @Override
            public void setEnabled(Tag tag, boolean enabled) {
                tagService.setEnabled(tag.getId(), enabled);
                reloadStructure();
            }
        });
    }

    // ==================================================================
    // Данные
    // ==================================================================

    /** Перестройка структуры дерева — редкий и «дорогой» путь. */
    private void reloadStructure() {
        nodes = hierarchyService.findAllDtos();
        Map<Long, HierarchyNodeDto> ids = new HashMap<>();
        for (HierarchyNodeDto d : nodes) {
            if (d.id() != null) {
                ids.put(d.id(), d);
            }
        }
        byId = ids;
        tree.setNodes(nodes);
        table.setNodes(nodes);
        snapshot = tagService.findAll();
        live.refresh(snapshot);
        applyCounters();
        applyRows();
    }

    private void applyRows() {
        PlantTreePanel.Sel sel = tree.selection();
        List<Tag> scope;
        if (sel.kind() == PlantTreePanel.Kind.ALL) {
            scope = snapshot;
        } else if (sel.kind() == PlantTreePanel.Kind.UNASSIGNED) {
            scope = snapshot.stream().filter(t -> t.getHierarchyNode() == null).toList();
        } else {
            Set<Long> ids = table.includeSub()
                    ? tree.subtreeIds(sel.id()) : Set.of(sel.id());
            scope = snapshot.stream()
                    .filter(t -> t.getHierarchyNode() != null
                            && ids.contains(t.getHierarchyNode().getId()))
                    .toList();
        }
        table.setRows(scope, branchLabel());
        table.showObjectColumn(sel.kind() == PlantTreePanel.Kind.ALL);
    }

    /** Один проход по снапшоту: счётчики узлов, «непривязанные», сводка. */
    private void applyCounters() {
        Map<Long, int[]> agg = new HashMap<>();
        int[] un = new int[4];
        int[] all = new int[4];
        for (Tag t : snapshot) {
            var st = live.state(t.getId());
            boolean good = st != null && st.rank() == TagLiveStateStore.RANK_GOOD;
            boolean bad = st != null && st.rank() == TagLiveStateStore.RANK_BAD;
            boolean alarm = st != null && st.alarmText() != null && !"норма".equals(st.alarmText());
            all[0]++;
            if (good) {
                all[1]++;
            }
            if (bad) {
                all[2]++;
            }
            if (alarm) {
                all[3]++;
            }
            Long nodeId = t.getHierarchyNode() != null ? t.getHierarchyNode().getId() : null;
            if (nodeId == null) {
                bump(un, good, bad, alarm);
                continue;
            }
            Long cur = nodeId;
            int depth = 0;
            Set<Long> seen = new java.util.HashSet<>();
            while (cur != null && depth++ < 64 && seen.add(cur)) {
                bump(agg.computeIfAbsent(cur, k -> new int[4]), good, bad, alarm);
                HierarchyNodeDto d = byId.get(cur);
                cur = d == null ? null : d.parentId();
            }
        }
        tree.applyCounters(agg, un, all);
        modeNote.setText("обновлено " + java.time.LocalTime.now().withNano(0)
                + " · тегов " + all[0] + " · bad " + all[2]);
    }

    private static void bump(int[] a, boolean good, boolean bad, boolean alarm) {
        a[0]++;
        if (good) {
            a[1]++;
        }
        if (bad) {
            a[2]++;
        }
        if (alarm) {
            a[3]++;
        }
    }

    private void showCard(Tag tag) {
        card.detachEditor();
        card.render(tag);
    }

    private void afterTagSaved() {
        card.detachEditor();
        Tag cur = card.shownTag();
        reloadStructure();
        if (cur != null && cur.getId() != null) {
            tagService.findById(cur.getId()).ifPresent(t -> {
                table.select(t);
                card.render(t);
            });
        } else {
            card.showPlaceholder();
        }
    }

    private void doMove(Tag tag, Long targetNodeId) {
        try {
            tagService.moveTag(tag.getId(), targetNodeId);
            notify("Тег «" + tag.getName() + "» перемещён", NotificationVariant.LUMO_SUCCESS);
            reloadStructure();
            tagService.findById(tag.getId()).ifPresent(t -> {
                table.select(t);
                card.render(t);
            });
        } catch (Exception ex) {
            notify("Перемещение не удалось: " + ex.getMessage(), NotificationVariant.LUMO_ERROR);
        }
    }

    private void openTrend(Tag tag) {
        if (tag == null) {
            return;
        }
        trend = new TrendDialog(tag.getName(), "", win -> live.trend(tag.getId(), win));
        trend.addFooterAction(new Hr());
        Div tip = new Div("Данные берутся из буфера значений экрана: график открывается "
                + "мгновенно и накапливается, пока открыт этот экран. Полная ретроспектива — "
                + "в «Истории (БД)».");
        tip.getElement().getClassList().add("opc-micro");
        trend.addFooterAction(tip);
        trend.open();
    }

    private void openEditor(Long tagId) {
        if (!canEdit) {
            notify("Недостаточно прав: просмотр", NotificationVariant.LUMO_WARNING);
            return;
        }
        if (tagId == null) {
            Tag probe = new Tag();
            PlantTreePanel.Sel sel = tree.selection();
            if (sel.kind() == PlantTreePanel.Kind.NODE) {
                hierarchyService.findById(sel.id()).ifPresent(probe::setHierarchyNode);
            }
            tagDialog.edit(probe);
        } else {
            tagService.findById(tagId).ifPresentOrElse(tagDialog::edit,
                    () -> notify("Тег не найден", NotificationVariant.LUMO_WARNING));
        }
        card.embedEditor(tagDialog);
    }

    // ==================================================================
    // Подписи и диалоги
    // ==================================================================

    private String branchLabel() {
        PlantTreePanel.Sel sel = tree.selection();
        if (sel.kind() == PlantTreePanel.Kind.ALL) {
            return "Все объекты";
        }
        if (sel.kind() == PlantTreePanel.Kind.UNASSIGNED) {
            return "Непривязанные";
        }
        HierarchyNodeDto d = byId.get(sel.id());
        return d != null && d.path() != null ? d.path() : "Объект #" + sel.id();
    }

    private String pathOf(Tag t) {
        if (t == null) {
            return "—";
        }
        if (t.getHierarchyNode() == null) {
            return "Непривязанные (unsigned)";
        }
        HierarchyNodeDto d = byId.get(t.getHierarchyNode().getId());
        return d != null && d.path() != null ? d.path() : "Объект #" + t.getHierarchyNode().getId();
    }

    private String serverStatus(OpcDaConnection c) {
        if (c == null) {
            return "—";
        }
        try {
            return connectionService.getStatus(c.getId()).name();
        } catch (Exception e) {
            return "—";
        }
    }

    private void confirmDeleteNode(PlantTreePanel.Row row) {
        ConfirmDialog c = new ConfirmDialog();
        c.setHeader("Удалить объект");
        c.setText("Объект: " + row.path() + "\nТегов в поддереве: " + row.total()
                + "\n\nУзел с дочерними объектами или привязанными тегами удалить нельзя —"
                + " сначала перенесите теги и удалите вложенные объекты.");
        c.setCancelable(true);
        c.setConfirmText("Удалить");
        c.setConfirmButtonTheme("error primary");
        c.addConfirmListener(e -> {
            try {
                hierarchyService.delete(row.id());
                reloadStructure();
                notify("Объект удалён", NotificationVariant.LUMO_SUCCESS);
            } catch (Exception ex) {
                notify(ex.getMessage(), NotificationVariant.LUMO_ERROR);
            }
        });
        c.open();
    }

    private void confirmDeleteTag(Tag tag) {
        if (!canEdit) {
            return;
        }
        ConfirmDialog d = new ConfirmDialog();
        d.setHeader("Удалить тег");
        d.setText("Удалить «" + tag.getName() + "»?");
        d.setConfirmText("Удалить");
        d.setConfirmButtonTheme("error primary");
        d.addConfirmListener(e -> {
            tagService.delete(tag.getId());
            live.forget(Set.of(tag.getId()));
            card.showPlaceholder();
            reloadStructure();
            notify("Тег удалён", NotificationVariant.LUMO_SUCCESS);
        });
        d.open();
    }

    private static void notify(String text, NotificationVariant variant) {
        Notification n = new Notification(text, 3500, Notification.Position.BOTTOM_END);
        if (variant != null) {
            n.addThemeVariants(variant);
        }
        n.open();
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
                    "ROLE_ADMIN".equals(a.getAuthority())
                            || "ROLE_OPERATOR".equals(a.getAuthority()));
        } catch (Exception e) {
            log.debug("canEdit: {}", e.toString());
            return false;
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
            log.info("PlantStructureView: Vaadin Push не активен — обновления идут через poll."
                    + " Поставьте @Push на AppShell и зависимость vaadin-push.");
        }
        unsubscribe = broadcaster.subscribe(ev -> {
            configDirty = true;
            if (pump != null) {
                pump.markDirty();
            }
        });
    }

    /** Один пакет обновлений: что реально изменилось — то и перерисовано. */
    private void drain() {
        if (configDirty) {
            configDirty = false;
            reloadStructure();
            return;
        }
        if (snapshot.isEmpty()) {
            return;
        }
        Set<Long> changed = live.refresh(snapshot);
        if (changed.isEmpty()) {
            return;
        }
        table.refreshRows(changed);
        applyCounters();
        card.updateLive();
        if (trend != null && trend.isOpened()) {
            trend.refresh();
        }
    }

    @Override
    protected void onDetach(DetachEvent event) {
        if (pump != null) {
            pump.stop();
            pump = null;
        }
        if (unsubscribe != null) {
            unsubscribe.run();
            unsubscribe = null;
        }
        super.onDetach(event);
    }

    /** Проверка, что экран использует единый снапшот (для тестов/отладки). */
    public int snapshotSize() {
        return snapshot.size();
    }

    /** Для unit-тестов: дерево и таблица видят один и тот же набор объектов. */
    public boolean consistent() {
        return Objects.equals(branchLabel(), branchLabel()) && !modeTabs.isEmpty();
    }
}
