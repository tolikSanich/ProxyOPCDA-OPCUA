package com.opcproxy.ui.views;

import com.opcproxy.core.Quality;
import com.opcproxy.core.Variant;
import com.opcproxy.persistence.entity.HierarchyNode;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.repository.HierarchyNodeRepository;
import com.opcproxy.tags.TagRegistry;
import com.opcproxy.ui.dto.HierarchyNodeDto;
import com.opcproxy.ui.services.HierarchyService;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.confirmdialog.ConfirmDialog;
import com.vaadin.flow.component.contextmenu.ContextMenu;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.component.treegrid.TreeGrid;
import com.vaadin.flow.data.provider.hierarchy.TreeData;
import com.vaadin.flow.data.provider.hierarchy.TreeDataProvider;
import com.vaadin.flow.data.value.ValueChangeMode;
import com.vaadin.flow.theme.lumo.LumoUtility;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * MINI-ТЗ «По структуре завода», левая панель.
 *
 * <p>Дерево предприятия + два виртуальных узла: «Все объекты» (корень, id=-2)
 * и «Непривязанные (unsigned)» (id=-1). Виртуальные узлы не пишутся в БД,
 * не переименовываются и не удаляются.
 *
 * <p>Счётчики считаются из снапшота тегов и реестра, а НЕ из AssetStatsService:
 * по мини-ТЗ Uncertain и «Нет данных» входят в «Всего», но не в Bad, тогда как
 * AssetStatsService.bad = !isGood (контракт UA-узлов Stats/&lt;id&gt;/BadTags менять нельзя).
 */
public class PlantTreePanel extends VerticalLayout {

    public static final long ALL_ID = -2L;
    public static final long UNASSIGNED_ID = -1L;
    private static final int MAX_DEPTH = 64;
    private static final long SUBTREE_TTL_MS = 5_000;

    /** Выбор узла: весь парк / конкретный узел / непривязанные. */
    public record Selection(Kind kind, Long nodeId) {
        public enum Kind { ALL, NODE, UNASSIGNED }
        public static Selection all() { return new Selection(Kind.ALL, ALL_ID); }
        public static Selection unassigned() { return new Selection(Kind.UNASSIGNED, UNASSIGNED_ID); }
        public static Selection node(Long id) { return new Selection(Kind.NODE, id); }
    }

    private record Counters(int total, int good, int bad, int alarms) {
        static final Counters ZERO = new Counters(0, 0, 0, 0);
    }

    private final transient HierarchyService hierarchyService;
    private final transient HierarchyNodeRepository nodeRepository;
    private final transient TagRegistry tagRegistry;
    private final Consumer<Selection> onSelection;
    private final Runnable onOpenStructureEditor;

    private final TextField search = new TextField();
    private final Span foundInfo = new Span();
    private final TreeGrid<HierarchyNodeDto> tree = new TreeGrid<>();

    private List<HierarchyNodeDto> all = List.of();
    private Map<Long, HierarchyNodeDto> byId = Map.of();
    private Map<Long, Long> parentOf = Map.of();
    private Map<Long, Counters> counters = Map.of();
    private Counters unassignedCounters = Counters.ZERO;
    private Counters allCounters = Counters.ZERO;
    private final Map<Long, CachedSubtree> subtreeCache = new HashMap<>();
    private boolean suppressSelection = false;

    private record CachedSubtree(Set<Long> ids, long at) {}

    public PlantTreePanel(HierarchyService hierarchyService,
                          HierarchyNodeRepository nodeRepository,
                          TagRegistry tagRegistry,
                          Consumer<Selection> onSelection,
                          Runnable onOpenStructureEditor) {
        this.hierarchyService = hierarchyService;
        this.nodeRepository = nodeRepository;
        this.tagRegistry = tagRegistry;
        this.onSelection = onSelection;
        this.onOpenStructureEditor = onOpenStructureEditor;
        setPadding(false);
        setSpacing(false);
        setSizeFull();
        buildUi();
        reload();
    }

