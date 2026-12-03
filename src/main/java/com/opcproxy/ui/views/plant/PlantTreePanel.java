package com.opcproxy.ui.views.plant;

import com.opcproxy.ui.components.UiKit;
import com.opcproxy.ui.dto.HierarchyNodeDto;
import com.opcproxy.persistence.enums.HierarchyNodeType;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.grid.GridVariant;
import com.vaadin.flow.component.grid.contextmenu.GridContextMenu;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.Hr;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.Icon;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.component.treegrid.TreeGrid;
import com.vaadin.flow.data.provider.hierarchy.TreeData;
import com.vaadin.flow.data.provider.hierarchy.TreeDataProvider;
import com.vaadin.flow.data.renderer.LitRenderer;
import com.vaadin.flow.data.value.ValueChangeMode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Левая панель «По структуре завода»: дерево объектов + счётчики состояния.
 *
 * <p>Что изменилось против прежней версии и почему это быстрее:
 * <ul>
 *   <li>модель строки — свой класс {@link Row}, а не {@code HierarchyNodeDto}:
 *       виртуальные узлы («Все объекты», «Непривязанные») больше не нужно
 *       собирать как DTO, а счётчики лежат рядом с узлом — в момент рендера
 *       не происходит ни одного поиска по карте;</li>
 *   <li>{@code TreeDataProvider} живёт один раз. Прежний код на каждое
 *       обновление делал {@code tree.setDataProvider(new TreeDataProvider<>(...))}
 *       плюс {@code expandRecursively(root, 64)} — полный перемонтаж дерева с
 *       потерей состояния. Теперь структура пересобирается только при смене
 *       набора узлов или фильтра;</li>
 *   <li>счётчики обновляются по подписи: если ни у одного узла ничего не
 *       изменилось, дерево не перерисовывается вообще (ноль сообщений
 *       клиенту);</li>
 *   <li>вместо четырёх {@code addComponentColumn} (по {@code Span} на колонку
 *       на каждую строку каждый такт) — одна колонка на {@link LitRenderer}
 *       с полосой Good/Bad;</li>
 *   <li>меню узла переехало в контекстное меню строки: минус 21 серверная
 *       кнопка и минус колонка «⋯».</li>
 * </ul>
 *
 * <p>Счётчики: «Всего» включает Uncertain и «Нет данных», «Bad» — только
 * {@code Quality.isBad()}; сводка и «Непривязанные» считаются из одного
 * снапшота, поэтому расхождений между ними нет.
 */
public final class PlantTreePanel extends Div {

    public static final long ALL_ID = -2L;
    public static final long UNASSIGNED_ID = -1L;
    private static final int MAX_DEPTH = 64;
    private static final int EXPAND_LEVELS = 2;

    /** Что выбрано: весь парк, конкретный узел, «непривязанные». */
    public enum Kind { ALL, NODE, UNASSIGNED }

    public record Sel(Kind kind, Long id) {
        public static Sel all() {
            return new Sel(Kind.ALL, ALL_ID);
        }

        public static Sel unassigned() {
            return new Sel(Kind.UNASSIGNED, UNASSIGNED_ID);
        }

        public static Sel node(long id) {
            return new Sel(Kind.NODE, id);
        }
    }

    /** Действия над узлом: экрану нужны HierarchyService и его диалоги. */
    public interface NodeActions {
        void addChild(Row row);
        void rename(Row row);
        void delete(Row row);
        void openEditor();
        /** п.4.5: создание узла по образцу выбранного. */
        void copy(Row row);
        /** п.4.4: экспорт тегов поддерева в CSV. */
        void exportCsv(Row row);
        /** п.4.4: импорт CSV с привязкой к выбранному узлу. */
        void importCsv(Row row);
        /** п.4.4: автоимпорт с DA-сервера с привязкой к узлу. */
        void autoImport(Row row);
    }

    /**
     * Узел дерева. Специально не record: счётчики мутируются на месте, а
     * {@link TreeData} требует equals/hashCode по идентичности.
     */
    public static final class Row {
        private final Long id;
        private final String name;
        private final String path;
        private final boolean category;
        private final HierarchyNodeDto dto;
        private int total;
        private int good;
        private int bad;
        private int alarms;
        private int barPct;

        Row(Long id, String name, String path, boolean category, HierarchyNodeDto dto) {
            this.id = id;
            this.name = name;
            this.path = path;
            this.category = category;
            this.dto = dto;
        }

