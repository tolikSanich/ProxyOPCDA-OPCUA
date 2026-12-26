package com.opcproxy.ui.views.scada;

import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.scada.model.RuleConditionType;
import com.opcproxy.scada.model.ScadaShapeDto;
import com.opcproxy.scada.model.ShapeBindingRuleDto;
import com.opcproxy.scada.model.SoundType;
import com.opcproxy.scada.model.TargetPart;
import com.opcproxy.ui.components.NativeColorField;
import com.opcproxy.ui.dto.HierarchyNodeDto;
import com.vaadin.flow.component.HasSize;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.IntegerField;
import com.vaadin.flow.component.textfield.NumberField;
import com.vaadin.flow.component.textfield.TextField;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Инспектор фигуры: геометрия, подпись, базовые цвета и таблица правил.
 *
 * <p>Каталог тегов передаётся СНАРУЖИ и грузится один раз на сессию
 * конструктора (D5): прежний вариант тянул весь реестр на каждое открытие
 * построителя правила.
 *
 * <p>primaryTagId задаётся явно (D6) — live-подпись не «угадывает» тег
 * по первому правилу.
 *
 * <p>Разнотипные наборы контролов типизируются HasSize[], а не var+List.of:
 * LUB-интерсекция generics даёт «HasValue cannot be inherited with different
 * arguments» на этапе компиляции.
 */
public class ScadaShapeEditorDialog extends Dialog {

    private final ScadaShapeDto shape;
    private final List<Tag> catalog;
    private final List<HierarchyNodeDto> nodes;
    private final Set<String> categories;
    private final Consumer<ScadaShapeDto> onSave;

    private final TextField label = new TextField("Подпись");
    private final TextField tooltip = new TextField("Подсказка");
    private final NumberField x = new NumberField("X");
    private final NumberField y = new NumberField("Y");
    private final NumberField w = new NumberField("Ширина");
    private final NumberField h = new NumberField("Высота");
    private final IntegerField z = new IntegerField("Слой (z)");
    private final TextField nav = new TextField("Переход на экран (код)");
    private final Checkbox live = new Checkbox("Показывать живое значение");
    private final ComboBox<Tag> primary = new ComboBox<>("Основной тег (live)");
    private final NumberField strokeWidth = new NumberField("Толщина рамки");
    private final NativeColorField fill;
    private final NativeColorField stroke;

    private final List<ShapeBindingRuleDto> rules = new ArrayList<>();
    private final Grid<ShapeBindingRuleDto> grid = new Grid<>();

    public ScadaShapeEditorDialog(ScadaShapeDto shape, List<Tag> catalog,
                                  List<HierarchyNodeDto> nodes, Set<String> categories,
                                  Consumer<ScadaShapeDto> onSave) {
        this.shape = shape;
        this.catalog = catalog == null ? List.of() : catalog;
        this.nodes = nodes == null ? List.of() : nodes;
        this.categories = categories == null ? Set.of() : categories;
        this.onSave = onSave;
        this.fill = new NativeColorField("Базовая заливка", shape.defaultFill());
        this.stroke = new NativeColorField("Базовая рамка", shape.defaultStroke());

        setHeaderTitle("Фигура: " + (shape.label() == null ? shape.id() : shape.label()));
        setWidth("820px");
        setHeight("700px");
        setResizable(true);
        setCloseOnOutsideClick(false);

        rules.addAll(shape.rules());
        buildFields();
        buildRulesGrid();

        VerticalLayout rulesBox = rulesBlock();
        VerticalLayout body = new VerticalLayout(fieldsBlock(), rulesBox);
        body.setPadding(false);
        body.setSpacing(true);
        body.setSizeFull();
        body.expand(rulesBox);
        add(body);

        Button save = new Button("Применить", e -> apply());
        save.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        getFooter().add(new Button("Отмена", e -> close()), save);
    }

    // ------------------------------------------------------------------
    // Поля фигуры
    // ------------------------------------------------------------------

