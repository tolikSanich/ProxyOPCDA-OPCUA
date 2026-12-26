package com.opcproxy.ui.views.scada;

import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.scada.model.RuleConditionType;
import com.opcproxy.scada.model.ScadaShapeDto;
import com.opcproxy.scada.model.ShapeBindingRuleDto;
import com.opcproxy.scada.model.SoundType;
import com.opcproxy.scada.model.TargetPart;
import com.opcproxy.ui.dto.HierarchyNodeDto;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.HasSize;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.grid.GridVariant;
import com.vaadin.flow.component.grid.contextmenu.GridContextMenu;
import com.vaadin.flow.component.grid.contextmenu.GridMenuItem;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.Hr;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.Icon;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.IntegerField;
import com.vaadin.flow.component.textfield.NumberField;
import com.vaadin.flow.component.textfield.TextField;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Инспектор фигуры: геометрия, подпись, цвета и таблица правил.
 *
 * <p>Компактная тема и перетаскивание за заголовок (setDraggable) — форма
 * не перекрывает фигуру, за которой ведётся работа. Геометрия собрана
 *自适应-сеткой: поля не выпадают за край на узком окне.
 *
 * <p>Каталог тегов передаётся СНАРУЖИ и грузится один раз на сессию
 * конструктора (D5). Карта tagId→nodeId позволяет автозаполнять
 * «Объект структуры» от выбранного тега без LAZY-обращения.
 *
 * <p>Разнотипные наборы контролов типизируются HasSize[], а не var+List.of:
 * LUB-интерсекция generics даёт «HasValue cannot be inherited…».
 */
public class ScadaShapeEditorDialog extends Dialog {

    private final ScadaShapeDto shape;
    private final List<Tag> catalog;
    private final List<HierarchyNodeDto> nodes;
    private final Set<String> categories;
    private final Map<Long, Long> tagNode;
    private final Consumer<ScadaShapeDto> onSave;
    private final Consumer<SoundType> soundPreview;

    private final TextField label = new TextField("Позиция (подпись)");
    private final TextField tooltip = new TextField("Наименование (подсказка)");
    private final IntegerField x = new IntegerField("X");
    private final IntegerField y = new IntegerField("Y");
    private final IntegerField w = new IntegerField("Ширина");
    private final IntegerField h = new IntegerField("Высота");
    private final IntegerField z = new IntegerField("Слой");
    private final NumberField strokeWidth = new NumberField("Толщина рамки");
    private final TextField nav = new TextField("Переход на экран (код)");
    private final Checkbox live = new Checkbox("Показывать живое значение");
    private final ComboBox<Tag> primary = new ComboBox<>("Основной тег (live)");
    private final ScadaColorField fill;
    private final ScadaColorField stroke;

    private final List<ShapeBindingRuleDto> rules = new ArrayList<>();
    private final Grid<ShapeBindingRuleDto> grid = new Grid<>();
    private final Span rulesCount = new Span();
    private boolean nodeAutoGuard;

    public ScadaShapeEditorDialog(ScadaShapeDto shape, List<Tag> catalog,
                                  List<HierarchyNodeDto> nodes, Set<String> categories,
                                  Map<Long, Long> tagNode,
                                  Consumer<ScadaShapeDto> onSave,
                                  Consumer<SoundType> soundPreview) {
        this.shape = shape;
        this.catalog = catalog == null ? List.of() : catalog;
        this.nodes = nodes == null ? List.of() : nodes;
        this.categories = categories == null ? Set.of() : categories;
        this.tagNode = tagNode == null ? Map.of() : tagNode;
        this.onSave = onSave;
        this.soundPreview = soundPreview == null ? s -> { } : soundPreview;
        this.fill = new ScadaColorField("Базовая заливка", shape.defaultFill());
        this.stroke = new ScadaColorField("Базовая рамка", shape.defaultStroke());

        setHeaderTitle("Свойства: " + (shape.label() == null ? shape.id() : shape.label()));
        setWidth("760px");
        setHeight("660px");
        setResizable(true);
        setDraggable(true);
        setCloseOnOutsideClick(false);
        ScadaTagSearchDialog.compact(this);

        rules.addAll(shape.rules());
        buildFields();
        buildRulesGrid();

        VerticalLayout rulesBox = rulesBlock();
        VerticalLayout body = new VerticalLayout(fieldsBlock(), rulesBox);
        body.setPadding(false);
        body.setSpacing(false);
        body.setSizeFull();
        body.getStyle().set("gap", "6px");
        body.expand(rulesBox);
        add(body);

        Button save = new Button("Применить", VaadinIcon.CHECK.create(), e -> apply());
        save.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        getFooter().add(new Button("Отмена", e -> close()), save);
    }