        public Long id() {
            return id;
        }

        public String name() {
            return name;
        }

        public String path() {
            return path;
        }

        public boolean category() {
            return category;
        }

        public HierarchyNodeDto dto() {
            return dto;
        }

        public int total() {
            return total;
        }

        public int good() {
            return good;
        }

        public int bad() {
            return bad;
        }

        public int alarms() {
            return alarms;
        }

        void setCounts(int total, int good, int bad, int alarms) {
            this.total = total;
            this.good = good;
            this.bad = bad;
            this.alarms = alarms;
            this.barPct = total == 0 ? 0 : (int) Math.round(100.0 * (total - bad) / total);
        }

        long signature() {
            return ((long) total << 40) ^ ((long) good << 28) ^ ((long) bad << 16)
                    ^ (alarms & 0xffffL);
        }

        String tip() {
            String p = path != null ? path : name;
            return p + " · всего " + total + ", good " + good + ", bad " + bad
                    + ", алармов " + alarms;
        }
    }

    private static final String STATE_TEMPLATE = """
            <div style="display:flex;align-items:center;gap:5px;justify-content:flex-end" \\
                 title="${item.tip}">
              <span style="font:600 10px/14px var(--lumo-font-family);\\
            color:var(--lumo-tertiary-text-color)">${item.cnt}</span>
              <span style="position:relative;flex:none;width:44px;height:5px;border-radius:3px;\\
            background:var(--lumo-error-color-20pct);overflow:hidden;display:inline-block">
                <i style="position:absolute;top:0;bottom:0;left:0;width:${item.bar}%;\\
            background:var(--lumo-success-color);display:block"></i>
              </span>
              <span style="font:700 10px/14px var(--lumo-font-family);min-width:12px;\\
            text-align:right;color:${item.bc}">${item.bad}</span>
              <span style="font:700 10px/14px var(--lumo-font-family);min-width:12px;\\
            text-align:right;color:${item.ac}">${item.alm}</span>
            </div>""";

    private final TreeGrid<Row> tree = new TreeGrid<>();
    private final TreeData<Row> data = new TreeData<>();
    private final TextField search = new TextField();
    private final Checkbox showCategories = new Checkbox("Категории");
    private final Span summary = new Span();
    private final Map<Long, Row> byId = new LinkedHashMap<>();
    private final List<Row> flat = new ArrayList<>();
    private final Map<Long, Long> parentOf = new HashMap<>();

    private List<HierarchyNodeDto> nodes = List.of();
    private Consumer<Sel> onPick = s -> {
    };
    private NodeActions actions;
    private Sel selection = Sel.all();
    private boolean suppressSelection;
    private long countersSignature = -1L;
    private final Row rootRow = new Row(ALL_ID, "Все объекты", "Все объекты", false, null);
    private final Row unassignedRow =
            new Row(UNASSIGNED_ID, "Непривязанные", "Непривязанные (unsigned)", false, null);