    private void buildFields() {
        label.setValue(nz(shape.label()));
        tooltip.setValue(nz(shape.tooltip()));
        x.setValue(shape.x());
        y.setValue(shape.y());
        w.setValue(shape.width());
        h.setValue(shape.height());
        z.setValue(shape.zIndex());
        nav.setValue(nz(shape.navigateToScreenCode()));
        nav.setPlaceholder("например, NPS");
        live.setValue(shape.showLiveValue());
        strokeWidth.setValue(shape.strokeWidth());

        // HasSize — неgeneric-интерфейс: LUB-интерсекции HasValue не возникает
        HasSize[] full = {label, tooltip, nav, x, y, w, h, z, strokeWidth, primary};
        for (HasSize c : full) {
            c.setWidthFull();
        }

        primary.setItems(catalog);
        primary.setItemLabelGenerator(t -> t.getName() + " · " + t.getDataType());
        primary.setClearButtonVisible(true);
        primary.setHelperText("Чьё значение выводится под фигурой; влияет и на признак «нет данных»");
        if (shape.primaryTagId() != null) {
            catalog.stream()
                    .filter(t -> Objects.equals(t.getId(), shape.primaryTagId()))
                    .findFirst().ifPresent(primary::setValue);
        }
    }

    private VerticalLayout fieldsBlock() {
        HorizontalLayout geo = new HorizontalLayout(x, y, w, h, z, strokeWidth);
        geo.setWidthFull();
        HorizontalLayout colors = new HorizontalLayout(fill, stroke);
        colors.setWidthFull();
        HorizontalLayout texts = new HorizontalLayout(label, tooltip, nav);
        texts.setWidthFull();
        VerticalLayout v = new VerticalLayout(geo, colors, texts, live, primary);
        v.setPadding(false);
        v.setSpacing(false);
        v.setWidthFull();
        return v;
    }

    // ------------------------------------------------------------------
    // Таблица правил
    // ------------------------------------------------------------------

    private void buildRulesGrid() {
        grid.setSizeFull();
        grid.setSelectionMode(Grid.SelectionMode.SINGLE);
        grid.addColumn(ShapeBindingRuleDto::priority)
                .setHeader("Приор.").setWidth("78px").setFlexGrow(0);
        grid.addColumn(r -> r.condition() == null ? "—" : r.condition().name())
                .setHeader("Условие").setFlexGrow(1);
        grid.addColumn(this::bindingText).setHeader("Привязка").setFlexGrow(1);
        grid.addColumn(r -> r.target() == null ? "—" : r.target().name())
                .setHeader("Область").setWidth("92px").setFlexGrow(0);
        grid.addColumn(ShapeBindingRuleDto::color)
                .setHeader("Цвет").setWidth("92px").setFlexGrow(0);
        grid.addColumn(r -> r.blink() ? "мигает" : "—")
                .setHeader("Мигание").setWidth("88px").setFlexGrow(0);
        grid.addColumn(r -> r.sound() == null ? "—" : r.sound().name())
                .setHeader("Звук").setWidth("120px").setFlexGrow(0);
        grid.setItems(rules);
    }

