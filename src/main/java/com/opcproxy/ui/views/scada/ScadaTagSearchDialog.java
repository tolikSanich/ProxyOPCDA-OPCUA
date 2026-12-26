package com.opcproxy.ui.views.scada;

import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.ui.dto.HierarchyNodeDto;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.grid.GridVariant;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.data.value.ValueChangeMode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Поиск тега для привязки фигуры: завод/объект структуры, сервер, тип,
 * имя/ItemID/описание. Работает по уже загруженному каталогу конструктора —
 * ни одного запроса к БД на диалог (D5: реестр 7000 тегов не перечитываем).
 *
 * <p>Фильтр по объекту включает всё поддерево:选了 «НПС» — видны теги
 * всех вложенных установок. Карта tagId→nodeId приходит проекцией
 * TagRepository.findAllTagNodes(), поэтому LAZY-связь не трогается.
 */
public class ScadaTagSearchDialog extends Dialog {

    private static final long UNASSIGNED = -1L;

    private final List<Tag> catalog;
    private final List<HierarchyNodeDto> nodes;
    private final Map<Long, Long> tagNode;
    private final Map<Long, String> pathById = new HashMap<>();
    private final Map<Long, Long> parentOf = new HashMap<>();
    private final Consumer<Tag> onPick;

    private final TextField text = new TextField();
    private final ComboBox<String> serverBox = new ComboBox<>();
    private final ComboBox<HierarchyNodeDto> plantBox = new ComboBox<>();
    private final ComboBox<String> typeBox = new ComboBox<>();
    private final Grid<Tag> grid = new Grid<>();
    private final Span counter = new Span();
    private final Button ok = new Button("Выбрать", VaadinIcon.CHECK.create());

    public ScadaTagSearchDialog(List<Tag> catalog, List<HierarchyNodeDto> nodes,
                                Map<Long, Long> tagNode, Consumer<Tag> onPick) {
        this.catalog = catalog == null ? List.of() : catalog;
        this.nodes = nodes == null ? List.of() : nodes;
        this.tagNode = tagNode == null ? Map.of() : tagNode;
        this.onPick = onPick;

        for (HierarchyNodeDto d : this.nodes) {
            pathById.put(d.id(), d.path());
            if (d.parentId() != null) {
                parentOf.put(d.id(), d.parentId());
            }
        }

        setHeaderTitle("Поиск тега");
        setWidth("880px");
        setHeight("620px");
        setResizable(true);
        setDraggable(true);
        setCloseOnOutsideClick(false);
        compact(this);

        text.setPlaceholder("Имя / ItemID / описание…");
        text.setPrefixComponent(VaadinIcon.SEARCH.create());
        text.setClearButtonVisible(true);
        text.setValueChangeMode(ValueChangeMode.LAZY);
        text.setValueChangeTimeout(150);
        text.addValueChangeListener(e -> reload());
        text.setWidth("240px");

        Set<String> servers = new LinkedHashSet<>();
        Set<String> types = new LinkedHashSet<>();
        for (Tag t : this.catalog) {
            servers.add(serverOf(t));
            if (t.getDataType() != null) {
                types.add(t.getDataType().name());
            }
        }
        serverBox.setItems(servers.stream().sorted().toList());
        serverBox.setPlaceholder("Все серверы");
        serverBox.setClearButtonVisible(true);
        serverBox.setWidth("190px");
        serverBox.addValueChangeListener(e -> reload());

        List<HierarchyNodeDto> plantItems = new ArrayList<>();
        plantItems.add(new HierarchyNodeDto(UNASSIGNED, null, "Непривязанные (unsigned)",
                "unsigned", null, null, 999, "Непривязанные (unsigned)", "unsigned"));
        plantItems.addAll(this.nodes);
        plantBox.setItems(plantItems);
        plantBox.setItemLabelGenerator(d -> d.id() != null && d.id() == UNASSIGNED
                ? "Непривязанные (unsigned)" : d.path());
        plantBox.setPlaceholder("Весь завод");
        plantBox.setClearButtonVisible(true);
        plantBox.setWidth("230px");
        plantBox.addValueChangeListener(e -> reload());

        typeBox.setItems(types.stream().sorted().toList());
        typeBox.setPlaceholder("Все типы");
        typeBox.setClearButtonVisible(true);
        typeBox.setWidth("120px");
        typeBox.addValueChangeListener(e -> reload());

        Button reset = new Button("Сбросить", VaadinIcon.ERASER.create(), e -> {
            text.clear();
            serverBox.clear();
            plantBox.clear();
            typeBox.clear();
            reload();
        });
        reset.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);

        HorizontalLayout filters = new HorizontalLayout(text, serverBox, plantBox, typeBox, reset);
        filters.setWidthFull();
        filters.setPadding(false);
        filters.setAlignItems(FlexComponent.Alignment.END);
        filters.getStyle().set("gap", "6px").set("flex-wrap", "wrap");

