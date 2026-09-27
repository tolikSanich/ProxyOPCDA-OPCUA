package com.opcproxy.ui.views;

import com.opcproxy.opcda.async.ConnectionTestService;
import com.opcproxy.opcda.discovery.OpcDaDiscoveryService;
import com.opcproxy.persistence.entity.OpcDaConnection;
import com.opcproxy.persistence.entity.UserOpc;
import com.opcproxy.persistence.enums.ReadMode;
import com.opcproxy.persistence.enums.ServerType;
import com.opcproxy.security.PasswordCipher;
import com.opcproxy.ui.services.ConnectionService;
import com.opcproxy.ui.services.UserOpcService;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.dialog.Dialog;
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
import com.vaadin.flow.data.validator.StringLengthValidator;
import com.vaadin.flow.theme.lumo.LumoUtility;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.milo.opcua.sdk.server.servicesets.DiscoveryServiceSet;

import java.util.List;

/**
 * Диалог подключения (ТЗ 4.2 §4.8, Этап 2).
 *
 * Изменения против прежней версии:
 *  - passwordField/usernameField УДАЛЕНЫ: пароль живёт только в UserOpc;
 *  - userOpcBox (enabled OPC_DA) + «+» (быстрое создание учётки) + «↻» (обновление);
 *    для НОВОГО подключения выбор обязателен; при редактировании легаси-подключения
 *    допустимо пусто = остаёмся на legacy-кредах (до финальной миграции);
 *  - autoNameCheckbox: имя = host + "_" + ProgID-часть (без \{CLSID});
 *  - Test Connection — асинхронно (Этап 0), кнопка блокируется;
 *  - save() -> ConnectionService.saveWithBinding (легаси-синхронизация + upsert привязки).
 *
 * Поля autoDetect/detectedServers — Этап 4 (Discovery), здесь не добавляются.
 */
@Slf4j
public class ConnectionsDialog extends Dialog {

    private final ConnectionService connectionService;
    private final ConnectionTestService connectionTestService;
    private final UserOpcService userOpcService;
    private final Runnable onSaveCallback;
    // === Этап 4 (ТЗ 4.2 §4.8): автоопределение ===
    private final Checkbox autoDetectCheckbox = new Checkbox("Автоопределение OPC DA-серверов");
    private final ComboBox<OpcDaDiscoveryService.OpcServerDescriptor> detectedServersBox =
            new ComboBox<>("Найденные серверы");
    private final Span hostDomainHint = new Span();   // инфо о резолве домена (T-10)
    private boolean discoveryInFlight = false;
    private final OpcDaDiscoveryService discoveryService;
    private final PasswordCipher passwordCipher;

    private final TextField nameField = new TextField("Connection Name");
    private final Checkbox autoNameCheckbox = new Checkbox("Автоматическое имя (host_ProgID)");
    private final TextField hostField = new TextField("Hostname / IP");
    private final TextField progIdField = new TextField("ProgID or CLSID");
    private final ComboBox<UserOpc> userOpcBox = new ComboBox<>("Учётная запись (UserOPC)");
    private final ComboBox<ReadMode> readModeBox = new ComboBox<>("Default Read Mode");
    private final IntegerField refreshPeriodField = new IntegerField("Refresh Period (ms)");
    private final IntegerField reconnectIntervalField = new IntegerField("Reconnect Interval (ms)");
    private final Checkbox enabledCheckbox = new Checkbox("Enabled");
    private final TextArea descriptionArea = new TextArea("Description");
    private final Button testButton = new Button("Test Connection");

    private final Binder<OpcDaConnection> binder = new Binder<>(OpcDaConnection.class);
    private OpcDaConnection currentConnection;

