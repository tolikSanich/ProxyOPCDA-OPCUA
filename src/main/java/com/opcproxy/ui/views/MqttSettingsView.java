package com.opcproxy.ui.views;

import com.opcproxy.mqtt.MqttPublisherService;
import com.opcproxy.mqtt.MqttSettingsApplier;
import com.opcproxy.security.PasswordCipher;
import com.opcproxy.ui.services.SettingsService;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.formlayout.FormLayout;
import com.vaadin.flow.component.html.H3;
import com.vaadin.flow.component.html.Hr;
import com.vaadin.flow.component.icon.Icon;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.IntegerField;
import com.vaadin.flow.component.textfield.PasswordField;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.theme.lumo.LumoUtility;
import lombok.extern.slf4j.Slf4j;

import java.util.HashMap;
import java.util.Map;

@Slf4j
// УДАЛЕНО: @Route, @PageTitle, @SpringComponent. Теперь это обычный компонент.
public class MqttSettingsView extends VerticalLayout {

    private final SettingsService settingsService;
    private final MqttPublisherService mqttPublisherService;
    private final PasswordCipher passwordCipher;          // + новый параметр
    private final MqttSettingsApplier settingsApplier;    // + новый параметр
    private final Icon statusIcon = new Icon(VaadinIcon.CIRCLE);   // поле (была локальной)

    private final Checkbox enabledCheckbox = new Checkbox("Включить MQTT-публикацию");
    private final TextField brokerField = new TextField("Адрес брокера (URL)");
    private final TextField clientIdField = new TextField("Client ID");
    private final TextField baseTopicField = new TextField("Базовый топик");
    private final ComboBox<Integer> qosBox = new ComboBox<>("QoS (Quality of Service)");
    private final Checkbox retainCheckbox = new Checkbox("Retain (сохранять последнее значение)");
    private final TextField usernameField = new TextField("Username (опционально)");
    private final PasswordField passwordField = new PasswordField("Password (опционально)");
    private final IntegerField bufferCapacityField = new IntegerField("Емкость буфера при обрыве связи");
    private final IntegerField configRefreshField = new IntegerField("Интервал обновления конф. тегов (мс)");

    public MqttSettingsView(SettingsService settingsService,
                            MqttPublisherService mqttPublisherService,
                            PasswordCipher passwordCipher,
                            MqttSettingsApplier settingsApplier) {
        this.settingsService = settingsService;
        this.mqttPublisherService = mqttPublisherService;
        this.passwordCipher = passwordCipher;
        this.settingsApplier = settingsApplier;
        addClassNames(LumoUtility.Padding.MEDIUM, LumoUtility.Gap.MEDIUM);
        setSizeFull();
        createHeader();
        createForm();
        loadSettings();
    }


    private void createHeader() {
        H3 title = new H3("Настройки MQTT");
        title.addClassNames(LumoUtility.Margin.Bottom.NONE);
        refreshStatusIcon();
        HorizontalLayout header = new HorizontalLayout(title, statusIcon);
        header.setAlignItems(FlexComponent.Alignment.CENTER);
        header.setSpacing(true);
        add(header);
    }
    private void refreshStatusIcon() {
        statusIcon.getStyle().set("color", mqttPublisherService.isConnected()
                ? "var(--lumo-success-color)" : "var(--lumo-error-color)");
    }
    private void createForm() {
        FormLayout form = new FormLayout();
        form.setResponsiveSteps(new FormLayout.ResponsiveStep("0", 1), new FormLayout.ResponsiveStep("600px", 2));
        form.getStyle().set("gap", "var(--lumo-space-m)");

        form.add(enabledCheckbox, brokerField, clientIdField, baseTopicField);
        qosBox.setItems(0, 1, 2);
        qosBox.setItemLabelGenerator(q -> "QoS " + q + " (" + getQosDescription(q) + ")");
        form.add(qosBox, retainCheckbox, new Hr(), usernameField, passwordField, new Hr());

        bufferCapacityField.setMin(100); bufferCapacityField.setStep(100);
        bufferCapacityField.setHelperText("Макс. сообщений в очереди при потере связи");
        form.add(bufferCapacityField);

        configRefreshField.setMin(1000); configRefreshField.setStep(1000);
        configRefreshField.setHelperText("Как часто перечитывать publishMqtt из БД");
        form.add(configRefreshField);

        Button saveButton = new Button("Сохранить настройки", new Icon(VaadinIcon.CHECK));
        saveButton.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        saveButton.addClickListener(e -> saveSettings());

        Button testButton = new Button("Проверить подключение", new Icon(VaadinIcon.PLAY));
        testButton.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        testButton.addClickListener(e -> testConnection());

        HorizontalLayout actions = new HorizontalLayout(testButton, saveButton);
        actions.setWidthFull();
        actions.setJustifyContentMode(FlexComponent.JustifyContentMode.END);
        actions.setSpacing(true);

        VerticalLayout container = new VerticalLayout(form, actions);
        container.setPadding(false);
        container.setMaxWidth("800px");
        add(container);
    }

