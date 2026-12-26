package com.opcproxy.ui.views.scada;

import com.opcproxy.alarm.AlarmEventService;
import com.opcproxy.alarm.AlarmEventService.Event;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;

/**
 * Верхняя полоса тревог (как в iFIX). Показывает самое свежее неквитированное
 * событие по шлюзу; «Квитировать» пишет через AlarmEventService.ack с аудитом.
 *
 * <p>Mute звука — состояние сессии UI и живёт в ScadaView; ack — персистентный.
 * Это разные операции (мини-ТЗ: разделение подтверждено).
 */
public class ScadaAlarmBanner extends HorizontalLayout {

    private static final DateTimeFormatter TS =
            DateTimeFormatter.ofPattern("dd.MM HH:mm:ss").withZone(ZoneId.systemDefault());

    private final transient AlarmEventService alarms;
    private final String actor;
    private final Span text = new Span("ТРЕВОГ НЕТ");
    private final Span counter = new Span();
    private final Button ack = new Button("Квитировать", VaadinIcon.CHECK.create());
    private Long currentId;

    public ScadaAlarmBanner(AlarmEventService alarms, String actor, boolean canAck) {
        this.alarms = alarms;
        this.actor = actor;
        setWidthFull();
        setPadding(false);
        setSpacing(true);
        setAlignItems(FlexComponent.Alignment.CENTER);
        getStyle().set("gap", "10px").set("padding", "5px 12px").set("flex", "none")
                .set("background", "#151b22").set("border-bottom", "1px solid #2b3540");

        text.getStyle().set("font", "700 12px var(--lumo-font-family-mono, monospace)")
                .set("color", "#66bb6a").set("flex", "1 1 auto")
                .set("overflow", "hidden").set("text-overflow", "ellipsis")
                .set("white-space", "nowrap");
        counter.getStyle().set("font-size", "11px").set("color", "#90a4ae")
                .set("white-space", "nowrap");
        ack.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_ERROR);
        ack.setEnabled(false);
        ack.setVisible(canAck);
        ack.addClickListener(e -> ackCurrent());
        add(text, counter, ack);
        refresh();
    }

    /** Вызывается из насоса с троттлингом; читает только счётчики и top-1. */
    public void refresh() {
        try {
            List<Event> top = alarms.query(Instant.now().minus(7, ChronoUnit.DAYS),
                    Instant.now(), null, null, true, 1);
            counter.setText("неквит.: " + alarms.unackedCount()
                    + " · активных: " + alarms.activeNow());
            if (top.isEmpty()) {
                currentId = null;
                text.setText("ТРЕВОГ НЕТ");
                text.getStyle().set("color", "#66bb6a");
                ack.setEnabled(false);
                return;
            }
            Event e = top.get(0);
            currentId = e.id();
            text.setText("⚠ " + TS.format(e.ts()) + "  " + e.tagName()
                    + "  [" + e.level() + "]  " + e.stateLabel()
                    + (e.value() == null ? "" : "  значение " + e.value()));
            text.getElement().setAttribute("title", e.eventHint());
            text.getStyle().set("color", e.color() == null ? "#ef5350" : e.color());
            ack.setEnabled(true);
        } catch (Exception ex) {
            text.setText("Журнал тревог недоступен");
            text.getStyle().set("color", "#ffa726");
        }
    }

    private void ackCurrent() {
        if (currentId == null) {
            return;
        }
        int n = alarms.ack(List.of(currentId), actor, "Квитировано с мнемосхемы SCADA");
        Notification.show(n > 0 ? "Квитировано" : "Событие уже квитировано",
                2000, Notification.Position.BOTTOM_END);
        refresh();
    }
}