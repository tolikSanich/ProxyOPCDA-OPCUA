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

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Диалог подключения (ТЗ 4.2 §4.8 + правки: поиск/раздельные поля/предупреждение).
 *
 *  - п.1: ЯВНАЯ кнопка поиска серверов по введённому host (заменила чекбокс):
 *    OpcEnum/WMI -> ComboBox с "ProgID\{CLSID}"; выбор заполняет оба поля;
 *  - п.2: ProgID и CLSID — РАЗДЕЛЬНЫЕ поля; в entity собираются в
 *    progIdOrClsid формата "ProgID\{CLSID}" (И-18), либо "ProgID", либо "{CLSID}";
 *  - п.3: если оба поля заполнены и есть результаты поиска по текущему host —
 *    проверяется соответствие пары (реестр удалённой машины локально нечитаем,
 *    поэтому источник истины — discovery-список). При несоответствии:
 *    красная подсказка под полями + Notification; сохранение НЕ блокируется
 *    (CLSID может быть указан намеренно), но напоминание выводится;
 *  - Test Connection — асинхронно; save -> saveWithBinding.
 */
@Slf4j
public class ConnectionsDialog extends Dialog {

    /** Формат CLSID: {8-4-4-4-12} hex, фигурные скобки опциональны. */
    private static final Pattern CLSID_PATTERN = Pattern.compile(
            "^\\{?[0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{12}\\}?$");

    private final ConnectionService connectionService;
    private final ConnectionTestService connectionTestService;
    private final UserOpcService userOpcService;
    private final Runnable onSaveCallback;
    private final OpcDaDiscoveryService discoveryService;
    private final PasswordCipher passwordCipher;

    // --- п.2: раздельная идентификация сервера ---
    private final TextField progIdField = new TextField("ProgID");
    private final TextField clsidField = new TextField("CLSID");
    /** п.3: предупреждение о несоответствии ProgID <-> CLSID. */
    private final Span mismatchWarning = new Span();
    /** п.3-ред: СТРОГАЯ проверка соответствия — только по явному желанию пользователя. */
    private final Checkbox checkIdsCheckbox = new Checkbox("Проверять соответствие ProgID ↔ CLSID");
    // --- п.1: поиск серверов по host ---
    private final Button searchButton = new Button(new Icon(VaadinIcon.SEARCH));
    private final ComboBox<OpcDaDiscoveryService.OpcServerDescriptor> detectedServersBox =
            new ComboBox<>("Найденные серверы");
    /** Результаты последнего поиска по host — база проверки соответствия. */
    private List<OpcDaDiscoveryService.OpcServerDescriptor> lastFoundServers = List.of();
    private boolean discoveryInFlight = false;

    private final Span hostDomainHint = new Span();

    private final TextField nameField = new TextField("Connection Name");
    private final Checkbox autoNameCheckbox = new Checkbox("Автоматическое имя (host_ProgID)");
    private final TextField hostField = new TextField("Hostname / IP");
    private final ComboBox<UserOpc> userOpcBox = new ComboBox<>("Учётная запись (UserOPC)");
    private final ComboBox<ReadMode> readModeBox = new ComboBox<>("Default Read Mode");
    private final IntegerField refreshPeriodField = new IntegerField("Refresh Period (ms)");
    private final IntegerField reconnectIntervalField = new IntegerField("Reconnect Interval (ms)");
    private final Checkbox enabledCheckbox = new Checkbox("Enabled");
    private final TextArea descriptionArea = new TextArea("Description");
    private final Button testButton = new Button("Test Connection");

    private final Checkbox simulateWhenOfflineCheckbox =
            new Checkbox("Имитация при недоступном сервере");
    private final Checkbox disableSessionSecurityCheckbox =
            new Checkbox("Отключить NTLM session security (sign/seal)");

    private final Binder<OpcDaConnection> binder = new Binder<>(OpcDaConnection.class);
    private OpcDaConnection currentConnection;