    public PlantTreePanel() {
        getElement().getClassList().add("opc-tree-panel");
        setWidthFull();
        getStyle().set("display", "flex").set("flex-direction", "column").set("min-height", "0");
        search.setPlaceholder("Поиск по структуре…");
        search.setPrefixComponent(VaadinIcon.SEARCH.create());
        search.setClearButtonVisible(true);
        search.setValueChangeMode(ValueChangeMode.LAZY);
        search.setValueChangeTimeout(180);
        search.addValueChangeListener(e -> rebuild());
        showCategories.setValue(true);
        showCategories.setTooltipText("Категории — логические группы сигналов");
        showCategories.addValueChangeListener(e -> rebuild());
        Button editor = UiKit.iconBtn(VaadinIcon.SITEMAP, "Редактор структуры предприятия");
        editor.addClickListener(e -> {
            if (actions != null) {
                actions.openEditor();
            }
        });
        Div tools = new Div(search, showCategories, editor);
        tools.getElement().getClassList().add("opc-tree-tools");
        tools.getStyle().set("display", "flex").set("align-items", "center").set("gap", "6px")
                .set("padding", "5px 6px").set("flex", "none")
                .set("border-bottom", "1px solid var(--lumo-contrast-10pct)");
        search.getStyle().set("flex", "1 1 auto").set("min-width", "0");
        summary.getElement().getClassList().add("opc-micro");
        summary.getStyle().set("padding", "3px 8px 2px").set("flex", "none");

        tree.addThemeVariants(GridVariant.LUMO_COMPACT, GridVariant.LUMO_NO_BORDER);
        tree.getElement().getClassList().add("opc-grid");
        tree.setSizeFull();
        tree.getStyle().set("min-height", "0").set("flex", "1 1 auto");
        tree.setSelectionMode(TreeGrid.SelectionMode.SINGLE);
        // п.4.6: подсказка при наведении — описание узла из иерархии
        tree.addHierarchyColumn(Row::name)
                .setHeader("Объект").setFlexGrow(2).setResizable(true)
                .setTooltipGenerator(r -> r.dto() != null && r.dto().description() != null
                        && !r.dto().description().isBlank()
                        ? r.dto().description() : r.tip());
        // п.4.1: четыре числовых параметра, полоска убрана
        tree.addColumn(r -> r.total()).setHeader("Всего").setWidth("58px").setFlexGrow(0)
                .setResizable(true).setSortable(true)
                .setComparator(Comparator.comparingInt(Row::total));
        tree.addColumn(r -> r.good()).setHeader("Good").setWidth("58px").setFlexGrow(0)
                .setResizable(true).setSortable(true)
                .setComparator(Comparator.comparingInt(Row::good));
        tree.addColumn(r -> r.bad()).setHeader("Bad").setWidth("52px").setFlexGrow(0)
                .setResizable(true).setSortable(true)
                .setComparator(Comparator.comparingInt(Row::bad));
        tree.addColumn(r -> r.alarms()).setHeader("Алармы").setWidth("66px").setFlexGrow(0)
                .setResizable(true).setSortable(true)
                .setComparator(Comparator.comparingInt(Row::alarms));
        tree.asSingleSelect().addValueChangeListener(e -> {
            if (suppressSelection) {
                return;
            }
            Row r = e.getValue();
            if (r == null) {
                return;
            }
            selection = selOf(r);
            onPick.accept(selection);
        });
        tree.setDataProvider(new TreeDataProvider<>(data));
        buildContextMenu();
        add(tools, summary, tree);
        rebuild();
    }
    // ------------------------------------------------------------------
    // API экрана
    // ------------------------------------------------------------------

    public PlantTreePanel onPick(Consumer<Sel> onPick) {
        this.onPick = onPick == null ? s -> {
        } : onPick;
        return this;
    }

    public PlantTreePanel actions(NodeActions actions) {
        this.actions = actions;
        return this;
    }

    public Sel selection() {
        return selection;
    }

    public boolean categoriesVisible() {
        return !Boolean.FALSE.equals(showCategories.getValue());
    }

    /** Новый набор узлов -> перестройка структуры (единственный дорогой путь). */
    public void setNodes(List<HierarchyNodeDto> newNodes) {
        this.nodes = newNodes == null ? List.of() : List.copyOf(newNodes);
        rebuild();
    }

    /**
     * Пересчёт счётчиков по одному снапшоту.
     *
     * @param agg        узел -> [total, good, bad, alarms]
     * @param unassigned то же для «Непривязанных»
     * @param all        то же для корня
     */
    public void applyCounters(Map<Long, int[]> agg, int[] unassigned, int[] all) {
        for (Row r : flat) {
            int[] a = agg == null ? null : agg.get(r.id);
            r.setCounts(a == null ? 0 : a[0], a == null ? 0 : a[1],
                    a == null ? 0 : a[2], a == null ? 0 : a[3]);
        }
        rootRow.setCounts(at(all, 0), at(all, 1), at(all, 2), at(all, 3));
        unassignedRow.setCounts(at(unassigned, 0), at(unassigned, 1),
                at(unassigned, 2), at(unassigned, 3));

        long sig = 17L;
        for (Row r : flat) {
            sig = 31 * sig + r.signature();
        }
        sig = 31 * sig + rootRow.signature() + 7L * unassignedRow.signature();

        summary.setText("объектов " + flat.size()
                + " · тегов " + at(all, 0)
                + " · bad " + at(all, 2)
                + " · алармы " + at(all, 3)
                + " · непривязанных " + at(unassigned, 0));

        if (sig == countersSignature) {
            return;
        }
        countersSignature = sig;
        tree.getDataProvider().refreshAll();
    }