    private void loadSettings() {
        Map<String, String> settings = settingsService.getMqttSettings();
        enabledCheckbox.setValue(Boolean.parseBoolean(settings.getOrDefault("enabled", "false")));
        brokerField.setValue(settings.getOrDefault("broker", "tcp://localhost:1883"));
        clientIdField.setValue(settings.getOrDefault("clientId", "opc-da-ua-gateway"));
        baseTopicField.setValue(settings.getOrDefault("baseTopic", "gateway/default"));
        try { qosBox.setValue(Integer.parseInt(settings.getOrDefault("qos", "1"))); } catch (Exception e) { qosBox.setValue(1); }
        retainCheckbox.setValue(Boolean.parseBoolean(settings.getOrDefault("retain", "false")));
        usernameField.setValue(settings.getOrDefault("username", ""));
        try { bufferCapacityField.setValue(Integer.parseInt(settings.getOrDefault("bufferCapacity", "10000"))); } catch (Exception e) { bufferCapacityField.setValue(10000); }
        try { configRefreshField.setValue(Integer.parseInt(settings.getOrDefault("configRefreshMs", "5000"))); } catch (Exception e) { configRefreshField.setValue(5000); }
    }

    private void saveSettings() {
        if (enabledCheckbox.getValue() && (brokerField.getValue() == null || brokerField.getValue().isBlank())) {
            Notification.show("Адрес брокера обязателен при включенном MQTT", 3000, Notification.Position.MIDDLE);
            return;
        }
        Map<String, String> settings = new HashMap<>();
        settings.put("enabled", String.valueOf(enabledCheckbox.getValue()));
        settings.put("broker", brokerField.getValue().trim());
        settings.put("clientId", clientIdField.getValue().trim());
        settings.put("baseTopic", baseTopicField.getValue().trim());
        settings.put("qos", String.valueOf(qosBox.getValue()));
        settings.put("retain", String.valueOf(retainCheckbox.getValue()));
        settings.put("username", usernameField.getValue().trim());
        // Пустое поле = не менять (старый ENC в БД остаётся); введённое — шифруем
        if (passwordField.getValue() != null && !passwordField.getValue().isBlank()) {
            settings.put("password", passwordCipher.encrypt(passwordField.getValue())); // P0-4: только ENC
        }
        settings.put("bufferCapacity", String.valueOf(bufferCapacityField.getValue()));
        settings.put("configRefreshMs", String.valueOf(configRefreshField.getValue()));

        settingsService.saveSettings("mqtt", settings);

        // P0-1, вариант 1: применяем НЕМЕДЛЕННО — БД -> MqttProperties ->
        // пересоздание Paho-клиента (ТЗ §5.8 «переподключение брокера»)
        settingsApplier.loadFromDb();
        mqttPublisherService.restartClient();

        Notification.show("Настройки MQTT применены (переподключение к брокеру выполняется)",
                3000, Notification.Position.BOTTOM_END);
        // статус обновится watchdog'ом/при следующем заходе; сразу — попытка:
        getUI().ifPresent(ui -> ui.access(this::refreshStatusIcon));
    }

    private void testConnection() {
        if (mqttPublisherService.isConnected()) {
            Notification.show("Подключение активно", 3000, Notification.Position.BOTTOM_END);
        } else {
            Notification.show("Нет подключения к брокеру", 3000, Notification.Position.MIDDLE);
        }
    }

    private String getQosDescription(int qos) {
        return switch (qos) {
            case 0 -> "At most once";
            case 1 -> "At least once";
            case 2 -> "Exactly once";
            default -> "Unknown";
        };
    }
}