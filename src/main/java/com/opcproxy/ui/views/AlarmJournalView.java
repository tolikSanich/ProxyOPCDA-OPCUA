package com.opcproxy.ui.views;

import com.opcproxy.alarm.AlarmEventService;
import com.opcproxy.alarm.AlarmEventService.Event;
import com.opcproxy.alarm.AlarmProperties;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.repository.TagRepository;
import com.opcproxy.ui.MainLayout;
import com.vaadin.flow.component.AttachEvent;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.DetachEvent;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.combobox.MultiSelectComboBox;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.H2;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.FlexLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.router.PageTitle;
import com.vaadin.flow.router.Route;
import com.vaadin.flow.spring.security.AuthenticationContext;
import com.vaadin.flow.spring.security.VaadinAwareSecurityContextHolderStrategy;
import jakarta.annotation.security.PermitAll;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** H-6: журнал алармов — фильтры, квитирование, выгрузка, live-хвост. */
@PageTitle("Журнал алармов")
@Route(value = "alarms", layout = MainLayout.class)
@PermitAll
public class AlarmJournalView extends VerticalLayout {

    private static final DateTimeFormatter TS =
            DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss").withZone(ZoneId.systemDefault());

    private enum Preset {
        H1("1 час", Duration.ofHours(1)),
        H8("Смена · 8 ч", Duration.ofHours(8)),
        D1("Сутки", Duration.ofHours(24)),
        D7("Неделя", Duration.ofDays(7)),
        D30("Месяц", Duration.ofDays(30));
        final String label; final Duration span;
        Preset(String l, Duration s) { label = l; span = s; }
    }
    private final Checkbox onlyFiredCb = new Checkbox("Только срабатывания");
    private final transient AlarmEventService service;
    private final transient TagRepository tags;
    private final transient AlarmProperties props;
    private final transient AuthenticationContext auth;

    private final ComboBox<Preset> periodBox = new ComboBox<>("Период");
    private final MultiSelectComboBox<Tag> tagBox = new MultiSelectComboBox<>("Теги");
    private final MultiSelectComboBox<String> levelBox = new MultiSelectComboBox<>("Уровни");
    private final Checkbox unackedCb = new Checkbox("Только неквитированные");
    private final Checkbox liveCb = new Checkbox("Live");
    private final IntegerFieldHolder liveSec = new IntegerFieldHolder();

    private final Grid<Event> grid = new Grid<>();
    private final Span stats = new Span();
    private List<Event> rows = List.of();
    private ScheduledExecutorService tail;

    /** Небольшая обёртка, чтобы не тянуть лишний импорт в поле. */
    private static final class IntegerFieldHolder extends com.vaadin.flow.component.textfield.IntegerField {
        IntegerFieldHolder() {
            setMin(2); setMax(60); setValue(5); setWidth("80px");
        }
    }

    public AlarmJournalView(AlarmEventService service, TagRepository tags,
                            AlarmProperties props, AuthenticationContext auth) {
        this.service = service;
        this.tags = tags;
        this.props = props;
        this.auth = auth;

        setSizeFull();
        setPadding(false);
        setSpacing(false);
        getStyle().set("background", "linear-gradient(180deg,#f7f9fc,#eef2f7)");
        Component content = body();
        add(header(), toolbar(), content);
        expand(content);
    }