    /** Поддерево узла (по parent-карте, с защитой от цикла). */
    public Set<Long> subtreeIds(Long rootId) {
        Set<Long> out = new HashSet<>();
        if (rootId == null) {
            return out;
        }
        out.add(rootId);
        Map<Long, List<Long>> kids = new HashMap<>();
        parentOf.forEach((child, parent) ->
                kids.computeIfAbsent(parent, k -> new ArrayList<>()).add(child));
        List<Long> stack = new ArrayList<>();
        stack.add(rootId);
        int guard = 0;
        while (!stack.isEmpty() && guard++ < 10_000) {
            Long cur = stack.remove(stack.size() - 1);
            for (Long k : kids.getOrDefault(cur, List.of())) {
                if (out.add(k)) {
                    stack.add(k);
                }
            }
        }
        return out;
    }

    /** Программный выбор (сохранение контекста после диалогов и возвратов). */
    public void select(Sel sel) {
        Row target = sel == null ? rootRow : byId.get(sel.id());
        if (target == null) {
            target = rootRow;
        }
        suppressSelection = true;
        try {
            tree.select(target);
        } finally {
            suppressSelection = false;
        }
        selection = selOf(target);
    }

    public Row rowById(Long id) {
        return id == null ? null : byId.get(id);
    }

    // ------------------------------------------------------------------
    // Сборка структуры
    // ------------------------------------------------------------------

    private void rebuild() {
        String f = search.getValue() == null ? "" : search.getValue().trim().toLowerCase();
        boolean cats = categoriesVisible();

        byId.clear();
        flat.clear();
        parentOf.clear();
        countersSignature = -1L; // структура новая — подписи сравнивать нельзя

        Map<Long, Row> rows = new LinkedHashMap<>();
        for (HierarchyNodeDto d : nodes) {
            if (d.id() == null) {
                continue;
            }
            Row r = new Row(d.id(), d.name(), d.path(),
                    d.nodeType() == HierarchyNodeType.CATEGORY, d);
            rows.put(d.id(), r);
            byId.put(d.id(), r);
            if (d.parentId() != null) {
                parentOf.put(d.id(), d.parentId());
            }
        }
        byId.put(ALL_ID, rootRow);
        byId.put(UNASSIGNED_ID, unassignedRow);

        Set<Long> visible = new HashSet<>();
        for (Row r : rows.values()) {
            if (!cats && r.category) {
                continue;
            }
            if (!(f.isEmpty() || contains(r.name, f) || contains(r.path, f))) {
                continue;
            }
            visible.add(r.id);
            Long p = parentOf.get(r.id);
            int guard = 0;
            while (p != null && guard++ < MAX_DEPTH) {
                Row pr = rows.get(p);
                if (pr == null) {
                    break;
                }
                if (!(!cats && pr.category) && !visible.add(p)) {
                    break;
                }
                p = parentOf.get(p);
            }
        }

        data.clear();
        data.addRootItems(rootRow);
        List<Long> ids = new ArrayList<>(rows.keySet());
        ids.sort(Comparator.comparing((Long id) -> {
            Row r = rows.get(id);
            return r.path == null ? String.valueOf(r.name) : r.path;
        }));
        Map<Long, Row> attached = new HashMap<>();
        attached.put(ALL_ID, rootRow);
        for (Long id : ids) {
            if (!visible.contains(id)) {
                continue;
            }
            Row r = rows.get(id);
            flat.add(r);
            data.addItem(nearestAttached(r, rows, visible, attached, cats), r);
            attached.put(id, r);
        }
        if (f.isEmpty() || contains("непривяз", f) || contains("unsigned", f)) {
            data.addItem(rootRow, unassignedRow);
        }

        suppressSelection = true;
        try {
            tree.expandRecursively(List.of(rootRow), EXPAND_LEVELS);
            tree.getDataProvider().refreshAll();
            tree.select(byId.getOrDefault(selection.id(), rootRow));
        } finally {
            suppressSelection = false;
        }
        summary.setText((f.isEmpty() ? "" : "найдено " + visible.size() + " · ")
                + "объектов " + flat.size()
                + " · непривязанных тегов " + unassignedRow.total());
    }

    /** Родитель для вставки: ближайший предок, который уже в дереве. */
    private Row nearestAttached(Row r, Map<Long, Row> rows, Set<Long> visible,
                                Map<Long, Row> attached, boolean cats) {
        Long p = parentOf.get(r.id);
        int guard = 0;
        while (p != null && guard++ < MAX_DEPTH) {
            Row pr = rows.get(p);
            if (pr == null) {
                return rootRow;
            }
            boolean hiddenCat = !cats && pr.category;
            if (!hiddenCat && visible.contains(p)) {
                Row target = attached.get(p);
                if (target != null) {
                    return target;
                }
            }
            p = parentOf.get(p);
        }
        return rootRow;
    }