    // ------------------------------------------------------------------
    private void buildUi() {
        search.setPlaceholder("Найти завод или объект…");
        search.setPrefixComponent(VaadinIcon.SEARCH.create());
        search.setClearButtonVisible(true);
        search.setValueChangeMode(ValueChangeMode.LAZY);
        search.addValueChangeListener(e -> applyFilter());

        Button editor = new Button(VaadinIcon.SITEMAP.create(), e -> {
            if (onOpenStructureEditor != null) onOpenStructureEditor.run();
        });
        editor.addThemeVariants(ButtonVariant.LUMO_TERTIARY_INLINE, ButtonVariant.LUMO_SMALL);
        editor.setTooltipText("Редактор структуры предприятия");

        HorizontalLayout tools = new HorizontalLayout(search, editor);
        tools.setWidthFull();
        tools.setPadding(false);
        tools.setSpacing(false);
        tools.setAlignItems(FlexComponent.Alignment.CENTER);
        tools.expand(search);

        foundInfo.addClassNames(LumoUtility.FontSize.XSMALL, LumoUtility.TextColor.SECONDARY);

        tree.setSizeFull();
        tree.addHierarchyColumn(HierarchyNodeDto::name)
                .setHeader("Объект").setFlexGrow(2).setResizable(true);
        tree.addColumn(d -> String.valueOf(countersOf(d).total()))
                .setHeader("Всего").setWidth("70px").setFlexGrow(0);
        tree.addComponentColumn(d -> colored(countersOf(d).good(), "var(--lumo-success-color)"))
                .setHeader("Good").setWidth("70px").setFlexGrow(0);
        tree.addComponentColumn(d -> colored(countersOf(d).bad(), "var(--lumo-error-color)"))
                .setHeader("Bad").setWidth("65px").setFlexGrow(0);
        tree.addComponentColumn(d -> colored(countersOf(d).alarms(), "#e53935"))
                .setHeader("Алармы").setWidth("80px").setFlexGrow(0);
        tree.addComponentColumn(this::rowMenu)
                .setHeader("⋯").setWidth("55px").setFlexGrow(0);
        tree.setSelectionMode(TreeGrid.SelectionMode.SINGLE);
        tree.asSingleSelect().addValueChangeListener(e -> {
            if (suppressSelection) return;
            HierarchyNodeDto dto = e.getValue();
            if (dto == null) return;
            onSelection.accept(selectionOf(dto));
        });

        add(tools, foundInfo, tree);
        expand(tree);
    }

    private static Span colored(int v, String color) {
        Span s = new Span(String.valueOf(v));
        s.addClassNames(LumoUtility.FontSize.XSMALL);
        s.getStyle().set("color", v > 0 ? color : "var(--lumo-tertiary-text-color)");
        return s;
    }

    private Button rowMenu(HierarchyNodeDto dto) {
        Button b = new Button(VaadinIcon.ELLIPSIS_DOTS_V.create());
        b.addThemeVariants(ButtonVariant.LUMO_TERTIARY_INLINE, ButtonVariant.LUMO_SMALL);
        boolean virtual = dto.id() != null && (dto.id() == ALL_ID || dto.id() == UNASSIGNED_ID);
        b.setEnabled(!virtual);
        if (virtual) {
            b.setTooltipText("Системный узел — изменению не подлежит");
            return b;
        }
        ContextMenu menu = new ContextMenu(b);
        menu.setOpenOnClick(true);
        menu.addItem("Редактировать", e -> editNode(dto));
        menu.addItem("Переименовать", e -> renameNode(dto));
        menu.addItem("Удалить", e -> confirmDelete(dto));
        return b;
    }

    private void editNode(HierarchyNodeDto dto) {
        HierarchyNode node = hierarchyService.findById(dto.id()).orElse(null);
        if (node == null) {
            Notification.show("Узел не найден — обновите дерево");
            return;
        }
        new HierarchyNodeDialog(hierarchyService, this::reload).edit(node, node.getParent());
    }

    private void renameNode(HierarchyNodeDto dto) {
        HierarchyNode node = hierarchyService.findById(dto.id()).orElse(null);
        if (node == null) return;
        Dialog d = new Dialog();
        d.setHeaderTitle("Переименовать объект");
        TextField name = new TextField("Имя");
        name.setWidthFull();
        name.setValue(node.getName() != null ? node.getName() : "");
        Span path = new Span(dto.path());
        path.addClassNames(LumoUtility.FontSize.XSMALL, LumoUtility.TextColor.SECONDARY);
        Button ok = new Button("Сохранить", e -> {
            String v = name.getValue() == null ? "" : name.getValue().trim();
            if (v.isEmpty()) {
                Notification.show("Имя не может быть пустым");
                return;
            }
            try {
                node.setName(v);
                hierarchyService.save(node);
                d.close();
                reload();
                Notification.show("Переименовано", 2000, Notification.Position.BOTTOM_END);
            } catch (Exception ex) {
                Notification.show(ex.getMessage(), 4000, Notification.Position.MIDDLE);
            }
        });
        ok.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        d.add(new VerticalLayout(path, name));
        d.getFooter().add(new Button("Отмена", e -> d.close()), ok);
        d.open();
    }

