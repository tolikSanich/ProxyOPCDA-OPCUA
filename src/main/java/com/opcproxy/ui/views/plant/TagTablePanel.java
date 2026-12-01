package com.opcproxy.ui.views.plant;

import com.opcproxy.persistence.entity.OpcDaConnection;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.enums.DataType;
import com.opcproxy.ui.components.TagRenderers;
import com.opcproxy.ui.components.UiKit;
import com.opcproxy.ui.dto.HierarchyNodeDto;
import com.opcproxy.ui.live.TagLiveStateStore;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.grid.GridVariant;
import com.vaadin.flow.component.grid.contextmenu.GridContextMenu;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.Hr;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.data.provider.ListDataProvider;
import com.vaadin.flow.data.value.ValueChangeMode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Центральная панель: таблица тегов выбранной ветви + фильтры + строка
 * перемещения.
 *
 * <p>Почему таблица больше не «подтормаживает»:
 * <ul>
 *   <li>ни одной {@code addComponentColumn} в горячих колонках — значение,
 *       качество и метки рисуются {@link com.vaadin.flow.data.renderer.LitRenderer},
 *       то есть шаблоном на клиенте;</li>
 *   <li>{@code ListDataProvider} создаётся один раз, содержимое меняется на
 *       месте — скролл, фокус и выделение не сбрасываются (в отличие от
 *       {@code grid.setItems(...)} в прежнем {@code reloadTags()});</li>
 *   <li>данные ячейки берутся из {@link TagLiveStateStore}: во время рендера
 *       нет ни похода в реестр, ни разбора JSON атрибутов;</li>
 *   <li>фильтры работают по загруженному снапшоту и не дёргают БД.</li>
 * </ul>
 */
public final class TagTablePanel extends Div {

    /** Команды таблицы — реализует экран (ему нужны сервисы и диалоги). */
    public interface Actions {
        boolean canEdit();

        void create();

        void edit(Tag tag);

        void copy(Tag tag);

        void delete(Tag tag);

        void setEnabled(Tag tag, boolean enabled);

        /** Ретроспектива из БД (штатный HistoryChartDialog). */
        void history(Tag tag);

        /** Живой тренд из буфера — открывается мгновенно. */
        void trend(Tag tag);

        void move(Tag tag, Long targetNodeId);

        void bulkMove();
    }

    /** Пункт списка «Расположение»: null id = снять привязку. */
    public record MoveTarget(Long id, String label) {
    }

    private static final String NO_SPARK = "none";

    private final Grid<Tag> grid = new Grid<>();
    private final ListDataProvider<Tag> provider = new ListDataProvider<>(new ArrayList<>());
    private final Map<Long, Tag> byId = new HashMap<>();

    private final TextField search = new TextField();
    private final ComboBox<String> qualityFilter = new ComboBox<>();
    private final ComboBox<OpcDaConnection> serverFilter = new ComboBox<>();
    private final ComboBox<DataType> typeFilter = new ComboBox<>();
    private final Checkbox problemsOnly = new Checkbox("Только проблемные");
    private final Checkbox includeSub = new Checkbox("Вложенные");

    private final ComboBox<MoveTarget> moveTarget = new ComboBox<>();
    private final Button applyMove = new Button("Применить");
    private final Button bulkMove = new Button("Массовое…");
    private final Div moveRow = new Div();
    private final Span contextText = new Span();

    private final TagLiveStateStore live;
    private Actions actions = new NoActions();
    private Consumer<Tag> onSelect = t -> {
    };
    private Function<Tag, String> pathResolver = t -> "";

    private List<Tag> scoped = List.of();
    private List<MoveTarget> targets = List.of();
    private String contextLabel = "Все объекты";
    private boolean suppressMove;
    private boolean selectionGuard;

