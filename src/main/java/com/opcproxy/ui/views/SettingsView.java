package com.opcproxy.ui.views;

import com.opcproxy.config.OpcUaConfig;
import com.opcproxy.config.UaCertificateManager;
import com.opcproxy.mqtt.MqttPublisherService;
import com.opcproxy.security.CertificateService;
import com.opcproxy.ui.MainLayout;
import com.opcproxy.ui.services.SettingsService;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.checkbox.CheckboxGroup;
import com.vaadin.flow.component.formlayout.FormLayout;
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
import com.vaadin.flow.router.PageTitle;
import com.vaadin.flow.router.Route;
import com.vaadin.flow.theme.lumo.LumoUtility;
import jakarta.annotation.security.PermitAll;
import lombok.extern.slf4j.Slf4j;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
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

    private final Tabs tabs = new Tabs();
    private final VerticalLayout content = new VerticalLayout();

    // ---- OPC UA поля ----
    private final IntegerField opcUaPortField = new IntegerField("Порт");
    private final Button createCertButton = new Button("Создать сертификат");
    private final Checkbox opcUaAnonymousCheckbox = new Checkbox("Анонимный");
    private final TextField opcUaUsernameField = new TextField("Логин");
    private final PasswordField opcUaPasswordField = new PasswordField("Пароль");
    private final TextField opcUaCertPathField = new TextField("Путь к сертификату");
    private final Checkbox opcUaTrustAllCheckbox = new Checkbox("Доверять всем");
    private final CheckboxGroup<String> opcUaPoliciesGroup = new CheckboxGroup<>("Политики безопасности");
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

    public SettingsView(SettingsService settingsService,
                        OpcUaConfig opcUaConfig,
                        UaCertificateManager uaCertificateManager,
                        MqttPublisherService mqttPublisherService,
                        CertificateService certificateService) {
        this.settingsService = settingsService;
        this.opcUaConfig = opcUaConfig;
        this.uaCertificateManager = uaCertificateManager;
        this.mqttPublisherService = mqttPublisherService;
        this.certificateService = certificateService;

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
        Tab certificatesTab = new Tab("Сертификаты");
        Tab securityTab    = new Tab("Security");
        Tab logsTab        = new Tab("Logs");

        tabs.add(opcUaTab, mqttTab, opcDaTab, certificatesTab, securityTab, logsTab);
        tabs.addSelectedChangeListener(e -> {
            Tab selected = tabs.getSelectedTab();
            content.removeAll();
            if (selected == opcUaTab)             content.add(opcUaContent);
            else if (selected == mqttTab)         content.add(mqttContent);
            else if (selected == opcDaTab)        content.add(opcDaContent);
            else if (selected == certificatesTab) content.add(certContent);
            else if (selected == securityTab)     content.add(securityContent);
            else if (selected == logsTab)         content.add(logsContent);
        });

        add(tabs);
        content.setSizeFull();
        add(content);

        // ---- Собираем контент каждой вкладки РОВНО ОДИН РАЗ ----
        buildOpcUaContent();
        buildMqttContent();
        buildOpcDaContent();
        buildCertificatesContent();
        buildSecurityContent();
        buildLogsContent();

        // Первая вкладка активна по умолчанию, но listener при добавлении
        // слушателя не срабатывает, поэтому явно показываем OPC UA.
        content.add(opcUaContent);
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

        HorizontalLayout portRow = new HorizontalLayout(opcUaPortField, createCertButton);
        portRow.setWidthFull();
        portRow.setAlignItems(FlexComponent.Alignment.END);
        portForm.add(portRow);

        // Подключение
        FormLayout connectionForm = new FormLayout();
        connectionForm.setResponsiveSteps(new FormLayout.ResponsiveStep("0", 1));
        connectionForm.add(opcUaAnonymousCheckbox, opcUaUsernameField,
                opcUaPasswordField, opcUaCertPathField);

        // Политики безопасности
        FormLayout securityForm = new FormLayout();
        securityForm.setResponsiveSteps(new FormLayout.ResponsiveStep("0", 1));
        opcUaPoliciesGroup.setItems("None", "Basic128Rsa15", "Basic256",
                "Basic256Sha256", "Aes128Sha256RsaOaep", "Aes256Sha256RsaPss");
        opcUaPoliciesGroup.setWidthFull();
        securityForm.add(opcUaPoliciesGroup, opcUaTrustAllCheckbox);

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
            settings.put("trustAllClients", String.valueOf(opcUaTrustAllCheckbox.getValue()));
            settings.put("defaultSamplingIntervalMs", String.valueOf(opcUaConfig.getDefaultSamplingIntervalMs()));
            settings.put("allowAnonymous", String.valueOf(opcUaAnonymousCheckbox.getValue()));
            settings.put("opcUaUsername", opcUaUsernameField.getValue());
            settings.put("opcUaPassword", opcUaPasswordField.getValue());
            settings.put("rootNodeName", opcUaRootNodeField.getValue());
            settings.put("certificatePath", opcUaCertPathField.getValue());
            settingsService.saveSettings("opcua", settings);
            Notification.show("Настройки OPC UA сохранены. Требуется перезапуск.",
                    4000, Notification.Position.BOTTOM_END);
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
        mqttContent.add(new MqttSettingsView(settingsService, mqttPublisherService));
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
        H3 title = new H3("Logging Settings");
        Span info = new Span("Logging levels are configured in application.yml. Changes require application restart.");
        info.addClassNames(LumoUtility.FontSize.SMALL, LumoUtility.TextColor.SECONDARY);
        logsContent.setPadding(false);
        logsContent.add(title, info);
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
        opcUaPasswordField.setValue(opcUa.getOrDefault("opcUaPassword", ""));
        opcUaCertPathField.setValue(opcUa.getOrDefault("certificatePath", ""));
        opcUaTrustAllCheckbox.setValue(Boolean.parseBoolean(opcUa.getOrDefault("trustAllClients", "true")));
        opcUaRootNodeField.setValue(opcUa.getOrDefault("rootNodeName", "Configuration"));

        String policiesStr = opcUa.getOrDefault("enabledPolicies", "None");
        Set<String> policies = Arrays.stream(policiesStr.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toSet());
        opcUaPoliciesGroup.setValue(policies);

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
    }
}