        grid.addThemeVariants(GridVariant.LUMO_COMPACT, GridVariant.LUMO_ROW_STRIPES);
        grid.setSizeFull();
        grid.setSelectionMode(Grid.SelectionMode.SINGLE);
        grid.addColumn(Tag::getName).setHeader("Тег").setFlexGrow(2).setResizable(true);
        grid.addColumn(ScadaTagSearchDialog::serverOf).setHeader("Сервер").setFlexGrow(1).setResizable(true);
        grid.addColumn(t -> nz(t.getSourceItemId())).setHeader("ItemID").setFlexGrow(2).setResizable(true);
        grid.addColumn(t -> t.getDataType() == null ? "—" : t.getDataType().name())
                .setHeader("Тип").setWidth("90px").setFlexGrow(0);
        grid.addColumn(this::pathOf).setHeader("Объект структуры").setFlexGrow(2).setResizable(true);
        grid.addColumn(t -> nz(t.getDescription())).setHeader("Описание").setFlexGrow(2);
        grid.setEmptyStateText("Ничего не найдено — ослабьте фильтры");
        grid.asSingleSelect().addValueChangeListener(e -> ok.setEnabled(e.getValue() != null));
        grid.addItemDoubleClickListener(e -> accept(e.getItem()));

        counter.getStyle().set("font-size", "11px")
                .set("color", "var(--lumo-secondary-text-color)");

        ok.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        ok.setEnabled(false);
        ok.addClickListener(e -> accept(grid.asSingleSelect().getValue()));

        VerticalLayout body = new VerticalLayout(filters, counter, grid);
        body.setPadding(false);
        body.setSpacing(false);
        body.setSizeFull();
        body.expand(grid);
        add(body);
        getFooter().add(new Button("Отмена", e -> close()), ok);
        reload();
    }

    private void accept(Tag t) {
        if (t == null) {
            return;
        }
        onPick.accept(t);
        close();
    }

    private void reload() {
        String q = text.getValue() == null ? "" : text.getValue().trim().toLowerCase(Locale.ROOT);
        String srv = serverBox.getValue();
        String type = typeBox.getValue();
        HierarchyNodeDto plant = plantBox.getValue();
        Set<Long> subtree = null;
        if (plant != null && plant.id() != null && plant.id() != UNASSIGNED) {
            subtree = subtreeOf(plant.id());
        }
        List<Tag> out = new ArrayList<>();
        for (Tag t : catalog) {
            if (srv != null && !srv.equals(serverOf(t))) {
                continue;
            }
            if (type != null && (t.getDataType() == null || !type.equals(t.getDataType().name()))) {
                continue;
            }
            Long nid = tagNode.get(t.getId());
            if (plant != null && plant.id() != null) {
                if (plant.id() == UNASSIGNED) {
                    if (nid != null) {
                        continue;
                    }
                } else if (nid == null || !subtree.contains(nid)) {
                    continue;
                }
            }
            if (!q.isEmpty()
                    && !contains(t.getName(), q)
                    && !contains(t.getSourceItemId(), q)
                    && !contains(t.getDescription(), q)) {
                continue;
            }
            out.add(t);
        }
        out.sort(Comparator.comparing(Tag::getName,
                Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)));
        grid.setItems(out);
        counter.setText("Найдено " + out.size() + " из " + catalog.size()
                + " · двойной клик по строке — выбрать");
        ok.setEnabled(false);
    }

    private Set<Long> subtreeOf(Long root) {
        Set<Long> out = new HashSet<>();
        out.add(root);
        boolean grew = true;
        int guard = 0;
        while (grew && guard++ < 64) {
            grew = false;
            for (Map.Entry<Long, Long> e : parentOf.entrySet()) {
                if (out.contains(e.getValue()) && out.add(e.getKey())) {
                    grew = true;
                }
            }
        }
        return out;
    }

    private String pathOf(Tag t) {
        Long nid = tagNode.get(t.getId());
        if (nid == null) {
            return "Непривязанные";
        }
        return pathById.getOrDefault(nid, "Объект #" + nid);
    }

    private static String serverOf(Tag t) {
        if (t.getConnection() != null && t.getConnection().getName() != null) {
            return t.getConnection().getName();
        }
        return t.getSourceType() == null ? "—" : t.getSourceType().name();
    }

    private static boolean contains(String s, String lower) {
        return s != null && s.toLowerCase(Locale.ROOT).contains(lower);
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    /** Компактная тема: метрики Lumo уменьшаются в пределах диалога. */
    static void compact(Component c) {
        c.getElement().getStyle()
                .set("--lumo-size-xs", "18px")
                .set("--lumo-size-s", "22px")
                .set("--lumo-size-m", "26px")
                .set("--lumo-size-l", "30px")
                .set("--lumo-font-size-xs", "11px")
                .set("--lumo-font-size-s", "12px")
                .set("--lumo-font-size-m", "13px")
                .set("--lumo-space-xs", "2px")
                .set("--lumo-space-s", "5px")
                .set("--lumo-space-m", "8px")
                .set("--lumo-border-radius-m", "6px");
    }
}