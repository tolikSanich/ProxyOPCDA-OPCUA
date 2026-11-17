package com.opcproxy.ui.views;

import com.opcproxy.persistence.entity.HierarchyNode;
import com.opcproxy.persistence.enums.HierarchyNodeType;
import com.opcproxy.ui.services.HierarchyService;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.formlayout.FormLayout;
import com.vaadin.flow.component.html.H3;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.Icon;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.IntegerField;
import com.vaadin.flow.component.textfield.TextArea;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.data.binder.Binder;
import com.vaadin.flow.theme.lumo.LumoUtility;

public class HierarchyNodePanel extends VerticalLayout {

    private final HierarchyService service;
    private final Runnable onSave;
    private final Runnable onHide;

    private HierarchyNode currentNode;
    private final Binder<HierarchyNode> binder = new Binder<>(HierarchyNode.class);

    private final TextField nameField = new TextField("Имя узла");
    private final TextField nodeField = new TextField("Техническое имя (для MQTT)");
    private final ComboBox<HierarchyNodeType> typeBox = new ComboBox<>("Тип узла");
    private final IntegerField sortOrderField = new IntegerField("Сортировка");
    private final TextArea descArea = new TextArea("Описание");

    // Заголовок панели
    private final H3 panelTitle = new H3("Редактирование узла");
    private final Button hideBtn = new Button(new Icon(VaadinIcon.CLOSE));

    public HierarchyNodePanel(HierarchyService service, Runnable onSave, Runnable onHide) {
        this.service = service;
        this.onSave = onSave;
        this.onHide = onHide;

        setPadding(true);
        setSpacing(true);
        setSizeFull();
        getStyle().set("overflow-y", "auto");
        addClassNames(LumoUtility.Background.BASE, LumoUtility.BorderRadius.MEDIUM);

        setupFields();
        setupBinder();
        buildLayout();
    }

    private void setupFields() {
        nameField.setRequired(true);
        nameField.setWidthFull();
        nameField.setClearButtonVisible(true);

        nodeField.setPlaceholder("латиница, цифры, дефис, подчеркивание");
        nodeField.setHelperText("Только [a-z0-9_-]. Если пусто — сгенерируется из имени.");
        nodeField.setPattern("[a-z0-9_\\-]*");
        nodeField.setMaxLength(255);
        nodeField.setWidthFull();
        nodeField.setClearButtonVisible(true);

        // Автогенерация технического имени из имени
        nameField.addValueChangeListener(e -> {
            if (nodeField.isEmpty()) {
                nodeField.setValue(HierarchyService.slugify(e.getValue()));
            }
        });

        typeBox.setItems(HierarchyNodeType.values());
        typeBox.setItemLabelGenerator(Enum::name);
        typeBox.setWidthFull();
        typeBox.setRequired(true);

        sortOrderField.setMin(0);
        sortOrderField.setWidthFull();

        descArea.setWidthFull();
        descArea.setMinHeight("100px");

        hideBtn.addThemeVariants(ButtonVariant.LUMO_TERTIARY, ButtonVariant.LUMO_ICON);
        hideBtn.setTooltipText("Скрыть панель");
        hideBtn.addClickListener(e -> {
            if (onHide != null) onHide.run();
        });
    }

    private void setupBinder() {
        binder.forField(nameField).asRequired("Имя обязательно").bind(HierarchyNode::getName, HierarchyNode::setName);
        binder.forField(typeBox).asRequired().bind(HierarchyNode::getNodeType, HierarchyNode::setNodeType);
        binder.forField(descArea).bind(HierarchyNode::getDescription, HierarchyNode::setDescription);
        binder.forField(sortOrderField).bind(HierarchyNode::getSortOrder, HierarchyNode::setSortOrder);
        binder.forField(nodeField)
                .withValidator(v -> v == null || v.isBlank() || v.matches("[a-z0-9_\\-]+"), "Только a-z, 0-9, _ и -")
                .bind(HierarchyNode::getNode, HierarchyNode::setNode);
    }

    private void buildLayout() {
        // Заголовок с кнопкой закрытия
        HorizontalLayout header = new HorizontalLayout(panelTitle, hideBtn);
        header.setWidthFull();
        header.setJustifyContentMode(FlexComponent.JustifyContentMode.BETWEEN);
        header.setAlignItems(FlexComponent.Alignment.CENTER);

        // Группировка полей
        FormLayout form = new FormLayout();
        form.setResponsiveSteps(new FormLayout.ResponsiveStep("0", 1)); // Все поля в одну колонку

        Span basicTitle = new Span("Основные свойства");
        basicTitle.addClassNames(LumoUtility.FontWeight.BOLD, LumoUtility.TextColor.PRIMARY);

        Span techTitle = new Span("Технические свойства");
        techTitle.addClassNames(LumoUtility.FontWeight.BOLD, LumoUtility.TextColor.PRIMARY);

        form.add(basicTitle, nameField, typeBox);
        form.add(techTitle, nodeField, sortOrderField);
        form.add(descArea);

        // Кнопки действий
        Button saveBtn = new Button("Сохранить", e -> save());
        saveBtn.addThemeVariants(ButtonVariant.LUMO_PRIMARY);

        Button cancelBtn = new Button("Сбросить", e -> {
            if (currentNode != null) {
                binder.setBean(currentNode);
            }
        });
        cancelBtn.addThemeVariants(ButtonVariant.LUMO_TERTIARY);

        HorizontalLayout actions = new HorizontalLayout(cancelBtn, saveBtn);
        actions.setWidthFull();
        actions.setJustifyContentMode(FlexComponent.JustifyContentMode.END);

        add(header, form, actions);
    }

    public void edit(HierarchyNode node, HierarchyNode parent) {
        if (node == null) {
            currentNode = new HierarchyNode();
            currentNode.setParent(parent);
            currentNode.setSortOrder(0);
            currentNode.setNodeType(parent == null ? HierarchyNodeType.PLANT : HierarchyNodeType.UNIT);
            panelTitle.setText("Добавление узла");
        } else {
            currentNode = node;
            panelTitle.setText("Редактирование: " + node.getName());
        }
        binder.setBean(currentNode);
    }

    private void save() {
        if (!binder.validate().isOk()) return;
        try {
            service.save(currentNode);
            Notification.show("Сохранено", 2000, Notification.Position.BOTTOM_END);
            if (onSave != null) {
                onSave.run(); // Обновляет дерево в HierarchyView
                // Панель не закрываем, перезагружаем данные в неё же
                edit(currentNode, currentNode.getParent());
            }
        } catch (Exception e) {
            Notification.show("Ошибка: " + e.getMessage(), 4000, Notification.Position.MIDDLE);
        }
    }
}