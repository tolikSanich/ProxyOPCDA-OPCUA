package com.opcproxy.ui.views;

import com.opcproxy.config.AppRestartService;
import com.opcproxy.config.OpcUaConfig;
import com.opcproxy.config.UaCertificateManager;
import com.opcproxy.csv.CsvFormatService;
import com.opcproxy.mqtt.EmbeddedMqttBrokerService;
import com.opcproxy.security.HttpsKeystoreService;
import com.opcproxy.settings.SettingsService;
import com.vaadin.flow.component.upload.Upload;
import com.vaadin.flow.server.streams.UploadHandler;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggerConfiguration;
import com.opcproxy.mqtt.MqttPublisherService;
import com.opcproxy.mqtt.MqttSettingsApplier;
import com.opcproxy.security.CertificateService;
import com.opcproxy.security.PasswordCipher;
import com.opcproxy.ui.MainLayout;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.checkbox.CheckboxGroup;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.confirmdialog.ConfirmDialog;
import com.vaadin.flow.component.formlayout.FormLayout;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.html.H2;
import com.vaadin.flow.component.html.H3;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.Icon;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.tabs.Tab;
import com.vaadin.flow.component.tabs.Tabs;
import com.vaadin.flow.component.textfield.IntegerField;
import com.vaadin.flow.component.textfield.PasswordField;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.data.provider.ListDataProvider;
import com.vaadin.flow.router.PageTitle;
import com.vaadin.flow.router.Route;
import com.vaadin.flow.theme.lumo.LumoUtility;
import jakarta.annotation.security.PermitAll;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.springframework.boot.logging.LoggingSystem;

import java.util.*;
import java.util.stream.Collectors;

@Slf4j
@PageTitle("Settings")
@Route(value = "settings", layout = MainLayout.class)
@PermitAll
public class SettingsView extends VerticalLayout {

    private final SettingsService settingsService;
    private final OpcUaConfig opcUaConfig;
    private final UaCertificateManager uaCertificateManager;
    private final MqttPublisherService mqttPublisherService;
    private final CertificateService certificateService;
    private final  PasswordCipher passwordCipher;
    private final MqttSettingsApplier mqttSettingsApplier;
    private final EmbeddedMqttBrokerService embeddedBrokerService;
    private final LoggingSystem loggingSystem;
    private final Tabs tabs = new Tabs();
    private final VerticalLayout content = new VerticalLayout();

    // ---- OPC UA поля ----
    private final IntegerField opcUaPortField = new IntegerField("Порт");
    private final Button createCertButton = new Button("Создать сертификат");
    private final Checkbox opcUaAnonymousCheckbox = new Checkbox("Анонимный");
    private final TextField opcUaUsernameField = new TextField("Логин");
    private final PasswordField opcUaPasswordField = new PasswordField("Пароль");
    private final Checkbox opcUaTrustAllCheckbox = new Checkbox("Доверять всем");
    private final CheckboxGroup<String> opcUaPoliciesGroup = new CheckboxGroup<>("Политики безопасности");
    private final CheckboxGroup<String> opcUaModesGroup = new CheckboxGroup<>("Режимы сообщений (для защищённых политик)");
    private final TextField opcUaRootNodeField = new TextField("Название корневого узла");

    // ---- OPC DA поля ----
    private final IntegerField opcDaRefreshField = new IntegerField("Default Refresh Period (ms)");
    private final IntegerField opcDaReconnectField = new IntegerField("Reconnect Interval (ms)");
    private final IntegerField opcDaMaxConnField = new IntegerField("Max Connections");
    private final IntegerField opcDaTimeoutField = new IntegerField("Connection Timeout (ms)");

    // ---- Контейнеры вкладок (собираются один раз) ----
    private final VerticalLayout opcUaContent     = new VerticalLayout();
    private final VerticalLayout mqttContent      = new VerticalLayout();
    private final VerticalLayout opcDaContent     = new VerticalLayout();
    private final VerticalLayout certContent      = new VerticalLayout();
    private final VerticalLayout securityContent  = new VerticalLayout();
    private final VerticalLayout logsContent      = new VerticalLayout();
    private final VerticalLayout restartContent   = new VerticalLayout();