    public ConnectionsDialog(ConnectionService connectionService,
                             ConnectionTestService connectionTestService,
                             UserOpcService userOpcService,
                             Runnable onSaveCallback,
                             OpcDaDiscoveryService discoveryService,
                             PasswordCipher passwordCipher) {
        this.connectionService = connectionService;
        this.connectionTestService = connectionTestService;
        this.userOpcService = userOpcService;
        this.onSaveCallback = onSaveCallback;
        this.discoveryService = discoveryService;
        this.passwordCipher = passwordCipher;

        setHeaderTitle("OPC DA Connection");
        setCloseOnOutsideClick(false);
        setWidth("620px");

        configureFields();
        configureBinder();
        buildLayout();
    }

    private void configureFields() {
        nameField.setRequired(true);
        hostField.setRequired(true);
        progIdField.setPlaceholder("напр. OPC.OpcTestServer_x64.1");
        progIdField.setClearButtonVisible(true);
        // п.2-ред: канонический hex без скобок (автовыбор тоже кладёт без { })
        clsidField.setPlaceholder("напр. F8582CF8-88FB-11DA-A5ED-0060B0692061");
        clsidField.setClearButtonVisible(true);

        searchButton.addThemeVariants(ButtonVariant.LUMO_PRIMARY, ButtonVariant.LUMO_SMALL);
        searchButton.setTooltipText("Найти зарегистрированные OPC DA-серверы на хосте");
        searchButton.addClickListener(e -> runDiscovery());

        detectedServersBox.setItemLabelGenerator(
                OpcDaDiscoveryService.OpcServerDescriptor::combinedId);   // список: "ProgID\{CLSID}"
        detectedServersBox.setPlaceholder("Нажмите 🔍 для поиска по host");
        detectedServersBox.setClearButtonVisible(true);
        detectedServersBox.addValueChangeListener(e -> {
            var d = e.getValue();
            if (d != null) {
                progIdField.setValue(d.progId() != null ? d.progId() : "");
                // п.2-ред: БЕЗ фигурных скобок — d.clsId() из discovery уже чистый
                clsidField.setValue(d.clsId() != null ? d.clsId() : "");
                updateAutoName();
                checkProgIdClsidMatch();
            }
        });

        // Ручной ввод: пересчёт только в строгом режиме (чекбокс)
        progIdField.addValueChangeListener(e -> {
            updateAutoName();
            checkProgIdClsidMatch();
        });
        clsidField.addValueChangeListener(e -> checkProgIdClsidMatch());

        mismatchWarning.getStyle().set("color", "var(--lumo-error-color)");
        mismatchWarning.addClassNames(LumoUtility.FontSize.XSMALL);
        mismatchWarning.setVisible(false);

        // Переключение режима: включили — сразу проверить текущую пару;
        // выключили — снять индикацию
        checkIdsCheckbox.addValueChangeListener(e -> {
            if (Boolean.TRUE.equals(e.getValue())) {
                checkProgIdClsidMatch();
            } else {
                mismatchWarning.setVisible(false);
            }
        });

        hostField.addValueChangeListener(e -> {
            invalidateDiscovery();
            updateAutoName();
        });

        refreshUserList();
        userOpcBox.setItemLabelGenerator(u -> u.getUsername()
                + (u.getDomain() == null || u.getDomain().isBlank() ? "" : "@" + u.getDomain()));
        userOpcBox.setWidthFull();

        Button addUserButton = new Button(new Icon(VaadinIcon.PLUS));
        addUserButton.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        addUserButton.setTooltipText("Создать учётку");
        addUserButton.addClickListener(e -> {
            UserOpcDialog d = new UserOpcDialog(userOpcService, saved -> {
                refreshUserList();
                userOpcService.findById(saved.getId()).ifPresent(userOpcBox::setValue);
            });
            d.edit(null);   // ФИКС: edit() — единственная легальная точка входа диалога;
            // инициализирует currentUser=new UserOpc(), биндит и открывает
        });

        Button refreshUsersButton = new Button(new Icon(VaadinIcon.REFRESH));
        refreshUsersButton.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        refreshUsersButton.setTooltipText("Обновить список");
        refreshUsersButton.addClickListener(e -> {
            refreshUserList(); // Принудительно грузим ВСЕХ
            Notification.show("Загружены все доступные учётные записи", 2000, Notification.Position.BOTTOM_END);
        });
        userOpcBoxHelperLayout(addUserButton, refreshUsersButton);

        readModeBox.setItems(ReadMode.values());
        readModeBox.setItemLabelGenerator(Enum::name);
        refreshPeriodField.setMin(100);
        refreshPeriodField.setStep(100);
        reconnectIntervalField.setMin(1000);
        reconnectIntervalField.setStep(1000);
        descriptionArea.setMaxLength(500);

        simulateWhenOfflineCheckbox.setHelperText(
                "Если включено — теги с имитацией продолжают передавать данные, " +
                        "когда OPC DA сервер недоступен. Если выключено — гаснут в Bad_NotConnected.");
        disableSessionSecurityCheckbox.setHelperText(
                "Для целей, отвергающих подписанный DCOM-канал (0x80010111 / DeltaV). "
                        + "Отключает sign/seal только для этого подключения.");
        autoNameCheckbox.addValueChangeListener(e -> updateAutoName());
        hostField.addBlurListener(e -> {
            maybeResolveDomain();
            filterUsersByHost();
        });


        hostDomainHint.addClassNames(LumoUtility.FontSize.XSMALL, LumoUtility.TextColor.SECONDARY);
        hostDomainHint.setVisible(false);
    }

