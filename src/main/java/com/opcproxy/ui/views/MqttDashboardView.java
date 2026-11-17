package com.opcproxy.ui.views;

import com.opcproxy.mqtt.EmbeddedMqttBrokerService;
import com.opcproxy.mqtt.MqttMetrics;
import com.opcproxy.mqtt.MqttPublisherService;
import com.opcproxy.ui.MainLayout;
import com.opcproxy.ui.UiPollRegistry;
import com.vaadin.flow.component.AttachEvent;
import com.vaadin.flow.component.DetachEvent;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.formlayout.FormLayout;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.html.H2;
import com.vaadin.flow.component.html.H3;
import com.vaadin.flow.component.html.Hr;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.Icon;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.tabs.Tab;
import com.vaadin.flow.component.tabs.Tabs;
import com.vaadin.flow.component.textfield.TextArea;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.router.PageTitle;
import com.vaadin.flow.router.Route;
import com.vaadin.flow.shared.Registration;
import com.vaadin.flow.theme.lumo.LumoUtility;
import jakarta.annotation.security.PermitAll;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;

@PageTitle("MQTT Dashboard")
@Route(value = "mqtt-dashboard", layout = MainLayout.class)
@PermitAll
public class MqttDashboardView extends VerticalLayout {

    private final MqttPublisherService mqttPublisherService;
    private final MqttMetrics mqttMetrics;
    private final EmbeddedMqttBrokerService embeddedBrokerService;

    private final Tabs tabs = new Tabs();
    private final VerticalLayout content = new VerticalLayout();
    private final VerticalLayout tabPublisher = new VerticalLayout();
    private final VerticalLayout tabBroker = new VerticalLayout();

    // --- Поля для публикатора ---
    private final Span connectionStatus = new Span();
    private final Span successCount = new Span("0");
    private final Span errorCount = new Span("0");
    private final Span droppedCount = new Span("0");
    private final Span bufferSize = new Span("0 / 0");
    private final Span avgLatency = new Span("0 мс");
    private final Span lastPublish = new Span("—");

    // --- Поля для встроенного брокера ---
    private final Span brokerStatus = new Span();
    private final Span brokerStats = new Span();
    private final Button btnStartBroker = new Button("Запустить брокер", new Icon(VaadinIcon.PLAY));
    private final Button btnStopBroker = new Button("Остановить брокер", new Icon(VaadinIcon.STOP));
    private final Grid<EmbeddedMqttBrokerService.ClientInfo> clientsGrid = new Grid<>();
    private List<EmbeddedMqttBrokerService.ClientInfo> lastClients = List.of();

    // --- Поля для тест-клиента ---
    private final TextField testTopic = new TextField("Топик", "gateway/default/test");
    private final TextArea testPayload = new TextArea("Сообщение", "{\"test\":\"hello\"}");
    private final Button btnPublishTest = new Button("Опубликовать", new Icon(VaadinIcon.PAPERPLANE));

    private Registration pollRegistration;
    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss");

    public MqttDashboardView(MqttPublisherService mqttPublisherService, MqttMetrics mqttMetrics,
                             EmbeddedMqttBrokerService embeddedBrokerService) {
        this.mqttPublisherService = mqttPublisherService;
        this.mqttMetrics = mqttMetrics;
        this.embeddedBrokerService = embeddedBrokerService;
        addClassNames(LumoUtility.Padding.MEDIUM, LumoUtility.Gap.MEDIUM);
        setSizeFull();

        H2 title = new H2("MQTT Управление");
        title.addClassNames(LumoUtility.Margin.Bottom.NONE);
        add(title);

        createPublisherTab();
        createBrokerTab();

        Tab t1 = new Tab("Публикатор (Paho)");
        Tab t2 = new Tab("Встроенный брокер (Moquette)");
        tabs.add(t1, t2);
        tabs.addSelectedChangeListener(e -> {
            content.removeAll();
            if (e.getSelectedTab() == t1) content.add(tabPublisher);
            else content.add(tabBroker);
        });

        add(tabs, content);
        content.add(tabPublisher);
    }