    private Component header() {
        H2 t = new H2("Журнал алармов");
        boolean canAck = hasAnyRole("ADMIN", "OPERATOR");
        t.getStyle().set("margin", "0").set("color", "#fff").set("font-size", "22px");
        Span s = new Span("Срабатывания и возвраты в норму · квитирование · выгрузка");
        s.getStyle().set("color", "rgba(255,255,255,.82)").set("font-size", "13px");
        VerticalLayout left = new VerticalLayout(t, s);
        left.setPadding(false); left.setSpacing(false);

        Button ackSel = new Button("Квитировать выбранные", VaadinIcon.CHECK_CIRCLE_O.create(), e -> ackSelected());
        ackSel.setVisible(canAck);

        Button ackAll = new Button("Квитировать все видимые", VaadinIcon.CHECK_CIRCLE.create(), e -> ackVisible());
        Button csv = new Button("CSV", VaadinIcon.FILE_TEXT_O.create(), e -> exportCsv());
        ackAll.setVisible(canAck);
        for (Button b : List.of(ackSel, ackAll, csv)) {
            b.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
            b.getElement().getStyle().set("color", "#fff");
        }
        FlexLayout right = new FlexLayout(ackSel, ackAll, csv);
        right.getStyle().set("gap", "8px");
        right.setAlignItems(FlexComponent.Alignment.CENTER);

        FlexLayout bar = new FlexLayout(left, right);
        bar.setFlexWrap(FlexLayout.FlexWrap.WRAP);
        bar.setAlignItems(FlexComponent.Alignment.CENTER);
        bar.setJustifyContentMode(FlexComponent.JustifyContentMode.BETWEEN);
        bar.getStyle().set("gap", "16px").set("width", "100%");

        Div d = new Div(bar);
        d.setWidthFull();
        d.getStyle().set("padding", "16px 20px")
                .set("background", "linear-gradient(118deg,#b71c1c 0%,#e53935 38%,#fb8c00 72%,#8e24aa 100%)")
                .set("box-shadow", "0 10px 30px rgba(183,28,28,.26)");
        return d;
    }

    private Component toolbar() {
        periodBox.setItems(Preset.values());
        periodBox.setItemLabelGenerator(p -> p.label);
        periodBox.setValue(Preset.H8);
        periodBox.setWidth("170px");
        periodBox.addValueChangeListener(e -> reload());

        tagBox.setWidth("300px");
        tagBox.setItemLabelGenerator(Tag::getName);
        tagBox.setPlaceholder("Все теги");
        tagBox.addValueChangeListener(e -> reload());

        levelBox.setItems("HH", "HIGH", "LOW", "LL");
        levelBox.setWidth("200px");
        levelBox.setPlaceholder("Все уровни");
        levelBox.addValueChangeListener(e -> reload());

        unackedCb.addValueChangeListener(e -> reload());
        liveCb.addValueChangeListener(e -> applyTail());

        Button refresh = new Button("Обновить", VaadinIcon.REFRESH.create(), e -> reload());
        refresh.addThemeVariants(ButtonVariant.LUMO_PRIMARY);

        stats.getStyle().set("font-size", "12px").set("color", "#455a64");
        FlexLayout f = new FlexLayout(periodBox, tagBox, levelBox, unackedCb, onlyFiredCb, liveCb, liveSec, refresh, stats);
        onlyFiredCb.addValueChangeListener(e -> reload());
        f.setFlexWrap(FlexLayout.FlexWrap.WRAP);
        f.setAlignItems(FlexComponent.Alignment.BASELINE);
        f.getStyle().set("gap", "12px").set("padding", "12px 20px").set("width", "100%")
                .set("background", "rgba(255,255,255,.9)")
                .set("border-bottom", "1px solid rgba(183,28,28,.12)");
        return f;
    }