    // ------------------------------------------------------------------
    // п.1: поиск серверов по host
    // ------------------------------------------------------------------

    /** Явный запуск discovery (кнопка). Креды — из выбранной учётки UserOpc. */
    private void runDiscovery() {

        if (discoveryInFlight) return;
        String host = hostField.getValue();
        if (host == null || host.isBlank()) {
            Notification.show("Введите Hostname / IP для поиска", 2500, Notification.Position.MIDDLE);
            return;
        }
        UserOpc u = userOpcBox.getValue();
        if (u == null) {
            Notification.show("Выберите учётную запись UserOPC (креды для OpcEnum/DCOM)",
                    3000, Notification.Position.MIDDLE);
            return;
        }

        discoveryInFlight = true;
        searchButton.setEnabled(false);
        detectedServersBox.setItems(List.of());
        detectedServersBox.setPlaceholder("Поиск…");

        String plainPassword = passwordCipher.decrypt(u.getPasswordEncrypted());
        discoveryService.discoverAsync(host, u.getUsername(), plainPassword, u.getDomain())
                .whenComplete((servers, ex) -> getUI().ifPresent(ui -> ui.access(() -> {
                    discoveryInFlight = false;
                    searchButton.setEnabled(true);
                    detectedServersBox.setPlaceholder("Нажмите 🔍 для поиска по host");
                    if (ex != null) {
                        Notification.show("Ошибка поиска: " + ex.getMessage(),
                                4000, Notification.Position.MIDDLE);
                        return;
                    }
                    lastFoundServers = servers;
                    detectedServersBox.setItems(servers);
                    if (servers.isEmpty()) {
                        detectedServersBox.setPlaceholder("Серверы не найдены");
                        // ФИКС UX (Linux-прогон 08.10): «не найдены» без причины
                        // вводил в ступор. Подсказываем ОБА пути: диагностику сети
                        // и ручной ввод ProgID\{CLSID} — discovery для чтения не нужен.
                        Notification.show("OpcEnum/WMI: серверы не найдены на " + host
                                        + ". Проверьте доступность хоста (порт 135), DCOM и hosts-резолв; "
                                        + "сервер можно указать вручную в формате ProgID\\{CLSID}.",
                                6000, Notification.Position.MIDDLE);
                    } else {
                        Notification.show("Найдено серверов: " + servers.size(),
                                2000, Notification.Position.BOTTOM_END);
                    }
                    // поля могли быть заполнены ДО поиска — проверяем теперь
                    checkProgIdClsidMatch();
                })));
    }

    /** Результаты поиска принадлежат конкретному host — при смене host сбрасываем. */
    private void invalidateDiscovery() {
        lastFoundServers = List.of();
        detectedServersBox.setValue(null);
        detectedServersBox.setItems(List.of());
        detectedServersBox.setPlaceholder("Нажмите 🔍 для поиска по host");
        mismatchWarning.setVisible(false);
    }