    // ==================================================================
    // ВКЛАДКА 1: ПУБЛИКАТОР
    // ==================================================================
    private void createPublisherTab() {
        tabPublisher.setPadding(false);
        FormLayout cards = new FormLayout();
        cards.setWidthFull();
        cards.setResponsiveSteps(
                new FormLayout.ResponsiveStep("0", 1),
                new FormLayout.ResponsiveStep("600px", 2),
                new FormLayout.ResponsiveStep("900px", 4)
        );

        cards.add(createCard("Статус подключения", connectionStatus));
        cards.add(createCard("Успешные публикации", successCount));
        cards.add(createCard("Ошибки публикации", errorCount));
        cards.add(createCard("Отброшено", droppedCount));
        cards.add(createCard("Размер буфера", bufferSize));
        cards.add(createCard("Средняя задержка", avgLatency));
        cards.add(createCard("Последняя публикация", lastPublish));

        tabPublisher.add(cards);
    }

    // ==================================================================
    // ВКЛАДКА 2: ВСТРОЕННЫЙ БРОКЕР
    // ==================================================================
    private void createBrokerTab() {
        tabBroker.setPadding(false);

        // --- Статус и Управление ---
        H3 title = new H3("Встроенный брокер Moquette");
        brokerStatus.addClassNames(LumoUtility.FontWeight.BOLD, LumoUtility.FontSize.LARGE);
        brokerStats.addClassNames(LumoUtility.TextColor.SECONDARY);

        btnStartBroker.addThemeVariants(ButtonVariant.LUMO_SUCCESS);
        btnStartBroker.addClickListener(e -> {
            embeddedBrokerService.start();
            updateBrokerTab();
            Notification.show("Команда на запуск отправлена");
        });

        btnStopBroker.addThemeVariants(ButtonVariant.LUMO_ERROR);
        btnStopBroker.addClickListener(e -> {
            embeddedBrokerService.stop();
            updateBrokerTab();
            Notification.show("Брокер остановлен");
        });

        HorizontalLayout actions = new HorizontalLayout(btnStartBroker, btnStopBroker);
        actions.setAlignItems(FlexComponent.Alignment.CENTER);

        VerticalLayout header = new VerticalLayout(title, new HorizontalLayout(brokerStatus, actions), brokerStats);
        header.setPadding(false);
        header.setSpacing(true);

        // --- Таблица клиентов ---
        clientsGrid.addColumn(EmbeddedMqttBrokerService.ClientInfo::clientId).setHeader("Client ID").setFlexGrow(2);
        clientsGrid.addColumn(c -> c.address() + ":" + c.port()).setHeader("Адрес").setFlexGrow(1);
        clientsGrid.addComponentColumn(c -> {
            Button kick = new Button("Отключить", new Icon(VaadinIcon.CLOSE_CIRCLE));
            kick.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_ERROR, ButtonVariant.LUMO_TERTIARY);
            kick.addClickListener(e -> {
                embeddedBrokerService.disconnectClient(c.clientId());
                updateBrokerTab();
            });

            Button purge = new Button("Очистить сессию", new Icon(VaadinIcon.TRASH));
            purge.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_ERROR, ButtonVariant.LUMO_TERTIARY);
            purge.addClickListener(e -> {
                embeddedBrokerService.disconnectAndPurgeClientState(c.clientId());
                updateBrokerTab();
            });

            return new HorizontalLayout(kick, purge);
        }).setHeader("Действия").setFlexGrow(0).setWidth("250px");

        clientsGrid.setWidthFull();
        clientsGrid.setHeight("300px");

        // --- Тест-клиент ---
        H3 testTitle = new H3("Тестовая публикация");
        testTopic.setWidthFull();
        testPayload.setWidthFull();
        testPayload.setMinHeight("80px");
        btnPublishTest.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        btnPublishTest.addClickListener(e -> publishTestMessage());

        FormLayout testForm = new FormLayout(testTopic, testPayload, btnPublishTest);
        testForm.setResponsiveSteps(new FormLayout.ResponsiveStep("0", 1));

        tabBroker.add(header, clientsGrid, new Hr(), testTitle, testForm);
    }

    private void publishTestMessage() {
        if (!embeddedBrokerService.isRunning()) {
            Notification.show("Брокер не запущен!", 3000, Notification.Position.MIDDLE);
            return;
        }
        String topic = testTopic.getValue();
        String payload = testPayload.getValue();
        if (topic == null || topic.isBlank()) {
            Notification.show("Укажите топик", 3000, Notification.Position.MIDDLE);
            return;
        }

        try {
            // Создаем временный клиент Paho для публикации в наш же брокер
            String brokerUrl = "tcp://127.0.0.1:" + embeddedBrokerService.getBindPort();
            try (MqttClient client = new MqttClient(brokerUrl, "test-ui-" + UUID.randomUUID(), new MemoryPersistence())) {
                client.connect();
                client.publish(topic, new MqttMessage(payload.getBytes()));
                client.disconnect();
            }
            Notification.show("Сообщение успешно отправлено в " + topic, 3000, Notification.Position.BOTTOM_END);
        } catch (Exception ex) {
            Notification.show("Ошибка публикации: " + ex.getMessage(), 5000, Notification.Position.MIDDLE);
        }
    }

    // ==================================================================
    // ОБНОВЛЕНИЕ ДАННЫХ
    // ==================================================================
    private void updateData() {
        // Публикатор
        boolean connected = mqttPublisherService.isConnected();
        connectionStatus.setText(connected ? "ПОДКЛЮЧЕНО" : "ОТКЛЮЧЕНО");
        connectionStatus.getStyle().set("color", connected ? "var(--lumo-success-color)" : "var(--lumo-error-color)");

        MqttMetrics.MqttStatistics stats = mqttMetrics.getStatistics();
        successCount.setText(String.valueOf(stats.publishSuccessCount()));
        errorCount.setText(String.valueOf(stats.publishErrorCount()));
        droppedCount.setText(String.valueOf(stats.messagesDroppedCount()));
        bufferSize.setText(stats.currentBufferSize() + " / " + stats.bufferCapacity());
        avgLatency.setText(String.format("%.2f мс", stats.avgPublishLatencyMs()));

        if (stats.lastPublishTimestamp() > 0) {
            lastPublish.setText(Instant.ofEpochMilli(stats.lastPublishTimestamp()).atZone(ZoneId.systemDefault()).format(TS_FMT));
        } else {
            lastPublish.setText("—");
        }

        // Встроенный брокер (только если вкладка активна)
        if (tabs.getSelectedTab() != null && tabs.getSelectedTab().getLabel().contains("Moquette")) {
            updateBrokerTab();
        }
    }

    private void updateBrokerTab() {
        boolean running = embeddedBrokerService.isRunning();
        brokerStatus.setText(running ? "✅ ЗАПУЩЕН" : "❌ ОСТАНОВЛЕН");
        brokerStatus.getStyle().set("color", running ? "var(--lumo-success-color)" : "var(--lumo-error-color)");

        btnStartBroker.setEnabled(!running);
        btnStopBroker.setEnabled(running);

        if (running) {
            brokerStats.setText("Порт: " + embeddedBrokerService.getBindPort()
                    + " | Адрес: " + embeddedBrokerService.getBindAddress()
                    + " | Всего сообщений: " + embeddedBrokerService.getPublishedCount()
                    + " | Клиентов: " + embeddedBrokerService.getClientCount());

            List<EmbeddedMqttBrokerService.ClientInfo> clients = embeddedBrokerService.listClients();
            if (!clients.equals(lastClients)) {
                lastClients = clients;
                clientsGrid.setItems(clients);
            }
        } else {
            brokerStats.setText("Брокер выключен. Включите его для приема подключений.");
            if (!lastClients.isEmpty()) {
                lastClients = List.of();
                clientsGrid.setItems(List.of());
            }
        }
    }

    private VerticalLayout createCard(String titleText, Span valueSpan) {
        H3 title = new H3(titleText);
        title.addClassNames(LumoUtility.FontSize.SMALL, LumoUtility.TextColor.SECONDARY, LumoUtility.Margin.Bottom.XSMALL);
        valueSpan.addClassNames(LumoUtility.FontSize.XLARGE, LumoUtility.FontWeight.BOLD);
        VerticalLayout card = new VerticalLayout(title, valueSpan);
        card.addClassNames(LumoUtility.Background.CONTRAST_5, LumoUtility.Padding.MEDIUM, LumoUtility.BorderRadius.MEDIUM);
        card.setWidthFull();
        card.setAlignItems(Alignment.START);
        return card;
    }

    @Override
    protected void onAttach(AttachEvent event) {
        super.onAttach(event);
        updateData();
        UI ui = event.getUI();
        UiPollRegistry.acquire(ui, 1000);
        pollRegistration = ui.addPollListener(e -> updateData());
    }

    @Override
    protected void onDetach(DetachEvent event) {
        if (pollRegistration != null) {
            pollRegistration.remove();
            pollRegistration = null;
        }
        UiPollRegistry.release(event.getUI());
        super.onDetach(event);
    }
}