    public TagTablePanel(TagLiveStateStore live) {
        this.live = live;
        getElement().getClassList().add("opc-table-panel");
        setWidthFull();
        getStyle().set("display", "flex").set("flex-direction", "column").set("min-height", "0");
        buildFilters();
        buildGrid();
        buildMoveRow();
    }

    // ------------------------------------------------------------------
    // Разметка
    // ------------------------------------------------------------------

    private void buildFilters() {
        search.setPlaceholder("Тег / ItemID / описание…");
        search.setPrefixComponent(VaadinIcon.SEARCH.create());
        search.setClearButtonVisible(true);
        search.setValueChangeMode(ValueChangeMode.LAZY);
        search.setValueChangeTimeout(180);
        search.addValueChangeListener(e -> apply());
        search.getStyle().set("width", "190px").set("flex", "1 1 auto").set("min-width", "110px");

        qualityFilter.setPlaceholder("Качество");
        qualityFilter.setClearButtonVisible(true);
        qualityFilter.setItems("Good", "Uncertain", "Bad", "Нет данных");
        qualityFilter.getStyle().set("width", "116px").set("flex", "none");
        qualityFilter.addValueChangeListener(e -> apply());

        serverFilter.setPlaceholder("Сервер");
        serverFilter.setClearButtonVisible(true);
        serverFilter.setItemLabelGenerator(OpcDaConnection::getName);
        serverFilter.getStyle().set("width", "140px").set("flex", "none");
        serverFilter.addValueChangeListener(e -> apply());

        typeFilter.setPlaceholder("Тип");
        typeFilter.setClearButtonVisible(true);
        typeFilter.setItems(DataType.values());
        typeFilter.setItemLabelGenerator(Enum::name);
        typeFilter.getStyle().set("width", "104px").set("flex", "none");
        typeFilter.addValueChangeListener(e -> apply());

        problemsOnly.getStyle().set("font-size", "11px").set("flex", "none");
        problemsOnly.addValueChangeListener(e -> apply());
        includeSub.setValue(true);
        includeSub.setTooltipText("Показывать теги всех вложенных объектов");
        includeSub.getStyle().set("font-size", "11px").set("flex", "none");

        contextText.getElement().getClassList().add("opc-ctx");
        contextText.getStyle().set("min-width", "0").set("flex", "1 1 180px");

        Button add = UiKit.iconBtn(VaadinIcon.PLUS, "Создать тег", ButtonVariant.LUMO_PRIMARY);
        add.addClickListener(e -> actions.create());
        Button edit = UiKit.iconBtn(VaadinIcon.EDIT, "Редактировать выбранный тег");
        edit.addClickListener(e -> {
            Tag t = selected();
            if (t != null) {
                actions.edit(t);
            }
        });
        Button trend = UiKit.iconBtn(VaadinIcon.INFO, "Живой тренд выбранного тега");
        trend.setTooltipText("Тренд из памяти процесса — без запроса к БД");
        trend.addClickListener(e -> {
            Tag t = selected();
            if (t != null) {
                actions.trend(t);
            }
        });

        Div row = new Div(contextText, add, edit, trend, search, qualityFilter,
                serverFilter, typeFilter, problemsOnly, includeSub);
        row.getElement().getClassList().add("opc-filters");
        row.getStyle()
                .set("display", "flex")
                .set("align-items", "center")
                .set("gap", "5px")
                .set("flex-wrap", "nowrap")
                .set("overflow-x", "auto")
                .set("padding", "4px 6px")
                .set("border-bottom", "1px solid var(--lumo-contrast-10pct)")
                .set("flex", "none");
        add(row);
    }