    // ------------------------------------------------------------------
    // Поля фигуры
    // ------------------------------------------------------------------

    private void buildFields() {
        label.setValue(nz(shape.label()));
        tooltip.setValue(nz(shape.tooltip()));
        nav.setValue(nz(shape.navigateToScreenCode()));
        nav.setPlaceholder("например, NPS");
        live.setValue(shape.showLiveValue());

        geometry(x, shape.x(), -100000, 100000);
        geometry(y, shape.y(), -100000, 100000);
        geometry(w, shape.width(), 5, 100000);
        geometry(h, shape.height(), 5, 100000);
        geometry(z, shape.zIndex(), -1000, 1000);
        strokeWidth.setStepButtonsVisible(true);
        strokeWidth.setStep(0.5);
        strokeWidth.setMin(0.5);
        strokeWidth.setMax(40);
        strokeWidth.setValue(shape.strokeWidth());

        HasSize[] full = {label, tooltip, nav, x, y, w, h, z, strokeWidth, primary};
        for (HasSize c : full) {
            c.setWidthFull();
        }

        primary.setItems(catalog);
        primary.setItemLabelGenerator(t -> t.getName() + " · " + t.getDataType());
        primary.setClearButtonVisible(true);
        primary.setHelperText("Чьё значение выводится под фигурой и кто считается «нет данных»");
        if (shape.primaryTagId() != null) {
            catalog.stream()
                    .filter(t -> Objects.equals(t.getId(), shape.primaryTagId()))
                    .findFirst().ifPresent(primary::setValue);
        }
    }

    private static void geometry(IntegerField f, double value, int min, int max) {
        f.setStepButtonsVisible(true);
        f.setStep(1);
        f.setMin(min);
        f.setMax(max);
        f.setValue((int) Math.round(value));
    }

    /**自适应-сетка: поля сами переносятся, ничего не выпадает за край формы. */
    private Component fieldsBlock() {
        Div geo = new Div(x, y, w, h, z, strokeWidth);
        geo.getStyle().set("display", "grid")
                .set("grid-template-columns", "repeat(auto-fit, minmax(104px, 1fr))")
                .set("gap", "4px").set("width", "100%");

        Div colors = new Div(fill, stroke);
        colors.getStyle().set("display", "grid")
                .set("grid-template-columns", "repeat(auto-fit, minmax(260px, 1fr))")
                .set("gap", "8px").set("width", "100%");

        Div texts = new Div(label, tooltip, nav);
        texts.getStyle().set("display", "grid")
                .set("grid-template-columns", "repeat(auto-fit, minmax(190px, 1fr))")
                .set("gap", "6px").set("width", "100%");

        Button find = new Button("Найти тег", VaadinIcon.SEARCH.create(), e -> openTagSearch());
        find.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_CONTRAST);
        find.setTooltipText("Поиск по заводу, серверу, имени, ItemID и описанию");

        Div primaryRow = new Div(primary, find);
        primaryRow.getStyle().set("display", "flex").set("align-items", "flex-end")
                .set("gap", "6px").set("width", "100%");
        primary.getStyle().set("flex", "1 1 auto").set("min-width", "0");