    // ------------------------------------------------------------------
    // п.3: проверка соответствия ProgID <-> CLSID
    // ------------------------------------------------------------------
    /**
     * п.3-ред: проверка ТОЛЬКО при установленном чекбоксе (строгий режим).
     * Источник соответствия — реестр удалённого хоста через результаты поиска
     * (локально пара ProID↔CLSID недоступна — см. WinAPI ProgIDFromCLSID,
     * который читает именно реестр, delphiexpert.ru/progidfromclsid.html).
     * Двунаправленно: progId->clsid и clsid->progId.
     */
    private void checkProgIdClsidMatch() {
        mismatchWarning.setVisible(false);
        if (!Boolean.TRUE.equals(checkIdsCheckbox.getValue())) return;   // строгий режим выключен
        String progId = progIdField.getValue() == null ? "" : progIdField.getValue().trim();
        String clsid = normalizedClsid();
        if (progId.isEmpty() || clsid == null || lastFoundServers.isEmpty()) return;

        for (var d : lastFoundServers) {
            if (d.progId() != null && d.progId().equalsIgnoreCase(progId)) {
                if (d.clsId() != null && !d.clsId().equalsIgnoreCase(clsid)) {
                    showMismatch("ProgID '" + progId + "' на этом хосте соответствует CLSID "
                            + d.clsId() + ", а указан " + clsid);
                }
                return;
            }
        }
        for (var d : lastFoundServers) {
            if (clsid.equalsIgnoreCase(d.clsId())) {
                showMismatch("CLSID " + clsid + " соответствует ProgID '" + d.progId()
                        + "', а указан '" + progId + "'");
                return;
            }
        }
        // Пара не найдена в списке — проверить нечем, молчим (нужен свежий поиск)
    }

    private void showMismatch(String text) {
        mismatchWarning.setText("⚠ " + text);
        mismatchWarning.setVisible(true);
        Notification.show(text, 5000, Notification.Position.MIDDLE);
    }

    // ------------------------------------------------------------------
    // п.2: сборка/разбор "ProgID\{CLSID}"
    // ------------------------------------------------------------------

    /** Нормализованный CLSID (без скобок, верхний регистр) или null. */
    private String normalizedClsid() {
        String v = clsidField.getValue();
        if (v == null || v.isBlank()) return null;
        String s = v.trim();
        if (!CLSID_PATTERN.matcher(s).matches()) return null;   // не CLSID — не сравниваем
        return s.replace("{", "").replace("}", "").toUpperCase(Locale.ROOT);
    }

    /** Для entity: "ProgID\{CLSID}" (И-18) / "ProgID" / "{CLSID}" / "". */
    private String combineIds() {
        String progId = progIdField.getValue() == null ? "" : progIdField.getValue().trim();
        String clsid = normalizedClsid();
        if (!progId.isEmpty() && clsid != null) return progId + "\\{" + clsid + "}";
        if (!progId.isEmpty()) return progId;
        if (clsid != null) return "{" + clsid + "}";
        return "";
    }

    /** Разбор значения entity на раздельные поля (при edit()). */
    private void applyIdsToFields(String combined) {
        progIdField.clear();
        clsidField.clear();
        if (combined == null || combined.isBlank()) return;
        String s = combined.trim();
        int bs = s.lastIndexOf('\\');
        if (bs > 0) {
            String prog = s.substring(0, bs).trim();
            String cl = s.substring(bs + 1).trim();
            if (CLSID_PATTERN.matcher(cl).matches()) {
                progIdField.setValue(prog);
                clsidField.setValue(cl);
            } else {
                progIdField.setValue(s);   // '\' не разделяет пару — всё в ProgID
            }
        } else if (CLSID_PATTERN.matcher(s).matches()) {
            clsidField.setValue(s);
        } else {
            progIdField.setValue(s);
        }
    }

    // ------------------------------------------------------------------

    private void userOpcBoxHelperLayout(Button add, Button refresh) {
        HorizontalLayout row = new HorizontalLayout(userOpcBox, add, refresh);
        row.setWidthFull();
        userOpcBoxRow = row;
    }

    private HorizontalLayout userOpcBoxRow;