    public ConnectionsDialog(ConnectionService connectionService,
                             ConnectionTestService connectionTestService,
                             UserOpcService userOpcService,
                             Runnable onSaveCallback, OpcDaDiscoveryService discoveryService, PasswordCipher passwordCipher) {
        this.connectionService = connectionService;
        this.connectionTestService = connectionTestService;
        this.userOpcService = userOpcService;
        this.onSaveCallback = onSaveCallback;
        this.discoveryService = discoveryService;
        this.passwordCipher = passwordCipher;

        setHeaderTitle("OPC DA Connection");
        setCloseOnOutsideClick(false);
        setWidth("580px");

        configureFields();
        configureBinder();
        buildLayout();
    }
    /**
     * T-08: запуск discovery при (галка + host + учётка). Креды UserOpc
     * расшифровываются ЗДЕСЬ, в UI-потоке (быстрый симметричный decrypt),
     * plaintext не покидает лямбду вызова. Дедупликация — флаг discoveryInFlight.
     */
    private void maybeTriggerDiscovery() {
        if (!Boolean.TRUE.equals(autoDetectCheckbox.getValue())) return;
        if (discoveryInFlight) return;
        String host = hostField.getValue();
        UserOpc u = userOpcBox.getValue();
        if (host == null || host.isBlank() || u == null) return;

        discoveryInFlight = true;
        detectedServersBox.setItems(List.of());        // сброс старого списка
        detectedServersBox.setPlaceholder("Поиск…");

        String plainPassword = passwordCipher.decrypt(u.getPasswordEncrypted());
        discoveryService.discoverAsync(host, u.getUsername(), plainPassword, u.getDomain())
                .whenComplete((servers, ex) -> getUI().ifPresent(ui -> ui.access(() -> {
                    discoveryInFlight = false;
                    detectedServersBox.setPlaceholder(null);
                    if (ex != null) {
                        Notification.show("Ошибка поиска: " + ex.getMessage(),
                                4000, Notification.Position.MIDDLE);
                        return;
                    }
                    detectedServersBox.setItems(servers);
                    if (servers.isEmpty()) {
                        detectedServersBox.setPlaceholder("Серверы не найдены");
                        Notification.show("OpcEnum/WMI: серверы не найдены на " + host,
                                3000, Notification.Position.MIDDLE);
                    }
                    // автовариант: лучший кандидат уже в поле после выбора пользователем;
                    // предвыбор первого не делаем — выбор всегда явный
                })));
    }

    /**
     * T-10: подсказка домена по blur хоста. Домен теперь живёт в UserOpc —
     * поле не заполняем, показываем ИНФО под хостом, чтобы выбрать
     * учётку с правильным доменом (отклонение от эскиза 4.1 §4.8, согласовано
     * архитектурой справочника).
     */
    private void maybeResolveDomain() {
        String host = hostField.getValue();
        if (host == null || host.isBlank()) return;
        hostDomainHint.setVisible(true);
        hostDomainHint.setText("Определение домена…");
        discoveryService.resolveDomainAsync(host)
                .whenComplete((domain, ex) -> getUI().ifPresent(ui -> ui.access(() -> {
                    if (domain != null && domain.isPresent()) {
                        hostDomainHint.setText("Домен хоста: " + domain.get()
                                + " — выберите учётку с этим доменом");
                    } else {
                        hostDomainHint.setText("Домен не определён (рабочая группа/нет DNS)");
                    }
                })));
    }
    private void configureFields() {
        nameField.setRequired(true);
        hostField.setRequired(true);
        progIdField.setRequired(true);
        progIdField.setPlaceholder("напр. InSAT.Multi-ProtocolMasterOPCServer.DA\\{CFC40368-8797-4F8D-A939-067A1534A246}");

        refreshUserList();
        userOpcBox.setItemLabelGenerator(u -> u.getUsername()
                + (u.getDomain() == null || u.getDomain().isBlank() ? "" : "@" + u.getDomain()));
        userOpcBox.setWidthFull();

        Button addUserButton = new Button(new Icon(VaadinIcon.PLUS));
        addUserButton.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        addUserButton.setTooltipText("Создать учётку");
        addUserButton.addClickListener(e -> new UserOpcDialog(userOpcService, saved -> {
            refreshUserList();
            userOpcService.findById(saved.getId()).ifPresent(userOpcBox::setValue);
        }).open());

        Button refreshUsersButton = new Button(new Icon(VaadinIcon.REFRESH));
        refreshUsersButton.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        refreshUsersButton.setTooltipText("Обновить список");
        refreshUsersButton.addClickListener(e -> refreshUserList());
        userOpcBoxHelperLayout(addUserButton, refreshUsersButton);

        readModeBox.setItems(ReadMode.values());
        readModeBox.setItemLabelGenerator(Enum::name);
        refreshPeriodField.setMin(100);
        refreshPeriodField.setStep(100);
        reconnectIntervalField.setMin(1000);
        reconnectIntervalField.setStep(1000);
        descriptionArea.setMaxLength(500);

        // --- Автоимя (Т-09) ---
        autoNameCheckbox.addValueChangeListener(e -> updateAutoName());
        hostField.addValueChangeListener(e -> updateAutoName());
        progIdField.addValueChangeListener(e -> updateAutoName());

        // --- Этап 4: автоопределение (T-08) ---
        detectedServersBox.setItemLabelGenerator(OpcDaDiscoveryService.OpcServerDescriptor::displayName);
        detectedServersBox.setWidthFull();
        detectedServersBox.setVisible(false);
        autoDetectCheckbox.addValueChangeListener(e -> {
            boolean on = Boolean.TRUE.equals(e.getValue());
            detectedServersBox.setVisible(on);
            // Источник истины при автоопределении — выбор из списка: поле только для чтения
            // (видимо — пользователь видит, что будет сохранено). Снял галку — ручной ввод.
            progIdField.setReadOnly(on);
            if (on) maybeTriggerDiscovery();
        });
        hostField.addValueChangeListener(e -> maybeTriggerDiscovery());   // смена хоста при галке
        userOpcBox.addValueChangeListener(e -> maybeTriggerDiscovery());  // выбрали учётку — есть креды
        detectedServersBox.addValueChangeListener(e -> {
            var d = e.getValue();
            if (d != null) {
                progIdField.setValue(d.combinedId());   // "ProgID\{CLSID}" — формат И-18
                updateAutoName();
            }
        });
        hostField.addBlurListener(e -> maybeResolveDomain());             // T-10

        hostDomainHint.addClassNames(
                com.vaadin.flow.theme.lumo.LumoUtility.FontSize.XSMALL,
                com.vaadin.flow.theme.lumo.LumoUtility.TextColor.SECONDARY);
        hostDomainHint.setVisible(false);
    }