        Div box = new Div(geo, colors, texts, live, primaryRow);
        box.getStyle().set("display", "flex").set("flex-direction", "column")
                .set("gap", "6px").set("width", "100%").set("flex", "none");
        return box;
    }

    private void openTagSearch() {
        new ScadaTagSearchDialog(catalog, nodes, tagNode, t -> {
            primary.setValue(t);
            Notification.show("Выбран тег " + t.getName(), 2000, Notification.Position.BOTTOM_END);
        }).open();
    }

    // ------------------------------------------------------------------
    // Таблица правил
    // ------------------------------------------------------------------

    private void buildRulesGrid() {
        grid.setSizeFull();
        grid.addThemeVariants(GridVariant.LUMO_COMPACT, GridVariant.LUMO_ROW_STRIPES);
        grid.setSelectionMode(Grid.SelectionMode.SINGLE);
        grid.addColumn(ShapeBindingRuleDto::priority)
                .setHeader("Приор.").setWidth("70px").setFlexGrow(0).setResizable(true);
        grid.addColumn(r -> r.condition() == null ? "—" : conditionRu(r.condition()))
                .setHeader("Условие").setFlexGrow(1).setResizable(true);
        grid.addColumn(this::bindingText).setHeader("Привязка").setFlexGrow(2).setResizable(true);
        grid.addColumn(r -> r.target() == null ? "—" : targetRu(r.target()))
                .setHeader("Область").setWidth("130px").setFlexGrow(0).setResizable(true);
        grid.addComponentColumn(this::colorChip)
                .setHeader("Цвет").setWidth("92px").setFlexGrow(0);
        grid.addColumn(r -> r.blink() ? "мигает" : "—")
                .setHeader("Мигание").setWidth("82px").setFlexGrow(0);
        grid.addColumn(r -> r.sound() == null ? "—" : soundRu(r.sound()))
                .setHeader("Звук").setWidth("130px").setFlexGrow(0);
        grid.setEmptyStateText("Правил нет — ПКМ по таблице → «Новое правило»");
        grid.setItems(rules);
        installRulesMenu();
    }

    /** ПКМ по таблице правил: новое / изменить / дублировать / удалить. */
    private void installRulesMenu() {
        GridContextMenu<ShapeBindingRuleDto> menu = grid.addContextMenu();
        GridMenuItem<ShapeBindingRuleDto> add = menu.addItem(
                menuItem(VaadinIcon.PLUS, "Новое правило…"), e -> ruleDialog(null));
        GridMenuItem<ShapeBindingRuleDto> edit = menu.addItem(
                menuItem(VaadinIcon.EDIT, "Изменить…"),
                e -> e.getItem().ifPresent(this::ruleDialog));
        GridMenuItem<ShapeBindingRuleDto> dup = menu.addItem(
                menuItem(VaadinIcon.COPY, "Дублировать"),
                e -> e.getItem().ifPresent(this::duplicateRule));
        menu.addComponent(new Hr());
        GridMenuItem<ShapeBindingRuleDto> del = menu.addItem(
                menuItem(VaadinIcon.TRASH, "Удалить"),
                e -> e.getItem().ifPresent(this::removeRule));
        menu.setDynamicContentHandler(item -> {
            boolean row = item != null;
            edit.setEnabled(row);
            dup.setEnabled(row);
            del.setEnabled(row);
            add.setEnabled(true);
            return true;
        });
        grid.addItemDoubleClickListener(e -> ruleDialog(e.getItem()));
    }

    private static HorizontalLayout menuItem(VaadinIcon icon, String text) {
        Icon i = icon.create();
        i.setSize("14px");
        HorizontalLayout h = new HorizontalLayout(i, new Span(text));
        h.setPadding(false);
        h.setSpacing(false);
        h.setAlignItems(FlexComponent.Alignment.CENTER);
        h.getStyle().set("gap", "8px");
        return h;
    }

    private void duplicateRule(ShapeBindingRuleDto src) {
        int nextPriority = rules.stream().mapToInt(ShapeBindingRuleDto::priority).max().orElse(0) + 1;
        ShapeBindingRuleDto copy = new ShapeBindingRuleDto(nextPriority, src.tagId(),
                src.hierarchyNodeId(), src.categoryCode(), src.condition(), src.compareValue(),
                src.target(), src.color(), src.blink(), src.blinkAltColor(), src.sound());
        rules.add(copy);
        refreshRules();
        grid.select(copy);
        Notification.show("Правило продублировано с приоритетом " + nextPriority,
                2000, Notification.Position.BOTTOM_END);
    }

    private void removeRule(ShapeBindingRuleDto r) {
        rules.remove(r);
        refreshRules();
    }

    private void refreshRules() {
        grid.setItems(rules);
        rulesCount.setText(rules.size() + " прав.");
    }

    private Component colorChip(ShapeBindingRuleDto r) {
        Span box = new Span();
        box.getStyle().set("display", "inline-block").set("width", "14px")
                .set("height", "14px").set("border-radius", "3px")
                .set("border", "1px solid var(--lumo-contrast-30pct)")
                .set("background", "none".equalsIgnoreCase(r.color()) ? "transparent" : r.color());
        Span hex = new Span(r.color());
        hex.getStyle().set("font-size", "10px").set("font-family",
                "var(--lumo-font-family-mono, monospace)");
        HorizontalLayout h = new HorizontalLayout(box, hex);
        h.setPadding(false);
        h.setSpacing(false);
        h.setAlignItems(FlexComponent.Alignment.CENTER);
        h.getStyle().set("gap", "5px");
        return h;
    }

    private VerticalLayout rulesBlock() {
        Button add = new Button("Правило", VaadinIcon.PLUS.create(), e -> ruleDialog(null));
        add.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_PRIMARY);
        Button edit = new Button(VaadinIcon.EDIT.create(), e -> {
            ShapeBindingRuleDto r = grid.asSingleSelect().getValue();
            if (r != null) {
                ruleDialog(r);
            }
        });
        edit.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        edit.setTooltipText("Изменить выбранное правило");
        Button dup = new Button(VaadinIcon.COPY.create(), e -> {
            ShapeBindingRuleDto r = grid.asSingleSelect().getValue();
            if (r != null) {
                duplicateRule(r);
            }
        });
        dup.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        dup.setTooltipText("Дублировать выбранное правило");
        Button del = new Button(VaadinIcon.TRASH.create(), e -> {
            ShapeBindingRuleDto r = grid.asSingleSelect().getValue();
            if (r != null) {
                removeRule(r);
            }
        });
        del.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_ERROR);
        del.setTooltipText("Удалить выбранное правило");

        rulesCount.getStyle().set("font-size", "11px")
                .set("color", "var(--lumo-secondary-text-color)");
        rulesCount.setText(rules.size() + " прав.");

        Span hint = new Span("Приоритет: меньше = важнее. Заливка и рамка резолвятся независимо. "
                + "ПКМ по строке — меню правила.");
        hint.getStyle().set("font-size", "10px")
                .set("color", "var(--lumo-tertiary-text-color)");

        HorizontalLayout tools = new HorizontalLayout(add, edit, dup, del, rulesCount, hint);
        tools.setPadding(false);
        tools.setAlignItems(FlexComponent.Alignment.CENTER);
        tools.getStyle().set("gap", "4px").set("flex-wrap", "wrap").set("flex", "none");

        VerticalLayout v = new VerticalLayout(tools, grid);
        v.setPadding(false);
        v.setSpacing(false);
        v.setSizeFull();
        v.getStyle().set("gap", "4px").set("min-height", "0");
        v.expand(grid);
        return v;
    }

    private String bindingText(ShapeBindingRuleDto r) {
        if (r.condition() == RuleConditionType.CATEGORY_ACTIVE) {
            return "категория " + nz(r.categoryCode());
        }
        StringBuilder b = new StringBuilder();
        if (r.tagId() != null) {
            b.append(catalog.stream().filter(t -> Objects.equals(t.getId(), r.tagId()))
                    .findFirst().map(Tag::getName).orElse("тег #" + r.tagId()));
        }
        if (r.hierarchyNodeId() != null) {
            if (!b.isEmpty()) {
                b.append(" + ");
            }
            b.append(nodes.stream().filter(n -> Objects.equals(n.id(), r.hierarchyNodeId()))
                    .findFirst().map(HierarchyNodeDto::path)
                    .orElse("объект #" + r.hierarchyNodeId()));
        }
        return b.isEmpty() ? "—" : b.toString();
    }

    // ------------------------------------------------------------------
    // Построитель правила
    // ------------------------------------------------------------------

    private void ruleDialog(ShapeBindingRuleDto existing) {
        Dialog d = new Dialog();
        d.setHeaderTitle(existing == null ? "Новое правило индикации" : "Правило индикации");
        d.setWidth("520px");
        d.setResizable(true);
        d.setDraggable(true);
        d.setCloseOnOutsideClick(false);
        ScadaTagSearchDialog.compact(d);

        IntegerField prio = new IntegerField("Приоритет (1 — высший)");
        prio.setStepButtonsVisible(true);
        prio.setMin(1);
        prio.setMax(999);
        prio.setValue(existing == null
                ? rules.stream().mapToInt(ShapeBindingRuleDto::priority).max().orElse(0) + 1
                : existing.priority());

        ComboBox<RuleConditionType> cond = new ComboBox<>("Условие");
        cond.setItems(RuleConditionType.values());
        cond.setItemLabelGenerator(this::conditionRu);
        cond.setValue(existing == null ? RuleConditionType.ALARM_ANY : existing.condition());

        ComboBox<Tag> tag = new ComboBox<>("Тег");
        tag.setItems(catalog);
        tag.setItemLabelGenerator(Tag::getName);
        tag.setClearButtonVisible(true);

        Button tagFind = new Button(VaadinIcon.SEARCH.create(),
                e -> new ScadaTagSearchDialog(catalog, nodes, tagNode, tag::setValue).open());
        tagFind.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_CONTRAST);
        tagFind.setTooltipText("Поиск тега по заводу, серверу, имени и описанию");

        Div tagRow = new Div(tag, tagFind);
        tagRow.getStyle().set("display", "flex").set("align-items", "flex-end")
                .set("gap", "6px").set("width", "100%");
        tag.getStyle().set("flex", "1 1 auto").set("min-width", "0");

        ComboBox<HierarchyNodeDto> node = new ComboBox<>("Объект структуры (всё поддерево)");
        node.setItems(nodes);
        node.setItemLabelGenerator(HierarchyNodeDto::path);
        node.setClearButtonVisible(true);
        node.setHelperText("Заполняется автоматически от тега; можно изменить вручную");

        ComboBox<String> cat = new ComboBox<>("Категория");
        cat.setItems(categories);
        cat.setClearButtonVisible(true);
        cat.setAllowCustomValue(true);

        TextField cmp = new TextField("Значение сравнения");

        ComboBox<TargetPart> target = new ComboBox<>("Область");
        target.setItems(TargetPart.values());
        target.setItemLabelGenerator(this::targetRu);
        target.setValue(existing == null ? TargetPart.FILL : existing.target());

        ScadaColorField color = new ScadaColorField("Цвет",
                existing == null ? "#FF0000" : existing.color());
        Checkbox blink = new Checkbox("Мигание");
        blink.setValue(existing != null && existing.blink());
        ScadaColorField alt = new ScadaColorField("Второй цвет мигания",
                existing == null || existing.blinkAltColor() == null
                        ? "#808080" : existing.blinkAltColor());

        ComboBox<SoundType> sound = new ComboBox<>("Звук");
        sound.setItems(SoundType.values());
        sound.setItemLabelGenerator(this::soundRu);
        sound.setValue(existing == null ? SoundType.NONE : existing.sound());

        Button test = new Button(VaadinIcon.PLAY.create(), e -> {
            SoundType s = sound.getValue();
            if (s == null || s == SoundType.NONE) {
                Notification.show("Выберите звук, отличный от «Без звука»",
                        2000, Notification.Position.BOTTOM_END);
                return;
            }
            soundPreview.accept(s);
        });
        test.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_CONTRAST);
        test.setTooltipText("Прослушать выбранный сигнал (1.6 с)");

        Div soundRow = new Div(sound, test);
        soundRow.getStyle().set("display", "flex").set("align-items", "flex-end")
                .set("gap", "6px").set("width", "100%");
        sound.getStyle().set("flex", "1 1 auto").set("min-width", "0");

        if (existing != null) {
            cmp.setValue(nz(existing.compareValue()));
            cat.setValue(nz(existing.categoryCode()));
            if (existing.tagId() != null) {
                catalog.stream().filter(t -> Objects.equals(t.getId(), existing.tagId()))
                        .findFirst().ifPresent(tag::setValue);
            }
            if (existing.hierarchyNodeId() != null) {
                nodes.stream().filter(n -> Objects.equals(n.id(), existing.hierarchyNodeId()))
                        .findFirst().ifPresent(node::setValue);
            }
        }

        // 6.2: объект структуры подставляется от тега, ручная правка сохраняется.
        tag.addValueChangeListener(e -> {
            Tag t = e.getValue();
            if (t == null) {
                return;
            }
            Long nid = tagNode.get(t.getId());
            if (nid == null) {
                return;
            }
            nodeAutoGuard = true;
            try {
                nodes.stream().filter(n -> Objects.equals(n.id(), nid))
                        .findFirst().ifPresent(node::setValue);
            } finally {
                nodeAutoGuard = false;
            }
        });

        Runnable sync = () -> {
            RuleConditionType c = cond.getValue();
            boolean category = c == RuleConditionType.CATEGORY_ACTIVE;
            boolean compare = c == RuleConditionType.VALUE_EQUALS
                    || c == RuleConditionType.VALUE_GT
                    || c == RuleConditionType.VALUE_LT;
            cat.setVisible(category);
            tagRow.setVisible(!category);
            node.setVisible(!category);
            cmp.setVisible(compare);
            alt.setVisible(Boolean.TRUE.equals(blink.getValue()));
        };
        cond.addValueChangeListener(e -> sync.run());
        blink.addValueChangeListener(e -> sync.run());
        sync.run();

        HasSize[] full = {prio, cond, cat, cmp, target, sound};
        for (HasSize c : full) {
            c.setWidthFull();
        }
        node.setWidthFull();

        Button ok = new Button("OK", VaadinIcon.CHECK.create(), e -> {
            RuleConditionType c = cond.getValue();
            if (c == null || prio.getValue() == null) {
                Notification.show("Укажите условие и приоритет", 2500, Notification.Position.MIDDLE);
                return;
            }
            boolean category = c == RuleConditionType.CATEGORY_ACTIVE;
            Tag t = tag.getValue();
            HierarchyNodeDto n = node.getValue();
            if (category && (cat.getValue() == null || cat.getValue().isBlank())) {
                Notification.show("Выберите категорию", 2500, Notification.Position.MIDDLE);
                return;
            }
            if (!category && t == null && n == null) {
                Notification.show("Нужна привязка к тегу или объекту",
                        2500, Notification.Position.MIDDLE);
                return;
            }
            boolean blinking = Boolean.TRUE.equals(blink.getValue());
            ShapeBindingRuleDto r = new ShapeBindingRuleDto(
                    prio.getValue(),
                    category || t == null ? null : t.getId(),
                    category || n == null ? null : n.id(),
                    category ? cat.getValue().trim() : null,
                    c, cmp.getValue(), target.getValue(), color.getValue(),
                    blinking, blinking ? alt.getValue() : null,
                    sound.getValue());
            if (existing != null) {
                int i = rules.indexOf(existing);
                if (i >= 0) {
                    rules.set(i, r);
                } else {
                    rules.add(r);
                }
            } else {
                rules.add(r);
            }
            refreshRules();
            grid.select(r);
            d.close();
        });
        ok.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        d.getFooter().add(new Button("Отмена", e -> d.close()), ok);

        VerticalLayout v = new VerticalLayout(prio, cond, cat, tagRow, node, cmp,
                target, color, blink, alt, soundRow);
        v.setPadding(false);
        v.setSpacing(false);
        v.getStyle().set("gap", "5px");
        d.add(v);
        d.open();
    }

    // ------------------------------------------------------------------
    // Русские подписи перечислений
    // ------------------------------------------------------------------

    private String targetRu(TargetPart t) {
        return switch (t) {
            case FILL -> "Заливка";
            case BORDER -> "Рамка";
            case BOTH -> "Заливка и рамка";
        };
    }

    private String soundRu(SoundType s) {
        return switch (s) {
            case NONE -> "Без звука";
            case SIREN_FIRE -> "Сирена (пожар)";
            case BEEP_GAS -> "Прерывистый (газ)";
            case BEEP_FAULT -> "Зуммер (неисправность)";
            case CUSTOM -> "Пользовательский";
        };
    }

    private String conditionRu(RuleConditionType c) {
        return switch (c) {
            case ALARM_HH -> "Авария HH";
            case ALARM_H -> "Предупреждение H";
            case ALARM_L -> "Предупреждение L";
            case ALARM_LL -> "Авария LL";
            case ALARM_ANY -> "Любой аларм";
            case QUALITY_BAD -> "Плохое качество";
            case QUALITY_LOST -> "Потеря связи";
            case FROZEN -> "Ремонт / заморожен";
            case VALUE_EQUALS -> "Значение равно";
            case VALUE_GT -> "Значение больше";
            case VALUE_LT -> "Значение меньше";
            case CATEGORY_ACTIVE -> "Категория активна";
        };
    }

    // ------------------------------------------------------------------

    private void apply() {
        if (w.getValue() == null || h.getValue() == null
                || w.getValue() < 5 || h.getValue() < 5) {
            Notification.show("Размер фигуры не меньше 5×5", 2500, Notification.Position.MIDDLE);
            return;
        }
        Tag t = primary.getValue();
        ScadaShapeDto out = new ScadaShapeDto(
                shape.id(), shape.type(),
                x.getValue() == null ? shape.x() : x.getValue(),
                y.getValue() == null ? shape.y() : y.getValue(),
                w.getValue(), h.getValue(), shape.points(),
                label.getValue(), tooltip.getValue(),
                Boolean.TRUE.equals(live.getValue()),
                t == null ? null : t.getId(),
                fill.getValue(), stroke.getValue(),
                strokeWidth.getValue() == null ? 1 : strokeWidth.getValue(),
                z.getValue() == null ? 0 : z.getValue(),
                nav.getValue() == null || nav.getValue().isBlank() ? null : nav.getValue().trim(),
                List.copyOf(rules),
                shape.locked());
        onSave.accept(out);
        close();
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}