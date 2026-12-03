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
import com.vaadin.flow.component.grid.contextmenu.GridMenuItem;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.Hr;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.Icon;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.data.provider.ListDataProvider;
import com.vaadin.flow.data.renderer.LitRenderer;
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
        // п.4.3: строка контекста («ZPKT · показано 81 из 81») ВЫШЕ панели инструментов
        contextText.getElement().getClassList().add("opc-ctx");
        contextText.getStyle().set("display", "block").set("width", "100%")
                .set("padding", "3px 6px 0").set("flex", "none");
        add(contextText);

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

        // п.4.2: синий плюс создания тега — первым в панели быстрого доступа
        Button add = UiKit.iconBtn(VaadinIcon.PLUS, "Создать тег", ButtonVariant.LUMO_PRIMARY);
        add.addClickListener(e -> actions.create());
        Button edit = UiKit.iconBtn(VaadinIcon.EDIT, "Редактировать выбранный тег");
        edit.addClickListener(e -> {
            Tag t = selected();
            if (t != null) {
                actions.edit(t);
            }
        });
        Button trend = UiKit.iconBtn(VaadinIcon.CHART_TIMELINE, "Тренд (live) выбранного тега");
        trend.addClickListener(e -> {
            Tag t = selected();
            if (t != null) {
                actions.trend(t);
            }
        });

        Div row = new Div(add, edit, trend, search, qualityFilter,
                serverFilter, typeFilter, problemsOnly, includeSub);
        row.getElement().getClassList().add("opc-filters");
        row.getStyle().set("display", "flex").set("align-items", "center").set("gap", "5px")
                .set("flex-wrap", "nowrap").set("overflow-x", "auto")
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

        // п.2.7: каждая колонка тянется и сортируется кликом по заголовку
        grid.addColumn(Tag::getName).setHeader("Тег").setFlexGrow(2)
                .setResizable(true).setSortable(true)
                .setComparator(Comparator.comparing(Tag::getName,
                        Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)));
        grid.addColumn(TagRenderers.value(live)).setHeader("Значение · тренд")
                .setWidth("206px").setFlexGrow(0).setResizable(true).setSortable(true)
                .setComparator(Comparator.comparingDouble(t -> {
                    var st = live.state(t.getId());
                    if (st == null) {
                        return Double.NEGATIVE_INFINITY;
                    }
                    try {
                        return Double.parseDouble(st.value().replace(',', '.'));
                    } catch (Exception e) {
                        return Double.NEGATIVE_INFINITY;
                    }
                }));
        grid.addColumn(TagRenderers.quality(live)).setHeader("Качество")
                .setWidth("104px").setFlexGrow(0).setResizable(true).setSortable(true)
                .setComparator(Comparator.comparingInt(t -> {
                    var st = live.state(t.getId());
                    return st == null ? TagLiveStateStore.RANK_NONE : st.rank();
                }));
        // п.2.3: цветные чипы SIM/DEF/ALARM/ARM + ❄ FROZEN
        grid.addColumn(marksRenderer()).setHeader("Метки")
                .setWidth("150px").setFlexGrow(0).setResizable(true).setSortable(true)
                .setComparator(Comparator.comparing(t -> {
                    var st = live.state(t.getId());
                    return (Boolean.TRUE.equals(t.getEnabled()) ? "" : "0")
                            + (st == null ? "" : st.marks());
                }));
        grid.addColumn(t -> TagRenderers.ts(live, t)).setHeader("Обновл.")
                .setWidth("68px").setFlexGrow(0).setResizable(true).setSortable(true)
                .setComparator(Comparator.comparing(t -> {
                    var st = live.state(t.getId());
                    return st == null ? "" : st.ts();
                }));
        grid.addColumn(pathResolver::apply).setHeader("Объект").setFlexGrow(1)
                .setResizable(true).setSortable(true)
                .setComparator(Comparator.comparing(pathResolver::apply,
                        Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)))
                .setVisible(false);

        grid.setDataProvider(provider);
        // п.2.2: замороженная строка — синяя, приоритетнее alarm/error
        grid.setPartNameGenerator(this::rowPart);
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

        // п.2.5: меню с иконками, порядок: просмотр/правка/создать/копия/удаление,
        // затем тренд/история, затем разморозить/заморозить
        GridContextMenu<Tag> menu = grid.addContextMenu();
        menu.addItem(menuItem(VaadinIcon.EYE, "Просмотр"), e -> e.getItem().ifPresent(t -> {
            grid.select(t);
            onSelect.accept(t);
        }));
        menu.addItem(menuItem(VaadinIcon.EDIT, "Редактировать"),
                e -> e.getItem().ifPresent(actions::edit));
        menu.addItem(menuItem(VaadinIcon.PLUS, "Создать"), e -> actions.create());
        menu.addItem(menuItem(VaadinIcon.COPY, "Копировать"),
                e -> e.getItem().ifPresent(actions::copy));
        menu.addItem(menuItem(VaadinIcon.TRASH, "Удалить"),
                e -> e.getItem().ifPresent(actions::delete));
        menu.addComponent(new Hr());
        menu.addItem(menuItem(VaadinIcon.CHART_TIMELINE, "Тренд (live)"),
                e -> e.getItem().ifPresent(actions::trend));
        menu.addItem(menuItem(VaadinIcon.CHART, "История (БД)"),
                e -> e.getItem().ifPresent(actions::history));
        menu.addComponent(new Hr());
        GridMenuItem<Tag> unfreeze = menu.addItem(menuItem(VaadinIcon.CHECK_CIRCLE, "Разморозить"),
                e -> e.getItem().ifPresent(t -> actions.setEnabled(t, true)));
        GridMenuItem<Tag> freeze = menu.addItem(menuItem(VaadinIcon.FROWN_O, "Заморозить"),
                e -> e.getItem().ifPresent(t -> actions.setEnabled(t, false)));