    private final VerticalLayout csvContent = new VerticalLayout();

    private final VerticalLayout httpsContent = new VerticalLayout();
    private final HttpsKeystoreService httpsKeystoreService;

    private final ComboBox<String> csvDelimiterBox =
            new ComboBox<>("Разделитель колонок");
    private final ComboBox<String> csvCharsetWinBox =
            new ComboBox<>("Кодировка (Windows)");
    private final ComboBox<String> csvCharsetLinuxBox =
            new ComboBox<>("Кодировка (Linux)");
    private final CsvFormatService csvFormatService;   // + параметр конструктора

    private final AppRestartService restartService;

    public SettingsView(SettingsService settingsService,
                        OpcUaConfig opcUaConfig,
                        UaCertificateManager uaCertificateManager,
                        MqttPublisherService mqttPublisherService,
                        CertificateService certificateService, PasswordCipher passwordCipher,
                        MqttSettingsApplier mqttSettingsApplier,
                        EmbeddedMqttBrokerService embeddedBrokerService,
                        LoggingSystem loggingSystem, CsvFormatService csvFormatService,
                        AppRestartService restartService,
                        HttpsKeystoreService httpsKeystoreService) {
        this.settingsService = settingsService;
        this.opcUaConfig = opcUaConfig;
        this.uaCertificateManager = uaCertificateManager;
        this.mqttPublisherService = mqttPublisherService;
        this.certificateService = certificateService;
        this.passwordCipher = passwordCipher;
        this.mqttSettingsApplier = mqttSettingsApplier;
        this.embeddedBrokerService = embeddedBrokerService;
        this.loggingSystem = loggingSystem;
        this.csvFormatService = csvFormatService;
        this.restartService = restartService;
        this.httpsKeystoreService = httpsKeystoreService;

        addClassNames(LumoUtility.Padding.MEDIUM, LumoUtility.Gap.MEDIUM);
        setSizeFull();
        createHeader();
        createTabs();
        loadSettings();
    }

    private void createHeader() {
        H2 title = new H2("System Settings");
        title.addClassNames(LumoUtility.Margin.Bottom.NONE);
        add(title);
    }