    private void confirmDelete(HierarchyNodeDto dto) {
        HierarchyNode node = hierarchyService.findById(dto.id()).orElse(null);
        if (node == null) return;
        if (node.getChildren() != null && !node.getChildren().isEmpty()) {
            Notification.show("Нельзя удалить объект с дочерними объектами — сначала удалите вложенные",
                    5000, Notification.Position.MIDDLE);
            return;
        }
        int bound = countersOf(dto).total();
        ConfirmDialog c = new ConfirmDialog();
        c.setHeader("Удалить объект");
        c.setText("Объект: " + dto.path()
                + "\nПривязано тегов (с потомками): " + bound
                + "\n\nТеги НЕ удаляются — они перейдут в «Непривязанные (unsigned)».");
        c.setCancelable(true);
        c.setConfirmText("Удалить");
        c.setConfirmButtonTheme("error primary");
        c.addConfirmListener(e -> {
            try {
                int unbound = hierarchyService.deleteUnbindingTags(dto.id());
                reload();
                onSelection.accept(Selection.all());
                Notification.show("Объект удалён, отвязано тегов: " + unbound,
                        3000, Notification.Position.BOTTOM_END);
            } catch (Exception ex) {
                Notification.show(ex.getMessage(), 5000, Notification.Position.MIDDLE);
            }
        });
        c.open();
    }

    // ------------------------------------------------------------------
    // Данные
    // ------------------------------------------------------------------
    public void reload() {
        all = hierarchyService.findAllDtos();
        Map<Long, HierarchyNodeDto> ids = new HashMap<>();
        Map<Long, Long> parents = new HashMap<>();
        for (HierarchyNodeDto d : all) {
            ids.put(d.id(), d);
            if (d.parentId() != null) parents.put(d.id(), d.parentId());
        }
        byId = ids;
        parentOf = parents;
        subtreeCache.clear();
        applyFilter();
    }

    /** Полный путь узла для контекстной строки центральной панели. */
    public String pathOf(Long nodeId) {
        if (nodeId == null || nodeId == ALL_ID) return "Все объекты";
        if (nodeId == UNASSIGNED_ID) return "Непривязанные (unsigned)";
        HierarchyNodeDto d = byId.get(nodeId);
        return d != null ? d.path() : "Объект #" + nodeId;
    }

    public Long selectedNodeId() {
        HierarchyNodeDto dto = tree.asSingleSelect().getValue();
        return dto != null ? dto.id() : null;
    }

    /** Программный выбор узла (восстановление контекста после возврата панели). */
    public void selectNode(Long nodeId) {
        HierarchyNodeDto target = null;
        if (nodeId != null && nodeId == ALL_ID) target = allNode();
        else if (nodeId != null && nodeId == UNASSIGNED_ID) target = unassignedNode();
        else if (nodeId != null) target = byId.get(nodeId);
        suppressSelection = true;
        try {
            if (target != null) tree.select(target);
        } finally {
            suppressSelection = false;
        }
    }

