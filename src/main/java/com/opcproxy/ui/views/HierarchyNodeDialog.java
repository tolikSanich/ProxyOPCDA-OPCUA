package com.opcproxy.ui.views;

import com.opcproxy.persistence.entity.HierarchyNode;
import com.opcproxy.persistence.enums.HierarchyNodeType;
import com.opcproxy.ui.services.HierarchyService;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.IntegerField;
import com.vaadin.flow.component.textfield.TextArea;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.data.binder.Binder;

public class HierarchyNodeDialog extends Dialog {

    private final HierarchyService service;
    private final Runnable onSave;
    private HierarchyNode currentNode;
    private final TextField nodeField = new TextField("Техническое имя (топик)");

    private final TextField nameField = new TextField("Имя узла");
    private final ComboBox<HierarchyNodeType> typeBox = new ComboBox<>("Тип узла");
    private final TextArea descArea = new TextArea("Описание");
    private final IntegerField sortOrderField = new IntegerField("Сортировка");
    private final Binder<HierarchyNode> binder = new Binder<>(HierarchyNode.class);

    public HierarchyNodeDialog(HierarchyService service, Runnable onSave) {
        this.service = service;
        this.onSave = onSave;

        setHeaderTitle("Узел иерархии");
        setWidth("400px");

        typeBox.setItems(HierarchyNodeType.values());
        typeBox.setItemLabelGenerator(Enum::name);
        sortOrderField.setMin(0);

        nodeField.setPlaceholder("латиница, цифры, дефис, подчёркивание");
        nodeField.setHelperText("Только [a-z0-9_-]. Используется в MQTT-топиках. "
                + "Оставьте пустым — сгенерируется из имени (может получиться пустым для кириллицы, введите вручную)");
        nodeField.setPattern("[a-z0-9_\\-]*");
        nodeField.setMaxLength(255);

// Авто-слаг из name, пока node пустой
        nameField.addValueChangeListener(e -> {
            if (nodeField.isEmpty()) {
                nodeField.setValue(HierarchyService.slugify(e.getValue()));
            }
        });



        binder.forField(nameField).asRequired("Имя обязательно").bind(HierarchyNode::getName, HierarchyNode::setName);
        binder.forField(typeBox).asRequired().bind(HierarchyNode::getNodeType, HierarchyNode::setNodeType);
        binder.forField(descArea).bind(HierarchyNode::getDescription, HierarchyNode::setDescription);
        binder.forField(sortOrderField).bind(HierarchyNode::getSortOrder, HierarchyNode::setSortOrder);
        binder.forField(nodeField)
                .withValidator(v -> v == null || v.isBlank() || v.matches("[a-z0-9_\\-]+"),
                        "Только a-z, 0-9, _ и -")
                .bind(HierarchyNode::getNode, HierarchyNode::setNode);

        Button saveBtn = new Button("Сохранить", e -> save());
        saveBtn.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        Button cancelBtn = new Button("Отмена", e -> close());

        HorizontalLayout buttons = new HorizontalLayout(cancelBtn, saveBtn);
        buttons.setWidthFull();
        buttons.setJustifyContentMode(FlexComponent.JustifyContentMode.END);

        add(new VerticalLayout(nameField, nodeField, typeBox, descArea, sortOrderField, buttons));
    }

    public void edit(HierarchyNode node, HierarchyNode parent) {
        if (node == null) {
            currentNode = new HierarchyNode();
            currentNode.setParent(parent);
            currentNode.setSortOrder(0);
            currentNode.setNodeType(parent == null ? HierarchyNodeType.PLANT : HierarchyNodeType.UNIT);
        } else {
            currentNode = node;
        }
        binder.setBean(currentNode);
        setHeaderTitle(node == null ? "Добавить узел" : "Редактировать узел");
        open();
    }

    private void save() {
        if (!binder.validate().isOk()) return;
        try {
            service.save(currentNode);
            onSave.run();
            close();
            Notification.show("Сохранено", 2000, Notification.Position.BOTTOM_END);
        } catch (Exception e) {
            Notification.show("Ошибка: " + e.getMessage(), 4000, Notification.Position.MIDDLE);
        }
    }
}