    private void createTabs() {
        Tab opcUaTab       = new Tab("OPC UA");
        Tab mqttTab        = new Tab("MQTT");
        Tab opcDaTab       = new Tab("OPC DA");
        Tab csvTab         = new Tab("CSV");
        Tab httpsTab       = new Tab("HTTPS");
        Tab certificatesTab = new Tab("Сертификаты");
        Tab securityTab    = new Tab("Security");
        Tab logsTab        = new Tab("Logs");
        Tab restartTab     = new Tab("Restart");

        tabs.add(opcUaTab, mqttTab, opcDaTab, csvTab, httpsTab, certificatesTab,
                securityTab, logsTab, restartTab);
        tabs.addSelectedChangeListener(e -> {
            Tab selected = tabs.getSelectedTab();
            content.removeAll();
            if (selected == opcUaTab)             content.add(opcUaContent);
            else if (selected == mqttTab)         content.add(mqttContent);
            else if (selected == opcDaTab)        content.add(opcDaContent);
            else if (selected == csvTab)          content.add(csvContent);
            else if (selected == httpsTab)        content.add(httpsContent);
            else if (selected == certificatesTab) content.add(certContent);
            else if (selected == securityTab)     content.add(securityContent);
            else if (selected == logsTab)         content.add(logsContent);
            else if (selected == restartTab)      content.add(restartContent);
        });
        add(tabs);

        content.setSizeFull();
        add(content);

        buildOpcUaContent();
        buildMqttContent();
        buildOpcDaContent();
        buildCsvContent();
        buildHttpsContent();
        buildCertificatesContent();
        buildSecurityContent();
        buildLogsContent();
        buildRestartContext();

        content.add(opcUaContent);
    }
    /**
     * TLS веб-интерфейса. Включение — переключателем app.https.enabled
     * (yml или env APP_HTTPS_ENABLED=true) + перезапуск: Tomcat читает
     * параметры хранилища до подъёма контекста, на горячую их не сменить.
     */
    private void buildHttpsContent() {
        httpsContent.setPadding(false);
        httpsContent.setSpacing(true);
        httpsContent.setMaxWidth("820px");

        H3 title = new H3("HTTPS — TLS веб-интерфейса");
        Span state = new Span();
        state.addClassNames(LumoUtility.FontWeight.BOLD);

        Span howTo = new Span("Включение: app.https.enabled=true (application.yml) "
                + "или переменная окружения APP_HTTPS_ENABLED=true, затем Settings → Restart. "
                + "Порт по умолчанию 8443 (app.https.port). "
                + "Пароль хранилища — только из env HTTPS_KEYSTORE_PASSWORD.");
        howTo.addClassNames(LumoUtility.FontSize.SMALL, LumoUtility.TextColor.SECONDARY);

        FormLayout info = new FormLayout();
        info.setResponsiveSteps(new FormLayout.ResponsiveStep("0", 1));

        Runnable refresh = () -> {
            var cert = httpsKeystoreService.info();
            state.setText(cert.isPresent()
                    ? "Хранилище готово: " + httpsKeystoreService.path().toAbsolutePath()
                    : "Хранилище НЕ создано: " + httpsKeystoreService.path().toAbsolutePath());
            state.getStyle().set("color", cert.isPresent()
                    ? "var(--lumo-success-color)" : "var(--lumo-warning-color)");
            info.removeAll();
            cert.ifPresentOrElse(c -> {
                info.addFormItem(new Span(c.subject()), "Subject");
                info.addFormItem(new Span(c.issuer()), "Issuer");
                info.addFormItem(new Span(c.validFrom() + " … " + c.validTo()), "Срок действия");
                info.addFormItem(new Span(c.selfSigned() ? "self-signed (браузер предупредит)"
                        : "выдан внешним CA"), "Тип");
                info.addFormItem(new Span(c.keyAlgorithm() + " " + c.keySize() + " бит"
                        + (c.weakKey() ? " ⚠️ слабо" : "")), "Ключ");
                info.addFormItem(new Span(c.sans().isEmpty() ? "—" : String.join(", ", c.sans())),
                        "SAN (DNS/IP)");
                info.addFormItem(new Span(c.expired() ? "❌ истёк"
                        : c.expiresSoon() ? "⚠️ истекает < 30 дней" : "✅ действителен"), "Статус");
            }, () -> info.addFormItem(new Span("—"), "Сертификат"));
        };

        TextField cnField = new TextField("Common Name (пусто = имя хоста)");
        cnField.setWidthFull();
        cnField.setPlaceholder("например, gateway.plant.local");

        Button generate = new Button("Создать self-signed", new Icon(VaadinIcon.PLUS));
        generate.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        generate.addClickListener(e -> {
            ConfirmDialog d = new ConfirmDialog();
            d.setHeader("Создать TLS-сертификат");
            d.setText("Будет создан self-signed сертификат для веб-интерфейса в pki/https/. "
                    + "Существующий файл будет перезаписан. Браузеры покажут предупреждение, "
                    + "пока сертификат не добавлен в доверенные ОС. Продолжить?");
            d.setCancelable(true);
            d.setConfirmText("Создать");
            d.addConfirmListener(ev -> {
                try {
                    httpsKeystoreService.generateSelfSigned(cnField.getValue());
                    refresh.run();
                    Notification.show("Сертификат создан. Включите app.https.enabled и перезапустите.",
                            4000, Notification.Position.BOTTOM_END);
                } catch (Exception ex) {
                    Notification.show("Ошибка: " + ex.getMessage(), 5000, Notification.Position.MIDDLE);
                }
            });
            d.open();
        });

        PasswordField importPassword = new PasswordField("Пароль импортируемого PKCS12");
        importPassword.setWidthFull();
        Upload upload = new Upload();
        upload.setAcceptedFileExtensions(".pfx", ".p12");
        upload.setMaxFileSize(1_048_576);
        upload.setUploadHandler((UploadHandler) ctx -> {
            try {
                byte[] bytes = ctx.getInputStream().readAllBytes();
                String pwd = importPassword.getValue();
                getUI().ifPresent(ui -> ui.access(() -> {
                    try {
                        httpsKeystoreService.importPkcs12(bytes, pwd);
                        refresh.run();
                        Notification.show("PKCS12 импортирован. Перезапустите приложение.",
                                4000, Notification.Position.BOTTOM_END);
                    } catch (Exception ex) {
                        Notification.show("Ошибка импорта: " + ex.getMessage(),
                                5000, Notification.Position.MIDDLE);
                    }
                }));
            } catch (Exception ex) {
                getUI().ifPresent(ui -> ui.access(() -> Notification.show(
                        "Ошибка чтения файла: " + ex.getMessage(),
                        5000, Notification.Position.MIDDLE)));
            }
        });

        Button refreshBtn = new Button("Обновить", new Icon(VaadinIcon.REFRESH), e -> refresh.run());
        refreshBtn.addThemeVariants(ButtonVariant.LUMO_TERTIARY);

        Span note = new Span("Сертификат OPC UA (pki/own) для HTTPS не используется: "
                + "у него другое назначение (SAN URI вместо DNS-имён). "
                + "MQTT TLS (mqtts://) настраивается отдельно в Settings → MQTT.");
        note.addClassNames(LumoUtility.FontSize.SMALL, LumoUtility.TextColor.SECONDARY);

        httpsContent.add(title, state, howTo, info, cnField,
                new HorizontalLayout(generate, refreshBtn),
                new H3("Импорт сертификата от корпоративного CA"),
                importPassword, upload, note);
        refresh.run();
    }
    private void buildCsvContent() {
        csvContent.setPadding(false);
        csvContent.setMaxWidth("800px");

        csvDelimiterBox.setItems(";", ",", "TAB", "|");
        csvDelimiterBox.setAllowCustomValue(false);
        // "TAB" <-> "\t" при сохранении/загрузке
        csvDelimiterBox.setItemLabelGenerator(s -> "TAB".equals(s) ? "TAB (табуляция)" : ("'|'".equals(s) ? s : "'" + s + "'"));

        for (var box : List.of(csvCharsetWinBox, csvCharsetLinuxBox)) {
            box.setItems("UTF-8", "windows-1251", "KOI8-R", "UTF-16");
            box.setAllowCustomValue(true);          // продвинутый пользователь может вписать свою
        }

        Span info = new Span("Применяется к экспорту/шаблонам/импорту серверов и тегов. "
                + "ОС шлюза (" + System.getProperty("os.name") + ") определяет активную кодировку.");
        info.addClassNames(LumoUtility.FontSize.SMALL, LumoUtility.TextColor.SECONDARY);

        Button saveBtn = new Button("Сохранить настройки CSV", new Icon(VaadinIcon.CHECK));
        saveBtn.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        saveBtn.addClickListener(e -> {
            String delim = "TAB".equals(csvDelimiterBox.getValue()) ? "\t" : csvDelimiterBox.getValue();
            try {
                csvFormatService.save(delim, csvCharsetWinBox.getValue(), csvCharsetLinuxBox.getValue());
                Notification.show("Настройки CSV сохранены", 2500, Notification.Position.BOTTOM_END);
            } catch (IllegalArgumentException ex) {
                Notification.show(ex.getMessage(), 4000, Notification.Position.MIDDLE);
            }
        });

        csvContent.add(new H3("CSV"), info,
                csvDelimiterBox, csvCharsetWinBox, csvCharsetLinuxBox, saveBtn);
    }
    // ==================================================================
    //  OPC UA
    // ==================================================================