    /**
     * Пересчёт счётчиков по снапшоту тегов.
     * Total включает Uncertain и «Нет данных»; Bad — только Quality.isBad().
     * Алармы — число тегов хотя бы с одним активным *.alarm-атрибутом.
     */
    public void updateCounters(List<Tag> snapshot) {
        Map<Long, int[]> agg = new HashMap<>();
        int[] un = new int[4];
        int[] total = new int[4];
        for (Tag t : snapshot) {
            var tv = tagRegistry.getTagValue(t.getId()).orElse(null);
            String q = tv != null ? tv.getQuality() : null;
            boolean good = q != null && Quality.of(q).isGood();
            boolean bad = q != null && Quality.of(q).isBad();
            boolean alarm = tv != null && hasActiveAlarm(tv.getAttributes());
            total[0]++;
            if (good) total[1]++;
            if (bad) total[2]++;
            if (alarm) total[3]++;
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
        Map<Long, Counters> out = new HashMap<>();
        agg.forEach((k, a) -> out.put(k, new Counters(a[0], a[1], a[2], a[3])));
        counters = out;
        unassignedCounters = new Counters(un[0], un[1], un[2], un[3]);
        allCounters = new Counters(total[0], total[1], total[2], total[3]);
    }

    /** Перерисовать колонки счётчиков (вызывается из poll-тика). */
    public void refreshCounters() {
        if (tree.getDataProvider() != null) tree.getDataProvider().refreshAll();
    }

    private Counters countersOf(HierarchyNodeDto d) {
        if (d.id() == null) return Counters.ZERO;
        if (d.id() == ALL_ID) return allCounters;
        if (d.id() == UNASSIGNED_ID) return unassignedCounters;
        return counters.getOrDefault(d.id(), Counters.ZERO);
    }

    private static boolean hasActiveAlarm(Map<String, Variant> attrs) {
        if (attrs == null || attrs.isEmpty()) return false;
        return attrs.entrySet().stream()
                .anyMatch(e -> e.getKey() != null && e.getKey().endsWith(".alarm")
                        && e.getValue() != null && e.getValue().asBoolean(false));
    }

    /** Id узла и всех потомков (кэш 5 с); includeSub=false → только сам узел. */
    public Set<Long> subtreeIds(Long nodeId, boolean includeSub) {
        if (nodeId == null || nodeId < 0) return Set.of();
        if (!includeSub) return Set.of(nodeId);
        long now = System.currentTimeMillis();
        CachedSubtree c = subtreeCache.get(nodeId);
        if (c != null && now - c.at() < SUBTREE_TTL_MS) return c.ids();
        Set<Long> ids;
        try {
            ids = new LinkedHashSet<>(nodeRepository.findSubtreeIds(nodeId));
        } catch (Exception e) {
            ids = Set.of(nodeId);
        }
        if (ids.isEmpty()) ids = Set.of(nodeId);
        subtreeCache.put(nodeId, new CachedSubtree(ids, now));
        return ids;
    }

    // ------------------------------------------------------------------
    private void applyFilter() {
        String f = search.getValue() == null ? "" : search.getValue().trim().toLowerCase();
        Set<Long> visible = new HashSet<>();
        int matched = 0;
        for (HierarchyNodeDto d : all) {
            boolean hit = f.isEmpty() || contains(d.name(), f)
                    || contains(d.node(), f) || contains(d.path(), f);
            if (!hit) continue;
            matched++;
            visible.add(d.id());
            Long p = parentOf.get(d.id());
            int guard = 0;
            while (p != null && guard++ < MAX_DEPTH && visible.add(p)) {
                p = parentOf.get(p);
            }
        }

        TreeData<HierarchyNodeDto> data = new TreeData<>();
        HierarchyNodeDto root = allNode();
        data.addRootItems(root);
        for (HierarchyNodeDto d : all) {
            if (!visible.contains(d.id())) continue;
            HierarchyNodeDto parent = d.parentId() != null ? byId.get(d.parentId()) : null;
            if (parent != null && visible.contains(parent.id())) {
                data.addItem(parent, d);
            } else {
                data.addItem(root, d);
            }
        }
        boolean showUn = f.isEmpty() || contains("непривязанные", f) || contains("unsigned", f);
        if (showUn) data.addItem(root, unassignedNode());

        Long keep = selectedNodeId();
        suppressSelection = true;
        try {
            tree.setDataProvider(new TreeDataProvider<>(data));
            tree.expandRecursively(List.of(root), 10);
            if (keep != null) selectNode(keep);
            else tree.select(root);
        } finally {
            suppressSelection = false;
        }
        foundInfo.setText(f.isEmpty()
                ? "Объектов: " + all.size() + " · непривязанных тегов: " + unassignedCounters.total()
                : "Найдено: " + matched + " (показаны с родителями)");
    }

    private static Selection selectionOf(HierarchyNodeDto dto) {
        if (dto.id() == null || dto.id() == ALL_ID) return Selection.all();
        if (dto.id() == UNASSIGNED_ID) return Selection.unassigned();
        return Selection.node(dto.id());
    }

    private static HierarchyNodeDto allNode() {
        return new HierarchyNodeDto(ALL_ID, null, "Все объекты", "all",
                "Весь парк тегов", null, -1, "Все объекты", "all");
    }

    private static HierarchyNodeDto unassignedNode() {
        return new HierarchyNodeDto(UNASSIGNED_ID, ALL_ID,
                "Непривязанные (unsigned)", "unsigned",
                "Теги без привязки к объекту", null, 999,
                "Непривязанные (unsigned)", "unsigned");
    }

    private static boolean contains(String s, String lower) {
        return s != null && s.toLowerCase().contains(lower);
    }
}