    private void buildGrid() {
        grid.setSizeFull();
        grid.getStyle().set("min-height", "0").set("flex", "1 1 auto");
        grid.addThemeVariants(GridVariant.LUMO_COMPACT, GridVariant.LUMO_ROW_STRIPES);
        grid.getElement().getClassList().add("opc-grid");
        grid.setSelectionMode(Grid.SelectionMode.SINGLE);
        grid.setColumnReorderingAllowed(true);

        grid.addColumn(Tag::getName).setHeader("Тег").setFlexGrow(2)
                .setSortable(true).setResizable(true);
        grid.addColumn(TagRenderers.value(live)).setHeader("Значение · тренд")
                .setWidth("206px").setFlexGrow(0);
        grid.addColumn(TagRenderers.quality(live)).setHeader("Качество")
                .setWidth("104px").setFlexGrow(0);
        grid.addColumn(TagRenderers.marks(live)).setHeader("Метки")
                .setWidth("92px").setFlexGrow(0);
        grid.addColumn(t -> TagRenderers.ts(live, t)).setHeader("Обновл.")
                .setWidth("68px").setFlexGrow(0);
        grid.addColumn(pathResolver::apply).setHeader("Объект").setFlexGrow(1)
                .setResizable(true).setVisible(false);

        grid.setDataProvider(provider);
        grid.setPartNameGenerator(t -> UiKit.rowPart(live, t));
        grid.asSingleSelect().addValueChangeListener(e -> {
            if (selectionGuard) {
                return;
            }
            Tag t = e.getValue();
            syncMoveRow(t);
            onSelect.accept(t);
        });
        grid.addItemDoubleClickListener(e -> {
            if (e.getItem() != null) {
                actions.trend(e.getItem());
            }
        });

        GridContextMenu<Tag> menu = grid.addContextMenu();
        menu.addItem("Открыть карточку", e -> e.getItem().ifPresent(t -> {
            grid.select(t);
            onSelect.accept(t);
        }));
        menu.addItem("Тренд (живой)", e -> e.getItem().ifPresent(actions::trend));
        menu.addItem("История (БД)", e -> e.getItem().ifPresent(actions::history));
        menu.addComponent(new Hr());
        menu.addItem("Редактировать", e -> e.getItem().ifPresent(actions::edit));
        menu.addItem("Копировать", e -> e.getItem().ifPresent(actions::copy));
        menu.addItem("Удалить", e -> e.getItem().ifPresent(actions::delete));
        menu.addComponent(new Hr());
        menu.addItem("Включить", e -> e.getItem().ifPresent(t -> actions.setEnabled(t, true)));
        menu.addItem("Выключить", e -> e.getItem().ifPresent(t -> actions.setEnabled(t, false)));

        add(grid);
    }

    private void buildMoveRow() {
        moveTarget.setPlaceholder("Расположение");
        moveTarget.setClearButtonVisible(true);
        moveTarget.setItemLabelGenerator(MoveTarget::label);
        moveTarget.setEnabled(false);
        moveTarget.getStyle().set("flex", "1 1 auto").set("min-width", "0").set("width", "auto");
        moveTarget.addValueChangeListener(e -> applyMove
                .setEnabled(diffsFromSelection(e.getValue()) && actions.canEdit()));

        applyMove.getElement().getStyle().set("font-size", "11px").set("height", "24px");
        applyMove.setEnabled(false);
        applyMove.addClickListener(e -> {
            Tag t = selected();
            if (t == null) {
                return;
            }
            MoveTarget chosen = moveTarget.getValue();
            actions.move(t, chosen == null ? null : chosen.id());
        });
        bulkMove.getElement().getStyle().set("font-size", "11px").set("height", "24px");
        bulkMove.addClickListener(e -> actions.bulkMove());

        Span hint = UiKit.micro("перемещение");
        moveRow.getElement().getClassList().add("opc-move-row");
        moveRow.getStyle()
                .set("display", "flex")
                .set("align-items", "center")
                .set("gap", "5px")
                .set("padding", "3px 6px")
                .set("border-top", "1px solid var(--lumo-contrast-10pct)")
                .set("background", "var(--lumo-contrast-5pct)")
                .set("flex", "none");
        moveRow.add(hint, moveTarget, applyMove, bulkMove);
        moveRow.setVisible(false);
        add(moveRow);
    }