    private void buildOpcUaContent() {
        H3 title = new H3("Настройки OPC UA");

        // Порт + кнопка создания сертификата
        FormLayout portForm = new FormLayout();
        portForm.setResponsiveSteps(new FormLayout.ResponsiveStep("0", 1));

        opcUaPortField.setMin(1024);
        opcUaPortField.setMax(65535);

        createCertButton.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        createCertButton.addClickListener(e -> {
            try {
                uaCertificateManager.ensureCertificate();
                Notification.show("Сертификат создан/загружен",
                        3000, Notification.Position.BOTTOM_END);
            } catch (Exception ex) {
                Notification.show("Ошибка: " + ex.getMessage(),
                        4000, Notification.Position.MIDDLE);
            }
        });

        HorizontalLayout portRow = new HorizontalLayout(opcUaPortField);
        portRow.setWidthFull();
        portRow.setAlignItems(FlexComponent.Alignment.END);
        portForm.add(portRow);

        // Подключение
        FormLayout connectionForm = new FormLayout();
        connectionForm.setResponsiveSteps(new FormLayout.ResponsiveStep("0", 1));
        connectionForm.add(opcUaAnonymousCheckbox, opcUaUsernameField,
                opcUaPasswordField);

        // Политики безопасности
        FormLayout securityForm = new FormLayout();
        securityForm.setResponsiveSteps(new FormLayout.ResponsiveStep("0", 1));
        opcUaPoliciesGroup.setItems(availablePolicies());   // P0-фикс: только то, что реально есть в Milo
        opcUaPoliciesGroup.setWidthFull();
        opcUaModesGroup.setItems("Sign", "SignAndEncrypt");
        opcUaModesGroup.setWidthFull();
        securityForm.add(opcUaPoliciesGroup, opcUaModesGroup, opcUaTrustAllCheckbox);

        // Корневой узел
        FormLayout rootNodeForm = new FormLayout();
        rootNodeForm.setResponsiveSteps(new FormLayout.ResponsiveStep("0", 1));
        opcUaRootNodeField.setWidthFull();
        rootNodeForm.add(opcUaRootNodeField);

        // Показ/скрытие полей логина/пароля — регистрируем один раз
        opcUaAnonymousCheckbox.addValueChangeListener(e -> updateAuthFieldsVisibility());

        // Save
        Button saveBtn = new Button("Сохранить настройки OPC UA", new Icon(VaadinIcon.CHECK));
        saveBtn.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        saveBtn.addClickListener(e -> {
            Map<String, String> settings = new HashMap<>();
            settings.put("port", String.valueOf(opcUaPortField.getValue()));
            settings.put("hostname", opcUaConfig.getHostname());
            settings.put("enabledPolicies", String.join(",", opcUaPoliciesGroup.getValue()));
            settings.put("securityModes", String.join(",", opcUaModesGroup.getValue()));
            settings.put("trustAllClients", String.valueOf(opcUaTrustAllCheckbox.getValue()));
            settings.put("allowAnonymous", String.valueOf(opcUaAnonymousCheckbox.getValue()));
            settings.put("rootNodeName", opcUaRootNodeField.getValue());
            settings.put("opcUaUsername",
                    opcUaUsernameField.getValue() != null ? opcUaUsernameField.getValue().trim() : "");
            if (opcUaPasswordField.getValue() != null && !opcUaPasswordField.getValue().isBlank()) {
                settings.put("opcUaPassword", passwordCipher.encrypt(opcUaPasswordField.getValue()));
            }
            settingsService.saveSettings("opcua", settings);
        });

        opcUaContent.setPadding(false);
        opcUaContent.setMaxWidth("800px");
        opcUaContent.add(
                title,
                new H3("Порт и сертификат"), portForm,
                new H3("Подключение"), connectionForm,
                new H3("Политика безопасности"), securityForm,
                new H3("Название корневого узла"), rootNodeForm,
                saveBtn
        );
    }

