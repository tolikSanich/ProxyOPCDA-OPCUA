package com.opcproxy.ui.views;

import com.opcproxy.mqtt.MqttMetrics;
import com.opcproxy.mqtt.MqttMetrics.MqttStatistics;
import com.opcproxy.mqtt.MqttPublisherService;
import com.opcproxy.ui.MainLayout;
import com.vaadin.flow.component.AttachEvent;
import com.vaadin.flow.component.DetachEvent;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.formlayout.FormLayout;
import com.vaadin.flow.component.html.H2;
import com.vaadin.flow.component.html.H3;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.router.PageTitle;
import com.vaadin.flow.router.Route;
import com.vaadin.flow.shared.Registration;
import com.vaadin.flow.theme.lumo.LumoUtility;
import jakarta.annotation.security.PermitAll;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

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

    private final Span connectionStatus = new Span();
    private final Span successCount = new Span("0");
    private final Span errorCount = new Span("0");
    private final Span droppedCount = new Span("0");
    private final Span bufferSize = new Span("0 / 0");
    private final Span avgLatency = new Span("0 мс");
    private final Span lastPublish = new Span("—");

    private Registration pollRegistration;
    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss");

    public MqttDashboardView(MqttPublisherService mqttPublisherService, MqttMetrics mqttMetrics) {
        this.mqttPublisherService = mqttPublisherService;
        this.mqttMetrics = mqttMetrics;
        addClassNames(LumoUtility.Padding.MEDIUM, LumoUtility.Gap.MEDIUM);
        setSizeFull();

        createHeader();
        createStatusCards();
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
    }

    @Override
    protected void onAttach(AttachEvent event) {
        super.onAttach(event);
        updateData(); // Первичная загрузка

        UI ui = event.getUI();
        ui.setPollInterval(2000); // Обновление каждые 2 секунды
        pollRegistration = ui.addPollListener(e -> updateData());
    }

    @Override
    protected void onDetach(DetachEvent event) {
        if (pollRegistration != null) {
            pollRegistration.remove();
            pollRegistration = null;
        }
        event.getUI().setPollInterval(-1); // Отключаем поллинг при уходе со страницы
        super.onDetach(event);
    }
}