    // ------------------------------------------------------------------
    // Данные
    // ------------------------------------------------------------------

    public TagTablePanel actions(Actions a) {
        this.actions = a == null ? new NoActions() : a;
        return this;
    }

    public TagTablePanel onSelect(Consumer<Tag> onSelect) {
        this.onSelect = onSelect == null ? t -> {
        } : onSelect;
        return this;
    }

    public TagTablePanel pathResolver(Function<Tag, String> r) {
        if (r != null) {
            this.pathResolver = r;
        }
        return this;
    }

    /** Фильтр «вложенные»: экрану нужно пересчитать scope. */
    public boolean includeSub() {
        return !Boolean.FALSE.equals(includeSub.getValue());
    }

    public void onIncludeSubChange(Runnable r) {
        includeSub.addValueChangeListener(e -> r.run());
    }

    public void setServers(List<OpcDaConnection> servers) {
        serverFilter.setItems(servers == null ? List.of() : servers);
    }

    /** Список расположений: пересобирается только при изменении структуры. */
    public void setNodes(List<HierarchyNodeDto> nodes) {
        List<MoveTarget> list = new ArrayList<>();
        list.add(new MoveTarget(null, "Непривязанные (unsigned)"));
        if (nodes != null) {
            for (HierarchyNodeDto d : nodes) {
                if (d != null && d.id() != null) {
                    list.add(new MoveTarget(d.id(), d.path() == null ? d.name() : d.path()));
                }
            }
        }
        this.targets = list;
        Long keep = moveTarget.getValue() != null ? moveTarget.getValue().id() : null;
        suppressMove = true;
        try {
            moveTarget.setItems(list);
            if (keep != null) {
                list.stream().filter(t -> keep.equals(t.id())).findFirst()
                        .ifPresentOrElse(moveTarget::setValue, moveTarget::clear);
            }
        } finally {
            suppressMove = false;
        }
        syncMoveRow(selected());
    }

    /**
     * Положить список тегоов выбранной ветви; панель сама применит свои
     * фильтры и пересчитает подпись «показано X из Y».
     */
    public void setRows(List<Tag> scoped, String label) {
        this.scoped = scoped == null ? List.of() : scoped;
        if (label != null && !label.isEmpty()) {
            this.contextLabel = label;
        }
        apply();
    }

    /** Точечная перерисовка изменившихся строк (из pump-тика). */
    public void refreshRows(Iterable<Long> changedIds) {
        if (changedIds == null) {
            return;
        }
        int n = 0;
        for (Long id : changedIds) {
            Tag t = id == null ? null : byId.get(id);
            if (t != null) {
                provider.refreshItem(t);
                if (++n >= 400) {
                    break; // шквал изменений: 400 строк за пакет хватает с запасом
                }
            }
        }
    }

    /** Пересчитать подписи/видимый набор, не трогая содержимое (после diff-а). */
    public void revalidate() {
        apply();
    }

    public List<Tag> shownRows() {
        return new ArrayList<>(provider.getItems());
    }

    public int shown() {
        return provider.getItems().size();
    }

    public Tag selected() {
        return grid.asSingleSelect().getValue();
    }

    public void select(Tag t) {
        selectionGuard = true;
        try {
            if (t == null) {
                grid.deselectAll();
            } else {
                grid.select(t);
            }
        } finally {
            selectionGuard = false;
        }
        syncMoveRow(t);
    }

    /** Скрыть/показать колонку «Объект» (нужна при выборе корня «Все объекты»). */
    public void showObjectColumn(boolean visible) {
        grid.getColumns().stream()
                //TODO:проверить фильтр равенство
                .filter(c -> "Объект".equals(c.getHeaderPartName()))
                .forEach(c -> c.setVisible(visible));
    }