    private VerticalLayout rulesBlock() {
        Button add = new Button("Добавить правило", e -> ruleDialog(null));
        add.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_PRIMARY);
        Button edit = new Button("Изменить", e -> {
            ShapeBindingRuleDto r = grid.asSingleSelect().getValue();
            if (r != null) {
                ruleDialog(r);
            }
        });
        edit.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        Button del = new Button("Удалить", e -> {
            ShapeBindingRuleDto r = grid.asSingleSelect().getValue();
            if (r != null) {
                rules.remove(r);
                grid.setItems(rules);
            }
        });
        del.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_ERROR);

        Span hint = new Span("Приоритет: меньше = важнее. FILL и BORDER резолвятся независимо. "
                + "ALARM_H не срабатывает при активном HH (подавление цепочки) — "
                + "для «любой уровень» есть ALARM_ANY.");
        hint.getStyle().set("font-size", "11px")
                .set("color", "var(--lumo-secondary-text-color)");

        HorizontalLayout tools = new HorizontalLayout(add, edit, del);
        tools.setPadding(false);
        VerticalLayout v = new VerticalLayout(tools, hint, grid);
        v.setPadding(false);
        v.setSpacing(false);
        v.setSizeFull();
        v.expand(grid);
        return v;
    }

    private String bindingText(ShapeBindingRuleDto r) {
        if (r.condition() == RuleConditionType.CATEGORY_ACTIVE) {
            return "категория " + nz(r.categoryCode());
        }
        if (r.tagId() != null) {
            return catalog.stream().filter(t -> Objects.equals(t.getId(), r.tagId()))
                    .findFirst().map(Tag::getName).orElse("тег #" + r.tagId());
        }
        if (r.hierarchyNodeId() != null) {
            return nodes.stream().filter(n -> Objects.equals(n.id(), r.hierarchyNodeId()))
                    .findFirst().map(HierarchyNodeDto::path)
                    .orElse("объект #" + r.hierarchyNodeId());
        }
        return "—";
    }

    /** Построитель одного правила; каталог тегов переиспользуется. */
    private void ruleDialog(ShapeBindingRuleDto existing) {
        Dialog d = new Dialog();
        d.setHeaderTitle(existing == null ? "Новое правило" : "Правило индикации");
        d.setWidth("560px");

        IntegerField prio = new IntegerField("Приоритет (1 — высший)");
        prio.setMin(1);
        prio.setValue(existing == null ? 10 : existing.priority());

        ComboBox<RuleConditionType> cond = new ComboBox<>("Условие");
        cond.setItems(RuleConditionType.values());
        cond.setValue(existing == null ? RuleConditionType.ALARM_ANY : existing.condition());

        ComboBox<Tag> tag = new ComboBox<>("Тег");
        tag.setItems(catalog);
        tag.setItemLabelGenerator(Tag::getName);
        tag.setClearButtonVisible(true);

        ComboBox<HierarchyNodeDto> node = new ComboBox<>("Объект структуры (всё поддерево)");
        node.setItems(nodes);
        node.setItemLabelGenerator(HierarchyNodeDto::path);
        node.setClearButtonVisible(true);

        ComboBox<String> cat = new ComboBox<>("Категория");
        cat.setItems(categories);
        cat.setClearButtonVisible(true);
        cat.setAllowCustomValue(true);

        TextField cmp = new TextField("Значение сравнения");

        ComboBox<TargetPart> target = new ComboBox<>("Область");
        target.setItems(TargetPart.values());
        target.setValue(existing == null ? TargetPart.FILL : existing.target());

        NativeColorField color = new NativeColorField("Цвет",
                existing == null ? "#e53935" : existing.color());
        Checkbox blink = new Checkbox("Мигание");
        blink.setValue(existing != null && existing.blink());
        NativeColorField alt = new NativeColorField("Второй цвет мигания",
                existing == null || existing.blinkAltColor() == null
                        ? "#37474f" : existing.blinkAltColor());

        ComboBox<SoundType> sound = new ComboBox<>("Звук");
        sound.setItems(SoundType.values());
        sound.setValue(existing == null ? SoundType.NONE : existing.sound());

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

        Runnable sync = () -> {
            RuleConditionType c = cond.getValue();
            boolean category = c == RuleConditionType.CATEGORY_ACTIVE;
            boolean compare = c == RuleConditionType.VALUE_EQUALS
                    || c == RuleConditionType.VALUE_GT
                    || c == RuleConditionType.VALUE_LT;
            cat.setVisible(category);
            tag.setVisible(!category);
            node.setVisible(!category);
            cmp.setVisible(compare);
            alt.setVisible(Boolean.TRUE.equals(blink.getValue()));
        };
        cond.addValueChangeListener(e -> sync.run());
        blink.addValueChangeListener(e -> sync.run());
        sync.run();

        HasSize[] full = {prio, cond, tag, node, cat, cmp, target, sound};
        for (HasSize c : full) {
            c.setWidthFull();
        }

        Button ok = new Button("OK", e -> {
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
            grid.setItems(rules);
            d.close();
        });
        ok.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        d.getFooter().add(new Button("Отмена", e -> d.close()), ok);

        VerticalLayout v = new VerticalLayout(prio, cond, cat, tag, node, cmp,
                target, color, blink, alt, sound);
        v.setPadding(false);
        v.setSpacing(false);
        d.add(v);
        d.open();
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
                shape.locked());   // фиксация меняется ПКМ-меню, не инспектором
        onSave.accept(out);
        close();
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}