    private void updateAuthFieldsVisibility() {
        boolean isAnonymous = opcUaAnonymousCheckbox.getValue();
        opcUaUsernameField.setVisible(!isAnonymous);
        opcUaPasswordField.setVisible(!isAnonymous);
    }

    // ==================================================================
    //  MQTT
    // ==================================================================

    private void buildMqttContent() {
        mqttContent.setPadding(false);
        mqttContent.add(new MqttSettingsView(settingsService, mqttPublisherService,
                passwordCipher, mqttSettingsApplier, embeddedBrokerService));
    }

    private void buildRestartContext() {
        restartContent.setPadding(false);
        Button restartBtn = new Button("Перезагрузить приложение", new Icon(VaadinIcon.REFRESH));
        restartBtn.addThemeVariants(ButtonVariant.LUMO_ERROR);
        restartBtn.addClickListener(e -> {
            boolean inproc = "inproc".equalsIgnoreCase(restartService.getMode());
            ConfirmDialog d = new ConfirmDialog();
            d.setHeader("Перезагрузка");
            d.setText(inproc
                    ? "Приложение перезапустится внутри текущего процесса (режим inproc, ~10–20 c): "
                    + "подключения OPC DA будут переподняты, настройки OPC UA из БД применятся. Продолжить?"
                    : "Приложение завершится с кодом 100. Автоподъём возможен ТОЛЬКО под сервис-менеджером "
                    + "(NSSM/служба). При запуске из IDE или java -jar процесс просто завершится. Продолжить?");
            d.setConfirmText("Перезагрузить");
            d.setConfirmButtonTheme("error primary");
            d.addConfirmListener(ev -> {
                restartService.restart();
                Notification.show(inproc ? "Перезапуск (inproc)…" : "Завершение работы (код 100)…",
                        3000, Notification.Position.MIDDLE);
            });
            d.open();
        });
        restartContent.add(restartBtn);
    }