    private void apply() {
        String f = search.getValue() == null ? "" : search.getValue().trim().toLowerCase();
        OpcDaConnection srv = serverFilter.getValue();
        DataType type = typeFilter.getValue();
        String q = qualityFilter.getValue();
        boolean problems = Boolean.TRUE.equals(problemsOnly.getValue());

        List<Tag> out = new ArrayList<>(scoped.size());
        for (Tag t : scoped) {
            if (!f.isEmpty() && !(contains(t.getName(), f) || contains(t.getSourceItemId(), f)
                    || contains(t.getDescription(), f))) {
                continue;
            }
            if (srv != null && (t.getConnection() == null
                    || !Objects.equals(srv.getId(), t.getConnection().getId()))) {
                continue;
            }
            if (type != null && type != t.getDataType()) {
                continue;
            }
            var st = live.state(t.getId());
            if (q != null) {
                String label = st == null ? "Нет данных" : st.quality();
                if (!q.equals(label)) {
                    continue;
                }
            }
            if (problems && st != null && st.rank() == TagLiveStateStore.RANK_GOOD) {
                continue;
            }
            out.add(t);
        }
        out.sort(Comparator.comparing(Tag::getId,
                Comparator.nullsLast(Comparator.naturalOrder())));

        byId.clear();
        for (Tag t : out) {
            if (t.getId() != null) {
                byId.put(t.getId(), t);
            }
        }
        List<Tag> items = new ArrayList<>(provider.getItems());
        items.clear();
        items.addAll(out);
        provider.refreshAll();
        contextText.setText(contextLabel + " · показано " + out.size() + " из " + scoped.size());
        contextText.getElement().setAttribute("title", contextLabel);
    }

    private void syncMoveRow(Tag t) {
        if (t == null) {
            moveRow.setVisible(false);
            suppressMove = true;
            try {
                moveTarget.clear();
            } finally {
                suppressMove = false;
            }
            applyMove.setEnabled(false);
            return;
        }
        moveRow.setVisible(true);
        Long curId = t.getHierarchyNode() != null ? t.getHierarchyNode().getId() : null;
        MoveTarget cur = null;
        for (MoveTarget mt : targets) {
            if (Objects.equals(mt.id(), curId)) {
                cur = mt;
                break;
            }
        }
        if (cur == null) {
            cur = new MoveTarget(curId, curId == null ? "Непривязанные (unsigned)"
                    : "Объект #" + curId);
        }
        MoveTarget toSet = cur;
        suppressMove = true;
        try {
            moveTarget.setValue(toSet);
        } finally {
            suppressMove = false;
        }
        moveTarget.setEnabled(actions.canEdit());
        applyMove.setEnabled(false);
    }

    private boolean diffsFromSelection(MoveTarget chosen) {
        Tag t = selected();
        if (t == null) {
            return false;
        }
        Long cur = t.getHierarchyNode() != null ? t.getHierarchyNode().getId() : null;
        Long next = chosen == null ? null : chosen.id();
        return !Objects.equals(cur, next);
    }

    private static boolean contains(String s, String lower) {
        return s != null && s.toLowerCase().contains(lower);
    }

    /** Не используется: константа оставлена для совместимости сигнатур рендеров. */
    static String noSpark() {
        return NO_SPARK;
    }

    /** Заглушка, если экран не передал команды (режим «только просмотр»). */
    private static final class NoActions implements Actions {
        @Override
        public boolean canEdit() {
            return false;
        }

        @Override
        public void create() {
        }

        @Override
        public void edit(Tag tag) {
        }

        @Override
        public void copy(Tag tag) {
        }

        @Override
        public void delete(Tag tag) {
        }

        @Override
        public void setEnabled(Tag tag, boolean enabled) {
        }

        @Override
        public void history(Tag tag) {
        }

        @Override
        public void trend(Tag tag) {
        }

        @Override
        public void move(Tag tag, Long targetNodeId) {
        }

        @Override
        public void bulkMove() {
        }
    }
}