    private void refreshUserList() {
        userOpcBox.setItems(userOpcService.findAllEnabledByType(ServerType.OPC_DA));
    }
    // Показывает ТОЛЬКО учётки, использованные на данном хосте
    private void filterUsersByHost() {
        String host = hostField.getValue();
        var filtered = userOpcService.findEnabledByHost(host);
        userOpcBox.setItems(filtered);

        // Если для этого хоста ничего не найдено, подсказываем пользователю
        if (host != null && !host.isBlank() && filtered.isEmpty()) {
            Notification.show("Для хоста " + host + " не найдено сохранённых учёток. Нажмите «Обновить» (или создайте новую «+»)",
                    5000, Notification.Position.MIDDLE);
        }
    }
    /** Т-09: имя = host + "_" + ProgID. */
    private void updateAutoName() {
        if (!Boolean.TRUE.equals(autoNameCheckbox.getValue())) return;
        String host = hostField.getValue();
        String progId = progIdField.getValue();
        if (host == null || host.isBlank() || progId == null || progId.isBlank()) return;
        nameField.setValue(host + "_" + progId.trim());
    }

    /** T-10: подсказка домена (домен живёт в UserOpc — только инфо). */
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

    private void configureBinder() {
        binder.forField(nameField)
                .withValidator(new StringLengthValidator("Name must be 1-255 characters", 1, 255))
                .bind(OpcDaConnection::getName, OpcDaConnection::setName);
        binder.forField(hostField)
                .withValidator(new StringLengthValidator("Hostname is required", 1, 255))
                .bind(OpcDaConnection::getHost, OpcDaConnection::setHost);
        // progId/clsid НЕ биндим: два UI-поля -> один атрибут entity (собираем в save/test)
        binder.bind(readModeBox, OpcDaConnection::getDefaultReadMode, OpcDaConnection::setDefaultReadMode);
        binder.bind(refreshPeriodField, OpcDaConnection::getDefaultRefreshPeriodMs,
                OpcDaConnection::setDefaultRefreshPeriodMs);
        binder.bind(reconnectIntervalField, OpcDaConnection::getReconnectIntervalMs,
                OpcDaConnection::setReconnectIntervalMs);
        binder.bind(enabledCheckbox, OpcDaConnection::getEnabled, OpcDaConnection::setEnabled);
        binder.bind(simulateWhenOfflineCheckbox,
                OpcDaConnection::getSimulateWhenOffline,
                OpcDaConnection::setSimulateWhenOffline);
        disableSessionSecurityCheckbox.setHelperText(
                "Для целей, отвергающих подписанный DCOM-канал (0x80010111 / DeltaV). "
                        + "Отключает sign/seal только для этого подключения.");
        binder.bind(descriptionArea, OpcDaConnection::getDescription, OpcDaConnection::setDescription);
    }

    private void buildLayout() {
        VerticalLayout layout = new VerticalLayout();
        layout.setPadding(false);
        layout.setSpacing(true);

        nameField.setWidthFull();
        autoNameCheckbox.addClassNames(LumoUtility.Margin.Bottom.XSMALL);

        // host + кнопка поиска (п.1)
        HorizontalLayout rowHost = new HorizontalLayout(hostField, searchButton);
        rowHost.setWidthFull();
        rowHost.setFlexGrow(1, hostField);
        rowHost.setAlignItems(FlexComponent.Alignment.END);
        hostDomainHint.setWidthFull();

        // найденные серверы (п.1) — "ProgID\{CLSID}"
        detectedServersBox.setWidthFull();

        // раздельные ProgID / CLSID (п.2) + строгая проверка (п.3-ред) + предупреждение
        checkIdsCheckbox.addClassNames(LumoUtility.FontSize.SMALL);
        HorizontalLayout rowIds = new HorizontalLayout(progIdField, clsidField);
        rowIds.setWidthFull();
        rowIds.setFlexGrow(1, progIdField, clsidField);
        mismatchWarning.setWidthFull();

        HorizontalLayout rowUser = userOpcBoxRow;
        rowUser.setAlignItems(FlexComponent.Alignment.END);
        rowUser.setSpacing(true);

        HorizontalLayout rowMode = new HorizontalLayout(readModeBox, refreshPeriodField,
                reconnectIntervalField);
        rowMode.setWidthFull();
        rowMode.setFlexGrow(1, readModeBox, refreshPeriodField, reconnectIntervalField);

        enabledCheckbox.setWidthFull();
        descriptionArea.setWidthFull();
        descriptionArea.setMinHeight("70px");

        // ... в layout.add(...) вместо прежних rowIds, mismatchWarning:
        layout.add(nameField, autoNameCheckbox, rowHost, hostDomainHint,
                detectedServersBox, checkIdsCheckbox, rowIds, mismatchWarning, rowUser,
                rowMode, enabledCheckbox, simulateWhenOfflineCheckbox, disableSessionSecurityCheckbox, descriptionArea);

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
        filterUsersByHost();
        connectionService.findUserBinding(currentConnection.getId())
                .ifPresent(b -> userOpcService.findById(b.getUserOpc().getId())
                        .ifPresent(userOpcBox::setValue));
        applyIdsToFields(connection != null ? connection.getProgIdOrClsid() : null);
        invalidateDiscovery();          // результаты поиска не переживают открытие диалога
        checkIdsCheckbox.setValue(false);   // каждый новый диалог начинает без строгого режима
        hostDomainHint.setVisible(false);
        setHeaderTitle(connection == null ? "Add Connection" : "Edit Connection");
        open();
    }