    /** Строка «комбобокс + кнопки» — вынесено для читаемости configureFields(). */
    private void userOpcBoxHelperLayout(Button add, Button refresh) {
        HorizontalLayout row = new HorizontalLayout(userOpcBox, add, refresh);
        row.setWidthFull();
//        row.setFlexGrow(1, userOpcBox);
        userOpcBoxRow = row;
    }

    private HorizontalLayout userOpcBoxRow;

    private void refreshUserList() {
        userOpcBox.setItems(userOpcService.findAllEnabledByType(ServerType.OPC_DA));
    }

    /** Т-09: имя = host + "_" + ProgID-часть (CLSID-суффикс отбрасываем для читаемости). */
    private void updateAutoName() {
        if (!Boolean.TRUE.equals(autoNameCheckbox.getValue())) return;
        String host = hostField.getValue();
        String progId = progIdField.getValue();
        if (host == null || host.isBlank() || progId == null || progId.isBlank()) return;
        String idPart = progId.split("\\\\")[0];   // "ProgID\{CLSID}" -> "ProgID"
        nameField.setValue(host + "_" + idPart);
    }

    private void configureBinder() {
        binder.forField(nameField)
                .withValidator(new StringLengthValidator("Name must be 1-255 characters", 1, 255))
                .bind(OpcDaConnection::getName, OpcDaConnection::setName);
        binder.forField(hostField)
                .withValidator(new StringLengthValidator("Hostname is required", 1, 255))
                .bind(OpcDaConnection::getHost, OpcDaConnection::setHost);
        binder.forField(progIdField)
                .withValidator(new StringLengthValidator("ProgID/CLSID is required", 1, 255))
                .bind(OpcDaConnection::getProgIdOrClsid, OpcDaConnection::setProgIdOrClsid);
        // userOpcBox НЕ биндим к entity (нет поля) — обрабатываем в save()/testConnection()
        binder.bind(readModeBox, OpcDaConnection::getDefaultReadMode, OpcDaConnection::setDefaultReadMode);
        binder.bind(refreshPeriodField, OpcDaConnection::getDefaultRefreshPeriodMs,
                OpcDaConnection::setDefaultRefreshPeriodMs);
        binder.bind(reconnectIntervalField, OpcDaConnection::getReconnectIntervalMs,
                OpcDaConnection::setReconnectIntervalMs);
        binder.bind(enabledCheckbox, OpcDaConnection::getEnabled, OpcDaConnection::setEnabled);
        binder.bind(descriptionArea, OpcDaConnection::getDescription, OpcDaConnection::setDescription);
    }

    private void buildLayout() {
        VerticalLayout layout = new VerticalLayout();
        layout.setPadding(false);
        layout.setSpacing(true);

        // п.6: имя — на всю ширину; автоимя — отдельной компактной строкой
        nameField.setWidthFull();
        autoNameCheckbox.addClassNames(LumoUtility.Margin.Bottom.XSMALL);

        HorizontalLayout rowHost = new HorizontalLayout(hostField, progIdField);
        rowHost.setWidthFull();
        rowHost.setFlexGrow(1, hostField, progIdField);

        // п.6: UserOPC + «+» + «↻» строго в одну строку, кнопки — на уровне поля
        HorizontalLayout rowUser = userOpcBoxRow;          // собирается в userOpcBoxHelperLayout
        rowUser.setAlignItems(FlexComponent.Alignment.END);
        rowUser.setSpacing(true);

        HorizontalLayout rowMode = new HorizontalLayout(readModeBox, refreshPeriodField,
                reconnectIntervalField);
        rowMode.setWidthFull();
        rowMode.setFlexGrow(1, readModeBox, refreshPeriodField, reconnectIntervalField);

        enabledCheckbox.setWidthFull();
        descriptionArea.setWidthFull();
        descriptionArea.setMinHeight("70px");

        layout.add(nameField, autoNameCheckbox, rowHost, rowUser, rowMode,
                enabledCheckbox, descriptionArea);

        testButton.addThemeVariants(ButtonVariant.LUMO_CONTRAST);
        testButton.addClickListener(e -> testConnection());

        Button saveButton = new Button("Save", e -> save());
        saveButton.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        Button cancelButton = new Button("Cancel", e -> close());
        cancelButton.addThemeVariants(ButtonVariant.LUMO_TERTIARY);

        HorizontalLayout buttons = new HorizontalLayout(testButton, cancelButton, saveButton);
        buttons.setWidthFull();
        buttons.setJustifyContentMode(FlexComponent.JustifyContentMode.BETWEEN);
        buttons.expand(saveButton);

        layout.add(buttons);
        add(layout);
    }