    // ==================================================================
    //  OPC DA
    // ==================================================================

    private void buildOpcDaContent() {
        H3 title = new H3("OPC DA Connection Settings");

        opcDaRefreshField.setMin(100);
        opcDaRefreshField.setStep(100);
        opcDaReconnectField.setMin(1000);
        opcDaReconnectField.setStep(1000);
        opcDaMaxConnField.setMin(1);
        opcDaMaxConnField.setMax(100);
        opcDaTimeoutField.setMin(1000);
        opcDaTimeoutField.setStep(1000);

        Button saveBtn = new Button("Save OPC DA Settings", new Icon(VaadinIcon.CHECK));
        saveBtn.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        saveBtn.addClickListener(e -> {
            Map<String, String> settings = new HashMap<>();
            settings.put("defaultRefreshPeriodMs", String.valueOf(opcDaRefreshField.getValue()));
            settings.put("reconnectIntervalMs", String.valueOf(opcDaReconnectField.getValue()));
            settings.put("maxConnections", String.valueOf(opcDaMaxConnField.getValue()));
            settings.put("connectionTimeoutMs", String.valueOf(opcDaTimeoutField.getValue()));
            settingsService.saveSettings("opcda", settings);
            Notification.show("OPC DA settings saved.",
                    3000, Notification.Position.BOTTOM_END);
        });

        opcDaContent.setPadding(false);
        opcDaContent.add(title,
                opcDaRefreshField, opcDaReconnectField,
                opcDaMaxConnField, opcDaTimeoutField,
                saveBtn);
    }

    // ==================================================================
    //  Certificates
    // ==================================================================

    private void buildCertificatesContent() {
        certContent.setPadding(false);
        certContent.add(new CertificateManagerView(certificateService));
    }

    // ==================================================================
    //  Security / Logs
    // ==================================================================