    private Component body() {
        grid.setSelectionMode(Grid.SelectionMode.MULTI);
        grid.addColumn(e -> TS.format(e.ts())).setHeader("Время").setWidth("180px").setFlexGrow(0);
        grid.addColumn(Event::tagName).setHeader("Тег").setFlexGrow(1);
        grid.addComponentColumn(e -> {
            Span chip = new Span(e.level());
            chip.getStyle().set("font-size", "11px").set("font-weight", "700")
                    .set("color", "#fff").set("padding", "2px 8px").set("border-radius", "999px")
                    .set("background", e.color() == null ? "#607d8b" : e.color());
            return chip;
        }).setHeader("Уровень").setWidth("100px").setFlexGrow(0).setAutoWidth(true);
        grid.addComponentColumn(e -> {
            Span s = new Span(e.stateLabel());
            s.getStyle().set("font-weight", "600")
                    .set("color", e.active() ? "#c62828" : "#2e7d32");
            return s;
        }).setHeader("Состояние").setWidth("120px").setFlexGrow(0).setAutoWidth(true);
        grid.addColumn(e -> num(e.value())).setHeader("Значение").setWidth("120px").setFlexGrow(0);
        // «Уровень» → «Уставка»: это ИМЯ порога, а не серьёзность события
//        grid.addComponentColumn(e -> {
//            Span chip = new Span(e.level());
//            String c = e.color() == null ? "#607d8b" : e.color();
//            chip.getStyle().set("font-size", "11px").set("font-weight", "700")
//                    .set("padding", "2px 8px").set("border-radius", "999px");
//            if (e.active()) {
//                chip.getStyle().set("color", "#fff").set("background", c);
//            } else {
//                chip.getStyle().set("color", c).set("background", "transparent")
//                        .set("border", "1px solid " + c).set("opacity", ".7");
//            }
//            chip.getElement().setAttribute("title",
//                    "Порог" + num(e.preset()));
//            return chip;
//        }).setHeader("Уставка").setWidth("110px").setFlexGrow(0);

        // «Состояние» → «Событие»: направление перехода видно сразу
//        grid.addComponentColumn(e -> {
//            Span s = new Span(e.stateLabel());
//            s.getStyle().set("font-weight", "600").set("white-space", "nowrap")
//                    .set("color", e.active() ? "#c62828" : "#2e7d32");
//            s.getElement().setAttribute("title", e.eventHint());
//            return s;
//        }).setHeader("Событие").setWidth("150px").setFlexGrow(0);

        grid.addColumn(e -> nz(e.quality())).setHeader("Качество").setWidth("150px").setFlexGrow(0).setAutoWidth(true);
        grid.addComponentColumn(e -> {
            Span s = new Span(e.ack() ? "✓" : "—");
            s.getStyle().set("font-weight", "700")
                    .set("color", e.ack() ? "#2e7d32" : "#fb8c00");
            s.getElement().setAttribute("title", e.ack()
                    ? (nz(e.ackBy()) + " · " + (e.ackTs() == null ? "" : TS.format(e.ackTs()))
                    + (nz(e.note()).isEmpty() ? "" : "\n" + e.note()))
                    : "Не квитировано");
            return s;
        }).setHeader("Квит.").setWidth("80px").setFlexGrow(0).setAutoWidth(true);
        grid.addColumn(e -> nz(e.ackBy())).setHeader("Кто").setWidth("130px").setFlexGrow(0).setAutoWidth(true);

        grid.setEmptyStateText("Нет событий за выбранный период — расширьте период или снимите фильтры");
        grid.setSizeFull();
        grid.setPartNameGenerator(e -> e.active() && !e.ack() ? "alarm-row-hot" : null);

        VerticalLayout wrap = new VerticalLayout(grid);
        wrap.setPadding(true);
        wrap.setSpacing(false);
        wrap.setWidthFull();
        wrap.getStyle().set("min-height", "0");
        wrap.expand(grid);
        return wrap;
    }
    // ------------------------------------------------------------------

    private void reload() {
        Preset p = periodBox.getValue() == null ? Preset.H8 : periodBox.getValue();
        Instant to = Instant.now();
        Instant from = to.minus(p.span);
        Set<Long> ids = new LinkedHashSet<>();
        tagBox.getValue().forEach(t -> ids.add(t.getId()));
        Set<String> levels = new LinkedHashSet<>(levelBox.getValue());

        rows = service.query(from, to, ids, levels, Boolean.TRUE.equals(unackedCb.getValue()), props.getMaxRows());
        if (Boolean.TRUE.equals(onlyFiredCb.getValue())) {
            rows = rows.stream().filter(Event::active).toList();
        }
        grid.setItems(rows);
        stats.setText("Событий: " + rows.size()
                + " · неквитированных всего: " + service.unackedCount()
                + " · активных сейчас: " + service.activeNow());
    }

    private void ackSelected() {
        Set<Event> sel = grid.getSelectedItems();
        if (sel.isEmpty()) { Notification.show("Выберите события в таблице"); return; }
        ackDialog(sel.stream().map(Event::id).toList());
    }