    public void edit(OpcDaConnection connection) {
        if (connection == null) {
            currentConnection = new OpcDaConnection();
            currentConnection.setDefaultReadMode(ReadMode.ASYNC);
            currentConnection.setDefaultRefreshPeriodMs(1000);
            currentConnection.setReconnectIntervalMs(5000);
            currentConnection.setEnabled(true);
            currentConnection.setDomain("");
        } else {
            currentConnection = connection;
        }
        binder.setBean(currentConnection);
        refreshUserList();
        // Предвыбор учётки по существующей привязке (если есть)
        connectionService.findUserBinding(currentConnection.getId())
                .ifPresent(b -> userOpcService.findById(b.getUserOpc().getId())
                        .ifPresent(userOpcBox::setValue));
        setHeaderTitle(connection == null ? "Add Connection" : "Edit Connection");

        open();
        // Этап 4: сброс состояния автоопределения
        autoDetectCheckbox.setValue(false);
        detectedServersBox.setItems(List.of());
        progIdField.setReadOnly(false);
        hostDomainHint.setVisible(false);
    }

    private void save() {
        if (!binder.validate().isOk()) {
            Notification.show("Please fix validation errors", 2000, Notification.Position.MIDDLE);
            return;
        }
        UserOpc selected = userOpcBox.getValue();
        // Новый пароль вводить негде (поле удалено) — учётка обязательна для НОВОГО подключения;
        // для легаси-редактирования пусто = остаёмся на старых кредах
        if (currentConnection.getId() == null && selected == null) {
            Notification.show("Выберите учётную запись UserOPC (или создайте «+»)",
                    3000, Notification.Position.MIDDLE);
            return;
        }
        if (currentConnection.getId() == null
                && connectionService.existsByName(currentConnection.getName())) {
            Notification.show("Connection name must be unique", 3000, Notification.Position.MIDDLE);
            return;
        }

        binder.writeBeanIfValid(currentConnection);
        connectionService.saveWithBinding(currentConnection, selected);
        onSaveCallback.run();
        close();
        Notification.show("Connection saved (подключение устанавливается в фоне)",
                2500, Notification.Position.BOTTOM_END);
    }

    /**
     * Асинхронный тест (Этап 0). Креды пробы:
     *  - выбрана учётка => копируем её креды (ENC как есть) во временную entity c id=null
     *    => резолвер уйдёт в legacy-ветку пробы и расшифрует их;
     *  - не выбрана (легаси-редактирование) => проба по сохранённой entity (привязка/легаси из БД).
     */
    private void testConnection() {
        if (!binder.validate().isOk()) {
            Notification.show("Заполните обязательные поля", 2000, Notification.Position.MIDDLE);
            return;
        }
        binder.writeBeanIfValid(currentConnection);
        UserOpc selected = userOpcBox.getValue();

        OpcDaConnection probe;
        if (selected != null) {
            probe = new OpcDaConnection();
            probe.setName(currentConnection.getName());
            probe.setHost(currentConnection.getHost());
            probe.setProgIdOrClsid(currentConnection.getProgIdOrClsid());
            probe.setUsername(selected.getUsername());
            probe.setDomain(selected.getDomain() != null ? selected.getDomain() : "");
            probe.setPasswordEncrypted(selected.getPasswordEncrypted()); // ENC без расшифровки
        } else if (currentConnection.getId() != null) {
            probe = connectionService.findById(currentConnection.getId())
                    .orElse(currentConnection);
        } else {
            Notification.show("Выберите учётную запись для теста", 3000, Notification.Position.MIDDLE);
            return;
        }

        testButton.setEnabled(false);
        testButton.setText("Проверка...");
        connectionTestService.testAsync(probe)
                .whenComplete((result, ex) -> getUI().ifPresent(ui -> ui.access(() -> {
                    testButton.setEnabled(true);
                    testButton.setText("Test Connection");
                    if (ex != null) {
                        Notification.show("Ошибка: " + ex.getMessage(),
                                5000, Notification.Position.MIDDLE);
                    } else {
                        Notification.show(result.message(),
                                result.success() ? 3000 : 6000, Notification.Position.MIDDLE);
                    }
                })));
    }
}