    private void buildSecurityContent() {
        H3 title = new H3("Security Settings");
        Span info = new Span("Security settings are managed via application.yml and Jasypt encryption.");
        info.addClassNames(LumoUtility.FontSize.SMALL, LumoUtility.TextColor.SECONDARY);
        securityContent.setPadding(false);
        securityContent.add(title, info);
    }
    private void buildLogsContent() {
        logsContent.setPadding(false);
        logsContent.setSpacing(true);

        H3 title = new H3("Управление логированием (Runtime)");
        Span info = new Span("Изменения применяются мгновенно. Поиск чувствителен к регистру только для пакетов (например, com.opcproxy).");
        info.addClassNames(LumoUtility.TextColor.SECONDARY, LumoUtility.FontSize.SMALL);

        TextField searchField = new TextField("Поиск логгера");
        searchField.setPlaceholder("Например: com.opcproxy, org.eclipse.milo");
        searchField.setClearButtonVisible(true);
        searchField.setWidthFull();

        // Получаем список всех известных логгеров при старте
        // ИСПРАВЛЕНИЕ: используем просто LoggerConfiguration без префикса LoggingSystem
        List<LoggerConfiguration> configs = loggingSystem.getLoggerConfigurations();
        List<LoggerInfo> allLoggers = configs.stream()
                .map(c -> new LoggerInfo(
                        c.getName(),
                        c.getConfiguredLevel() != null ? c.getConfiguredLevel().name() : "—",
                        c.getEffectiveLevel() != null ? c.getEffectiveLevel().name() : "—"
                ))
                .sorted(Comparator.comparing(LoggerInfo::name))
                .toList();

        ListDataProvider<LoggerInfo> dataProvider = new ListDataProvider<>(allLoggers);
        searchField.addValueChangeListener(e -> {
            String val = e.getValue();
            if (val == null || val.isBlank()) {
                dataProvider.setFilter(l -> true);
            } else {
                String lower = val.toLowerCase();
                dataProvider.setFilter(l -> l.name().toLowerCase().contains(lower));
            }
        });

        Grid<LoggerInfo> grid = new Grid<>();
        grid.setItems(dataProvider);
        grid.setWidthFull();
        grid.setHeight("500px");

        grid.addColumn(LoggerInfo::name).setHeader("Logger (Package / Class)").setAutoWidth(true).setFlexGrow(2);
        grid.addColumn(LoggerInfo::effectiveLevel).setHeader("Current Effective Level").setWidth("150px").setFlexGrow(0);

        // Колонка с выпадающим списком для смены уровня
        grid.addComponentColumn(infoDto -> {
            ComboBox<String> levelBox = new ComboBox<>();
            levelBox.setItems("TRACE", "DEBUG", "INFO", "WARN", "ERROR", "OFF");
            // Если уровень задан явно — показываем его, иначе берем текущий эффективный (унаследованный)
            levelBox.setValue(infoDto.configuredLevel().equals("—") ? infoDto.effectiveLevel() : infoDto.configuredLevel());
            levelBox.setWidthFull();

            levelBox.addValueChangeListener(ev -> {
                if (ev.getValue() != null && !ev.getValue().equals(infoDto.configuredLevel())) {
                    try {
                        // ИСПРАВЛЕНИЕ: LogLevel теперь доступен благодаря импорту
                        loggingSystem.setLogLevel(infoDto.name(), LogLevel.valueOf(ev.getValue()));
                        Notification.show("Уровень для '" + infoDto.name() + "' изменен на " + ev.getValue(),
                                3000, Notification.Position.BOTTOM_END);

                        // Опционально: можно сохранить новое значение в сам DTO, чтобы избежать лишних вызовов
                        // но для UI-отображения достаточно Notification
                    } catch (Exception ex) {
                        Notification.show("Ошибка смены уровня: " + ex.getMessage(), 4000, Notification.Position.MIDDLE);
                    }
                }
            });
            return levelBox;
        }).setHeader("Установить уровень").setWidth("180px").setFlexGrow(0);

        logsContent.add(title, info, searchField, grid);
    }
    // Вспомогательная запись (можно вынести в конец класса SettingsView)
    public record LoggerInfo(String name, String configuredLevel, String effectiveLevel) {}
    /** Только реально поддерживаемые Milo политики; None не выбирается — его endpoint создаётся всегда. */
    private static List<String> availablePolicies() {
        return Arrays.stream(SecurityPolicy.values())
                .filter(p -> p != SecurityPolicy.None)
                .map(Enum::name)
                .toList();
    }
    // ==================================================================
    //  Загрузка сохранённых настроек в поля (один раз при создании View)
    // ==================================================================