    private void ackVisible() {
        List<Long> ids = rows.stream().filter(e -> !e.ack()).map(Event::id).toList();
        if (ids.isEmpty()) { Notification.show("Все видимые события уже квитированы"); return; }
        ackDialog(ids);
    }

    private void ackDialog(List<Long> ids) {
        Dialog d = new Dialog();
        d.setHeaderTitle("Квитирование · " + ids.size() + " событий");
        TextField note = new TextField("Комментарий");
        note.setWidthFull();
        note.setPlaceholder("Например: проверено, датчик заменён");
        d.add(note);
        Button ok = new Button("Квитировать", e -> {
            String user = auth.getPrincipalName().orElse("operator");
            int n = service.ack(ids, user, note.getValue());
            Notification.show("Квитировано: " + n, 2500, Notification.Position.BOTTOM_END);
            d.close();
            reload();
        });
        ok.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        d.getFooter().add(new Button("Отмена", e -> d.close()), ok);
        d.open();
    }

    private void exportCsv() {
        if (rows.isEmpty()) { Notification.show("Нет событий для выгрузки"); return; }
        StringBuilder b = new StringBuilder("ts;tag;level;state;value;preset;quality;ack;ack_by;ack_ts;note\n");
        for (Event e : rows) {
            b.append(e.ts()).append(';').append(e.tagName()).append(';').append(e.level()).append(';')
                    .append(e.stateLabel()).append(';').append(num(e.value())).append(';')
                    .append(num(e.preset())).append(';').append(nz(e.quality())).append(';')
                    .append(e.ack()).append(';').append(nz(e.ackBy())).append(';')
                    .append(e.ackTs() == null ? "" : e.ackTs()).append(';')
                    .append(nz(e.note()).replace(';', ',')).append('\n');
        }
        String href = "data:text/csv;base64," + Base64.getEncoder()
                .encodeToString(b.toString().getBytes(StandardCharsets.UTF_8));
        UI.getCurrent().getPage().executeJs(
                "const a=document.createElement('a');a.href=$0;a.download=$1;"
                        + "document.body.appendChild(a);a.click();a.remove();",
                href, "alarm-journal.csv");
    }

    private void applyTail() {
        if (tail != null) { tail.shutdownNow(); tail = null; }
        if (!Boolean.TRUE.equals(liveCb.getValue())) return;
        UI ui = getUI().orElse(null);
        if (ui == null) return;
        int sec = Math.max(2, liveSec.getValue() == null ? 5 : liveSec.getValue());
        tail = Executors.newSingleThreadScheduledExecutor(r -> Thread.ofVirtual().name("alarm-tail").unstarted(r));
        tail.scheduleAtFixedRate(() -> {
            if (ui.isClosing()) return;
            ui.access(this::reload);
        }, sec, sec, TimeUnit.SECONDS);
    }

    @Override
    protected void onAttach(AttachEvent e) {
        super.onAttach(e);
        List<Tag> all = new ArrayList<>(tags.findAll());
        all.sort(Comparator.comparing(Tag::getName));
        tagBox.setItems(all);
        reload();
        applyTail();
    }

    @Override
    protected void onDetach(DetachEvent e) {
        if (tail != null) { tail.shutdownNow(); tail = null; }
        super.onDetach(e);
    }

    private static String num(Double v) {
        if (v == null) return "—";
        return v == Math.rint(v) && Math.abs(v) < 1e15
                ? String.valueOf(v.longValue()) : String.format(Locale.ROOT, "%.3f", v);
    }

    private static String nz(String s) { return s == null ? "" : s; }

    private boolean hasRole(String role) {
        var auth = new VaadinAwareSecurityContextHolderStrategy().getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated()) return false;
        return auth.getAuthorities().stream()
                .anyMatch(a -> a.getAuthority().equals("ROLE_" + role));
    }

    private boolean hasAnyRole(String... roles) {
        var auth = new VaadinAwareSecurityContextHolderStrategy().getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated()) return false;
        for (String role : roles) {
            if (auth.getAuthorities().stream()
                    .anyMatch(a -> a.getAuthority().equals("ROLE_" + role))) {
                return true;
            }
        }
        return false;
    }
}