    private LitRenderer<Row> stateRenderer() {
        return LitRenderer.<Row>of(STATE_TEMPLATE)
                .withProperty("cnt", r -> r.total == 0 ? "" : String.valueOf(r.total))
                .withProperty("bad", r -> String.valueOf(r.bad))
                .withProperty("alm", r -> String.valueOf(r.alarms))
                .withProperty("bar", r -> r.barPct)
                .withProperty("tip", Row::tip)
                .withProperty("bc", r -> r.bad > 0
                        ? "var(--lumo-error-text-color)" : "var(--lumo-tertiary-text-color)")
                .withProperty("ac", r -> r.alarms > 0
                        ? "var(--lumo-error-text-color)" : "var(--lumo-tertiary-text-color)");
    }

    private void buildContextMenu() {
        GridContextMenu<Row> menu = tree.addContextMenu();
        menu.addItem(nodeItem(VaadinIcon.PLUS, "Создать дочерний"), e -> e.getItem()
                .ifPresent(r -> {
                    if (actions != null && !isVirtual(r)) {
                        actions.addChild(r);
                    }
                }));
        menu.addItem(nodeItem(VaadinIcon.EDIT, "Редактировать"), e -> e.getItem()
                .ifPresent(r -> {
                    if (actions != null && !isVirtual(r)) {
                        actions.rename(r);
                    }
                }));
        menu.addItem(nodeItem(VaadinIcon.COPY, "Копировать по образцу"), e -> e.getItem()
                .ifPresent(r -> {
                    if (actions != null && !isVirtual(r)) {
                        actions.copy(r);
                    }
                }));
        menu.addItem(nodeItem(VaadinIcon.TRASH, "Удалить"), e -> e.getItem()
                .ifPresent(r -> {
                    if (actions != null && !isVirtual(r)) {
                        actions.delete(r);
                    }
                }));
        menu.addComponent(new Hr());
        menu.addItem(nodeItem(VaadinIcon.DOWNLOAD, "Экспорт тегов в CSV"), e -> e.getItem()
                .ifPresent(r -> {
                    if (actions != null && !isVirtual(r)) {
                        actions.exportCsv(r);
                    }
                }));
        menu.addItem(nodeItem(VaadinIcon.UPLOAD, "Импорт тегов из CSV"), e -> e.getItem()
                .ifPresent(r -> {
                    if (actions != null && !isVirtual(r)) {
                        actions.importCsv(r);
                    }
                }));
        menu.addItem(nodeItem(VaadinIcon.MAGIC, "Автоимпорт с DA-сервера"), e -> e.getItem()
                .ifPresent(r -> {
                    if (actions != null && !isVirtual(r)) {
                        actions.autoImport(r);
                    }
                }));
        menu.addComponent(new Hr());
        menu.addItem(nodeItem(VaadinIcon.SITEMAP, "Редактор структуры"), e -> {
            if (actions != null) {
                actions.openEditor();
            }
        });
        menu.addItem(nodeItem(VaadinIcon.LAYOUT, "Показать все теги"), e -> {
            selection = Sel.all();
            select(Sel.all());
            onPick.accept(selection);
        });
    }

    private static HorizontalLayout nodeItem(VaadinIcon icon, String label) {
        Icon i = icon.create();
        i.setSize("14px");
        HorizontalLayout h = new HorizontalLayout(i, new Span(label));
        h.getElement().getClassList().add("opc-menu-item");
        h.setPadding(false);
        h.setSpacing(false);
        h.setAlignItems(FlexComponent.Alignment.CENTER);
        return h;
    }

    private static boolean isVirtual(Row r) {
        return r == null || r.id == null || r.id == ALL_ID || r.id == UNASSIGNED_ID;
    }

    private static Sel selOf(Row r) {
        if (r == null || r.id == null || r.id == ALL_ID) {
            return Sel.all();
        }
        if (r.id == UNASSIGNED_ID) {
            return Sel.unassigned();
        }
        return Sel.node(r.id);
    }

    private static int at(int[] a, int i) {
        return a == null || a.length <= i ? 0 : a[i];
    }

    private static boolean contains(String s, String lower) {
        return s != null && s.toLowerCase().contains(lower);
    }
}