    private void loadSettings() {
        Map<String, String> opcUa = settingsService.getOpcUaSettings();
        try {
            opcUaPortField.setValue(Integer.parseInt(opcUa.getOrDefault("port", "4840")));
        } catch (Exception e) {
            opcUaPortField.setValue(4840);
        }
        opcUaAnonymousCheckbox.setValue(Boolean.parseBoolean(opcUa.getOrDefault("allowAnonymous", "true")));
        opcUaUsernameField.setValue(opcUa.getOrDefault("opcUaUsername", ""));
        opcUaPasswordField.setValue("");
        opcUaTrustAllCheckbox.setValue(Boolean.parseBoolean(opcUa.getOrDefault("trustAllClients", "true")));
        opcUaRootNodeField.setValue(opcUa.getOrDefault("rootNodeName", "Configuration"));

        String policiesStr = opcUa.getOrDefault("enabledPolicies", "Basic256Sha256");
        Set<String> selectable = new HashSet<>(availablePolicies());
        Set<String> policies = Arrays.stream(policiesStr.split(","))
                .map(String::trim)
                .filter(p -> !p.isEmpty())
                .filter(selectable::contains)
                .collect(Collectors.toSet());
        // БД со старым значением "None" (или пустая) → дефолт Basic256Sha256,
        // иначе защищённых endpoint'ов не будет вовсе
        if (policies.isEmpty() && selectable.contains("Basic256Sha256")) {
            policies.add("Basic256Sha256");
        }
        opcUaPoliciesGroup.setValue(policies);

        String modesStr = opcUa.getOrDefault("securityModes", "Sign,SignAndEncrypt");
        Set<String> modes = Arrays.stream(modesStr.split(","))
                .map(String::trim)
                .filter(m -> m.equals("Sign") || m.equals("SignAndEncrypt"))
                .collect(Collectors.toSet());
        if (modes.isEmpty()) modes = new HashSet<>(Set.of("Sign", "SignAndEncrypt"));
        opcUaModesGroup.setValue(modes);

        updateAuthFieldsVisibility();

        Map<String, String> opcDa = settingsService.getOpcDaSettings();
        try { opcDaRefreshField.setValue(Integer.parseInt(opcDa.getOrDefault("defaultRefreshPeriodMs", "1000"))); }
        catch (Exception e) { opcDaRefreshField.setValue(1000); }
        try { opcDaReconnectField.setValue(Integer.parseInt(opcDa.getOrDefault("reconnectIntervalMs", "5000"))); }
        catch (Exception e) { opcDaReconnectField.setValue(5000); }
        try { opcDaMaxConnField.setValue(Integer.parseInt(opcDa.getOrDefault("maxConnections", "10"))); }
        catch (Exception e) { opcDaMaxConnField.setValue(10); }
        try { opcDaTimeoutField.setValue(Integer.parseInt(opcDa.getOrDefault("connectionTimeoutMs", "10000"))); }
        catch (Exception e) { opcDaTimeoutField.setValue(10000); }
        // CSV: из БД поверх дефолтов (сами дефолты — в CsvFormatService)
        Map<String, String> csv = settingsService.getSettings(com.opcproxy.csv.CsvFormatService.SECTION);
        String rawDelim = csv.getOrDefault("delimiter", com.opcproxy.csv.CsvFormatService.DEFAULT_DELIMITER);
        csvDelimiterBox.setValue("\t".equals(rawDelim) ? "TAB" : rawDelim);
        csvCharsetWinBox.setValue(csv.getOrDefault("charset.windows",
                com.opcproxy.csv.CsvFormatService.DEFAULT_CHARSET_WIN));
        csvCharsetLinuxBox.setValue(csv.getOrDefault("charset.linux",
                com.opcproxy.csv.CsvFormatService.DEFAULT_CHARSET_LINUX));
    }
}