//        menu.addItem(new Span()).setVisible(false);
        // доступность пунктов заморозки зависит от текущего состояния строки
        menu.addOpenedChangeListener(ev -> {
            Tag t = grid.asSingleSelect().getValue();
            boolean on = t != null && Boolean.TRUE.equals(t.getEnabled());
            unfreeze.setEnabled(t != null && !on);
            freeze.setEnabled(t != null && on);
        });
        add(grid);
    }
    /** п.2.3: цветные чипы меток. Lit-шаблон: видимость чипа управляется style-строкой. */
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

    /** п.2.2: замороженный тег подсвечивается синим независимо от качества/аларма. */
    private String rowPart(Tag t) {
        if (!Boolean.TRUE.equals(t.getEnabled())) {
            return "row-frozen";
        }
        return UiKit.rowPart(live, t);
    }

    /** Пункт контекстного меню: иконка + подпись, единый стиль. */
    private static HorizontalLayout menuItem(VaadinIcon icon, String label) {
        Icon i = icon.create();
        i.setSize("14px");
        Span s = new Span(label);
        HorizontalLayout h = new HorizontalLayout(i, s);
        h.getElement().getClassList().add("opc-menu-item");
        h.setPadding(false);
        h.setSpacing(false);
        h.setAlignItems(com.vaadin.flow.component.orderedlayout.FlexComponent.Alignment.CENTER);
        return h;
    }
    private void buildMoveRow() {
        moveTarget.setPlaceholder("Расположение");
        moveTarget.setClearButtonVisible(true);
        moveTarget.setItemLabelGenerator(MoveTarget::label);
        moveTarget.setEnabled(false);
        moveTarget.getStyle().set("flex", "1 1 auto").set("min-width", "0").set("width", "auto");
        // suppressMove: программная установка (syncMoveRow/setNodes) не должна
        // включать «Применить» — только реальный выбор пользователя.
        moveTarget.addValueChangeListener(e -> {
            if (suppressMove) {
                return;
            }
            applyMove.setEnabled(diffsFromSelection(e.getValue()) && actions.canEdit());
        });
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

    /** Скрыть/показать колонку «Объект». */
    public void showObjectColumn(boolean visible) {
        // ФИКС: getHeaderPartName() всегда null (часть CSS, не текст заголовка).
        // Сравниваем с текстом заголовка, заданным setHeader("Объект").
        grid.getColumns().stream()
                .filter(c -> "Объект".equals(c.getHeaderText()))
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
        // ФИКС: мутируем backing-коллекцию провайдера, а не копию
        provider.getItems().clear();
        provider.getItems().addAll(out);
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
            // Узел удалён вне этого экрана: синтетический пункт ОБЯЗАН попасть
            // в items — ComboBox.setValue с элементом вне data provider недопустим.
            cur = new MoveTarget(curId, curId == null ? "Непривязанные (unsigned)"
                    : "Объект #" + curId);
            List<MoveTarget> ext = new ArrayList<>(targets);
            ext.add(cur);
            suppressMove = true;
            try {
                moveTarget.setItems(ext);
            } finally {
                suppressMove = false;
            }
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
    /**
     * Пересобрать видимый набор, только если активен фильтр по состоянию
     * (качество / «только проблемные»). Вызывается из pump-тика после diff-а:
     * без фильтра строки обновляются точечно (refreshRows), с фильтром —
     * обязаны войти/выйти из выборки.
     */
    public void revalidateIfStateFiltered() {
        if (qualityFilter.getValue() != null || Boolean.TRUE.equals(problemsOnly.getValue())) {
            apply();
        }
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
