package com.opcproxy.ui.views;

import com.opcproxy.mqtt.EmbeddedMqttBrokerService;
import com.opcproxy.mqtt.MqttMetrics;
import com.opcproxy.mqtt.MqttMetrics.MqttStatistics;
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
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.Icon;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.router.PageTitle;
import com.vaadin.flow.router.Route;
import com.vaadin.flow.shared.Registration;
import com.vaadin.flow.theme.lumo.LumoUtility;
import jakarta.annotation.security.PermitAll;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * Экран мониторинга MQTT-публикатора (ТЗ §5.6, §5.8.3.7).
 * Отображает статус подключения, счетчики событий и метрики производительности в реальном времени.
 */
@PageTitle("MQTT Dashboard")
@Route(value = "mqtt-dashboard", layout = MainLayout.class)
@PermitAll
public class MqttDashboardView extends VerticalLayout {

    private final MqttPublisherService mqttPublisherService;
    private final MqttMetrics mqttMetrics;
    private final EmbeddedMqttBrokerService embeddedBrokerService;

    private final Span connectionStatus = new Span();
    private final Span successCount = new Span("0");
    private final Span errorCount = new Span("0");
    private final Span droppedCount = new Span("0");
    private final Span bufferSize = new Span("0 / 0");
    private final Span avgLatency = new Span("0 мс");
    private final Span lastPublish = new Span("—");
    // Встроенный Moquette-брокер (стенд): статус/порт/счётчики
    // Встроенный Moquette-брокер (стенд): статус/порт/счётчики
    private final Span embeddedBrokerStatus = new Span("—");
    // Фича C: панель подключённых клиентов (диагностика приёмки §5.8)
    private final Grid<EmbeddedMqttBrokerService.ClientInfo> clientsGrid =
            new Grid<>(EmbeddedMqttBrokerService.ClientInfo.class, false);
    private final Span clientsPlaceholder = new Span(
            "Встроенный брокер выключен — панель клиентов недоступна");
    /** Предыдущий снимок: setItems только при изменении (poll не сбрасывает выделение). */
    private List<EmbeddedMqttBrokerService.ClientInfo> lastClients = List.of();

    private Registration pollRegistration;
    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss");