    /**
     * Валидация идентификаторов: формат CLSID + (в строгом режиме) отсутствие
     * несоответствия. Возвращает combined "ProgID\{CLSID}" или null (блок).
     */
    private String validatedCombinedIds() {
        if (clsidField.getValue() != null && !clsidField.getValue().isBlank()
                && normalizedClsid() == null) {
            Notification.show("Некорректный формат CLSID (ожидается 8-4-4-4-12 hex)",
                    3000, Notification.Position.MIDDLE);
            return null;
        }
        if (Boolean.TRUE.equals(checkIdsCheckbox.getValue()) && mismatchWarning.isVisible()) {
            Notification.show("Несоответствие ProgID ↔ CLSID — исправьте пару "
                            + "или снимите галочку проверки",
                    4000, Notification.Position.MIDDLE);
            return null;   // строгий режим: блок. Чтобы только предупреждало — убрать этот блок
        }
        String combined = combineIds();
        if (combined.isEmpty()) {
            Notification.show("Укажите ProgID и/или CLSID", 3000, Notification.Position.MIDDLE);
            return null;
        }
        return combined;
    }


    private void save() {
        if (!binder.validate().isOk()) {
            Notification.show("Please fix validation errors", 2000, Notification.Position.MIDDLE);
            return;
        }
        String combined = validatedCombinedIds();
        if (combined == null) return;

        UserOpc selected = userOpcBox.getValue();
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
        currentConnection.setProgIdOrClsid(combined);
        if (mismatchWarning.isVisible()) {
            // Сохранение не блокируем (CLSID может быть указан намеренно) — напоминаем
            Notification.show("Сохранено с предупреждением: ProgID/CLSID не соответствуют друг другу",
                    4000, Notification.Position.MIDDLE);
        }
        connectionService.saveWithBinding(currentConnection, selected);
        onSaveCallback.run();
        close();
        Notification.show("Connection saved (подключение устанавливается в фоне)",
                2500, Notification.Position.BOTTOM_END);
    }

    private void testConnection() {
        if (!binder.validate().isOk()) {
            Notification.show("Заполните обязательные поля", 2000, Notification.Position.MIDDLE);
            return;
        }
        String combined = validatedCombinedIds();
        if (combined == null) return;
        binder.writeBeanIfValid(currentConnection);
        currentConnection.setProgIdOrClsid(combined);
        UserOpc selected = userOpcBox.getValue();

        OpcDaConnection probe;
        if (selected != null) {
            probe = new OpcDaConnection();
            probe.setName(currentConnection.getName());
            probe.setHost(currentConnection.getHost());
            probe.setProgIdOrClsid(combined);
            probe.setUsername(selected.getUsername());
            probe.setDomain(selected.getDomain() != null ? selected.getDomain() : "");
            probe.setPasswordEncrypted(selected.getPasswordEncrypted());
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