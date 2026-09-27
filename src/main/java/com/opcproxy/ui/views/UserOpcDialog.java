package com.opcproxy.ui.views;

import com.opcproxy.persistence.entity.UserOpc;
import com.opcproxy.persistence.enums.ServerType;
import com.opcproxy.ui.services.UserOpcService;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.PasswordField;
import com.vaadin.flow.component.textfield.TextArea;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.data.binder.Binder;
import com.vaadin.flow.data.validator.StringLengthValidator;
import lombok.extern.slf4j.Slf4j;

/**
 * Диалог CRUD учётной записи UserOPC (ТЗ 4.2 §4.9).
 * Пароль: новый — обязателен; при редактировании пусто = не менять
 * (сохранение старого ENC — внутри UserOpcService.save).
 */
@Slf4j
public class UserOpcDialog extends Dialog {

    private final UserOpcService userOpcService;
    private final java.util.function.Consumer<UserOpc> onSaveConsumer;

    private final TextField usernameField = new TextField("Username");
    private final PasswordField passwordField = new PasswordField("Password");
    private final TextField domainField = new TextField("Domain");
    private final ComboBox<ServerType> serverTypeBox = new ComboBox<>("Server Type");
    private final TextArea descriptionArea = new TextArea("Description");
    private final Checkbox enabledCheckbox = new Checkbox("Enabled");

    private final Binder<UserOpc> binder = new Binder<>(UserOpc.class);
    private UserOpc currentUser;

    public UserOpcDialog(UserOpcService userOpcService,
                         java.util.function.Consumer<UserOpc> onSaveConsumer) {
        this.userOpcService = userOpcService;
        this.onSaveConsumer = onSaveConsumer;
        setHeaderTitle("Учётная запись OPC");
        setCloseOnOutsideClick(false);
        setWidth("480px");
        configureFields();
        configureBinder();
        buildLayout();
    }

    private void configureFields() {
        usernameField.setRequired(true);
        usernameField.setPlaceholder("например, opc_service");

        passwordField.setRequired(true);   // требование снимается в save() при редактировании
        domainField.setPlaceholder("пусто = локальная учётка");

        serverTypeBox.setItems(ServerType.values());
        serverTypeBox.setItemLabelGenerator(Enum::name);
        serverTypeBox.setRequired(true);
        serverTypeBox.setValue(ServerType.OPC_DA);

        descriptionArea.setMaxLength(500);
    }

    private void configureBinder() {
        binder.forField(usernameField)
                .withValidator(new StringLengthValidator("1-128 символов", 1, 128))
                .bind(UserOpc::getUsername, UserOpc::setUsername);
        // passwordField НЕ биндим: обрабатываем отдельно (как в UserDialog)
        binder.forField(domainField)
                .bind(u -> u.getDomain() != null ? u.getDomain() : "",
                        UserOpc::setDomain);
        binder.forField(serverTypeBox)
                .withValidator(v -> v != null, "Выберите тип")
                .bind(UserOpc::getServerType, UserOpc::setServerType);
        binder.bind(enabledCheckbox, UserOpc::getEnabled, UserOpc::setEnabled);
        binder.bind(descriptionArea, UserOpc::getDescription, UserOpc::setDescription);
    }

    private void buildLayout() {
        VerticalLayout layout = new VerticalLayout();
        layout.setPadding(false);
        layout.setSpacing(true);

        HorizontalLayout row1 = new HorizontalLayout(usernameField, serverTypeBox);
        row1.setWidthFull();
        row1.setFlexGrow(1, usernameField, serverTypeBox);

        HorizontalLayout row2 = new HorizontalLayout(passwordField, domainField);
        row2.setWidthFull();
        row2.setFlexGrow(1, passwordField, domainField);

        descriptionArea.setWidthFull();
        descriptionArea.setMinHeight("70px");

        layout.add(row1, row2, enabledCheckbox, descriptionArea);

        Button saveButton = new Button("Save", e -> save());
        saveButton.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        Button cancelButton = new Button("Cancel", e -> close());
        cancelButton.addThemeVariants(ButtonVariant.LUMO_TERTIARY);

        HorizontalLayout buttons = new HorizontalLayout(cancelButton, saveButton);
        buttons.setWidthFull();
        buttons.setJustifyContentMode(FlexComponent.JustifyContentMode.END);

        layout.add(buttons);
        add(layout);
    }

    public void edit(UserOpc user) {
        if (user == null) {
            currentUser = new UserOpc();
            currentUser.setServerType(ServerType.OPC_DA);
            currentUser.setEnabled(true);
            currentUser.setDomain("");
        } else {
            currentUser = user;
        }
        binder.setBean(currentUser);
        passwordField.clear();
        passwordField.setPlaceholder(user == null ? "Введите пароль" : "Пусто = не менять");
        setHeaderTitle(user == null ? "Add OPC User" : "Edit OPC User");
        open();
    }

    private void save() {
        if (!binder.validate().isOk()) {
            Notification.show("Исправьте ошибки валидации", 2000, Notification.Position.MIDDLE);
            return;
        }
        String raw = passwordField.getValue();
        boolean isNew = currentUser.getId() == null;
        if (isNew && (raw == null || raw.isBlank())) {
            Notification.show("Пароль обязателен для новой учётки", 3000, Notification.Position.MIDDLE);
            return;
        }
        binder.writeBeanIfValid(currentUser);
        try {
            UserOpc saved = userOpcService.save(currentUser, raw);
            onSaveConsumer.accept(saved);
            close();
            Notification.show("Учётка сохранена", 2000, Notification.Position.BOTTOM_END);
        } catch (Exception e) {
            Notification.show("Ошибка: " + e.getMessage(), 4000, Notification.Position.MIDDLE);
        }
    }
}