    public MqttDashboardView(MqttPublisherService mqttPublisherService, MqttMetrics mqttMetrics,
                             EmbeddedMqttBrokerService embeddedBrokerService) {
        this.mqttPublisherService = mqttPublisherService;
        this.mqttMetrics = mqttMetrics;
        this.embeddedBrokerService = embeddedBrokerService;
        addClassNames(LumoUtility.Padding.MEDIUM, LumoUtility.Gap.MEDIUM);
        setSizeFull();

        createHeader();
        createStatusCards();
        createClientsPanel();
    }
    /**
     * Фича C: живой список клиентов встроенного брокера + принудительное
     * отключение. Две кнопки: «Отключить» (сессия живёт) и «Отключить и
     * очистить сессию» (лечит залипшие QoS1/2-сессии убитых наблюдателей).
     * ВАЖНО: наш публикатор (clientId из app.mqtt.client-id) тоже виден в
     * списке — его отключение безопасно (watchdog/automaticReconnect поднимут).
     */
    private void createClientsPanel() {
        H3 title = new H3("Подключённые клиенты встроенного брокера");

        clientsGrid.addColumn(EmbeddedMqttBrokerService.ClientInfo::clientId).setHeader("Client ID").setResizable(true);
        clientsGrid.addColumn(c -> c.address() + ":" + c.port())
                .setHeader("Адрес").setResizable(true);
        clientsGrid.addComponentColumn(c -> {
            Button kick = new Button("Отключить", new Icon(VaadinIcon.CLOSE_CIRCLE));
            kick.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY,
                    ButtonVariant.LUMO_ERROR);
            kick.addClickListener(e -> {
                embeddedBrokerService.disconnectClient(c.clientId());
                updateData();   // немедленный отклик, не ждём poll
            });

            Button purge = new Button("Отключить и очистить сессию", new Icon(VaadinIcon.TRASH));
            purge.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY,
                    ButtonVariant.LUMO_ERROR);
            purge.addClickListener(e -> {
                embeddedBrokerService.disconnectAndPurgeClientState(c.clientId());
                updateData();
            });

            HorizontalLayout actions = new HorizontalLayout(kick, purge);
            actions.setSpacing(false);
            actions.setJustifyContentMode(FlexComponent.JustifyContentMode.CENTER);
            return actions;
        }).setHeader("Действия").setFlexGrow(0);

        clientsGrid.setWidthFull();
        clientsGrid.setHeight("220px");
        clientsPlaceholder.addClassNames(LumoUtility.TextColor.SECONDARY, LumoUtility.FontSize.SMALL);

        add(title, clientsGrid, clientsPlaceholder);
    }
    private void createHeader() {
        H2 title = new H2("Мониторинг MQTT");
        title.addClassNames(LumoUtility.Margin.Bottom.NONE);
        add(title);
    }

    private void createStatusCards() {
        // ИСПРАВЛЕНО: Используем FormLayout, так как именно он поддерживает ResponsiveStep в Vaadin 24/25
        FormLayout cards = new FormLayout();
        cards.setWidthFull();

        cards.setResponsiveSteps(
                new FormLayout.ResponsiveStep("0", 1),
                new FormLayout.ResponsiveStep("600px", 2),
                new FormLayout.ResponsiveStep("900px", 4)
        );
        cards.getStyle().set("gap", "var(--lumo-space-m)");

        cards.add(createCard("Статус подключения", connectionStatus));
        cards.add(createCard("Успешные публикации", successCount));
        cards.add(createCard("Ошибки публикации", errorCount));
        cards.add(createCard("Отброшено (переполнение)", droppedCount));
        cards.add(createCard("Размер буфера", bufferSize));
        cards.add(createCard("Средняя задержка", avgLatency));
        cards.add(createCard("Последняя публикация", lastPublish));
        cards.add(createCard("Встроенный брокер (стенд)", embeddedBrokerStatus));


        add(cards);
    }

    private VerticalLayout createCard(String titleText, Span valueSpan) {
        H3 title = new H3(titleText);
        title.addClassNames(
                LumoUtility.FontSize.SMALL,
                LumoUtility.TextColor.SECONDARY,
                LumoUtility.Margin.Bottom.XSMALL
        );

        valueSpan.addClassNames(LumoUtility.FontSize.XLARGE, LumoUtility.FontWeight.BOLD);

        VerticalLayout card = new VerticalLayout(title, valueSpan);
        card.addClassNames(
                LumoUtility.Background.CONTRAST_5,
                LumoUtility.Padding.MEDIUM,
                LumoUtility.BorderRadius.MEDIUM
        );
        card.setWidthFull();
        card.setAlignItems(Alignment.START);
        return card;
    }

    private void updateData() {
        // 1. Статус подключения
        boolean connected = mqttPublisherService.isConnected();
        connectionStatus.setText(connected ? "ПОДКЛЮЧЕНО" : "ОТКЛЮЧЕНО");
        connectionStatus.getStyle().set("color", connected
                ? "var(--lumo-success-color)" :
                "var(--lumo-error-color)");

        // 2. Метрики
        MqttStatistics stats = mqttMetrics.getStatistics();
        successCount.setText(String.valueOf(stats.publishSuccessCount()));
        errorCount.setText(String.valueOf(stats.publishErrorCount()));
        droppedCount.setText(String.valueOf(stats.messagesDroppedCount()));
        bufferSize.setText(stats.currentBufferSize() + " / " + stats.bufferCapacity());
        avgLatency.setText(String.format("%.2f мс", stats.avgPublishLatencyMs()));

        // 3. Время последней публикации
        if (stats.lastPublishTimestamp() > 0) {
            Instant instant = Instant.ofEpochMilli(stats.lastPublishTimestamp());
            lastPublish.setText(instant.atZone(ZoneId.systemDefault()).format(TS_FMT));
            lastPublish.getStyle().set("color", "var(--lumo-success-color)");
        } else {
            lastPublish.setText("—");
            lastPublish.getStyle().set("color", "var(--lumo-text-color)");
        }

        // 4. Встроенный Moquette-брокер (клиенты — из listConnectedClients брокера)
        if (embeddedBrokerService.isRunning()) {
            embeddedBrokerStatus.setText("ЗАПУЩЕН, порт " + embeddedBrokerService.getBindPort()
                    + ", сообщений: " + embeddedBrokerService.getPublishedCount()
                    + ", клиентов: " + embeddedBrokerService.getClientCount());
            embeddedBrokerStatus.getStyle().set("color", "var(--lumo-success-color)");
        } else {
            embeddedBrokerStatus.setText("ВЫКЛЮЧЕН");
            embeddedBrokerStatus.getStyle().set("color", "var(--lumo-text-color-secondary)");
        }

        // 5. Фича C: обновление панели клиентов. setItems ТОЛЬКО при изменении
        // списка — иначе poll (2 c) сбрасывал бы выделение строки
        boolean brokerOn = embeddedBrokerService.isRunning();
        clientsGrid.setVisible(brokerOn);
        clientsPlaceholder.setVisible(!brokerOn);
        if (brokerOn) {
            List<EmbeddedMqttBrokerService.ClientInfo> clients = embeddedBrokerService.listClients();
            if (!clients.equals(lastClients)) {
                lastClients = clients;
                clientsGrid.setItems(clients);
            }
        } else {
            lastClients = List.of();
        }
    }

    @Override
    protected void onAttach(AttachEvent event) {
        super.onAttach(event);
        updateData(); // Первичная загрузка

        UI ui = event.getUI();
        UiPollRegistry.acquire(ui, 1000);   // P2-11: унифицировано с остальными view
        pollRegistration = ui.addPollListener(e -> updateData());
    }

    @Override
    protected void onDetach(DetachEvent event) {
        if (pollRegistration != null) {
            pollRegistration.remove();
            pollRegistration = null;
        }
        UiPollRegistry.release(event.getUI());   // P2-11
        super.onDetach(event);
    }
}