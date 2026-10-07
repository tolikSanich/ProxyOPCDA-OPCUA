package com.opcproxy.ui.views;

import com.opcproxy.persistence.audit.AuditService;
import com.opcproxy.persistence.entity.AuditLog;
import com.opcproxy.ui.MainLayout;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.datepicker.DatePicker;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.html.H2;
import com.vaadin.flow.component.html.H3;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.Icon;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.data.provider.DataProvider;
import com.vaadin.flow.router.PageTitle;
import com.vaadin.flow.router.Route;
import com.vaadin.flow.theme.lumo.LumoUtility;
import jakarta.annotation.security.RolesAllowed;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Экран журнала аудита (ТЗ §5.9 «Audit», §5.10.5): все изменения конфигурации,
 * пишущиеся AuditInterceptor. Ленивый грид (CallbackDataProvider) — таблица
 * растёт неограниченно, грузим страницуми от БД (индексы V2: entity + timestamp).
 * Доступ — только ADMIN (ТЗ §5.10: аудит конфигурации шлюза).
 */
@PageTitle("Audit")
@Route(value = "audit", layout = MainLayout.class)
@RolesAllowed("ADMIN")
public class AuditView extends VerticalLayout {

    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss");

    private final AuditService auditService;

    private final ComboBox<String> entityTypeBox = new ComboBox<>("Объект");
    private final ComboBox<String> actionBox = new ComboBox<>("Действие");
    private final ComboBox<String> actorBox = new ComboBox<>("Пользователь");
    private final DatePicker fromDate = new DatePicker("С");
    private final DatePicker toDate = new DatePicker("По");
    private final Span totalLabel = new Span();

    private final Grid<AuditLog> grid = new Grid<>(AuditLog.class, false);
    private final DataProvider<AuditLog, Void> provider;

    public AuditView(AuditService auditService) {
        this.auditService = auditService;
        // ФИКС: DataProvider строим ПОСЛЕ присвоения зависимости. Сортировка всегда
        // по id DESC (id растёт вместе со временем, стабильна при одинаковых timestamp).
        this.provider = DataProvider.fromCallbacks(
                query -> {
                    int limit = Math.max(1, query.getLimit());
                    var pageable = org.springframework.data.domain.PageRequest.of(
                            query.getOffset() / limit, limit,
                            org.springframework.data.domain.Sort.by(
                                    org.springframework.data.domain.Sort.Direction.DESC, "id"));
                    return auditService.search(entityType(), action(), actor(),
                            fromTs(), toTs(), pageable).stream();
                },
                query -> (int) auditService.count(entityType(), action(),
                        actor(), fromTs(), toTs()));
        addClassNames(LumoUtility.Padding.MEDIUM, LumoUtility.Gap.MEDIUM);
        setSizeFull();

        createHeader();
        createFilters();
        createGrid();
    }

    private void createHeader() {
        H2 title = new H2("Журнал аудита");
        title.addClassNames(LumoUtility.Margin.Bottom.NONE);

        Button refresh = new Button("Обновить", new Icon(VaadinIcon.REFRESH));
        refresh.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        refresh.addClickListener(e -> {
            loadFilterDictionaries();
            provider.refreshAll();
        });

        HorizontalLayout header = new HorizontalLayout(title, totalLabel, refresh);
        header.setWidthFull();
        header.setAlignItems(FlexComponent.Alignment.CENTER);
        header.expand(title);
        add(header);
    }

    private void createFilters() {
        for (ComboBox<String> box : new ComboBox[]{entityTypeBox, actorBox}) {
            box.setAllowCustomValue(true);          // частичное имя ищем как substring
            box.setClearButtonVisible(true);
        }
        actionBox.setClearButtonVisible(true);
        loadFilterDictionaries();

        Runnable apply = () -> {
            updateTotal();
            provider.refreshAll();
        };
        entityTypeBox.addValueChangeListener(e -> apply.run());
        actionBox.addValueChangeListener(e -> apply.run());
        actorBox.addValueChangeListener(e -> apply.run());
        fromDate.addValueChangeListener(e -> apply.run());
        toDate.addValueChangeListener(e -> apply.run());

        HorizontalLayout filters = new HorizontalLayout(
                entityTypeBox, actionBox, actorBox, fromDate, toDate);
        filters.setWidthFull();
        filters.setAlignItems(FlexComponent.Alignment.END);
        filters.expand(actorBox);
        add(filters);
    }

    private void createGrid() {
        grid.setSizeFull();

        grid.addColumn(a -> a.getTimestamp() != null ? TS_FMT.format(a.getTimestamp()) : "—")
                .setHeader("Время").setFlexGrow(1).setResizable(true);
        grid.addColumn(AuditLog::getActor)
                .setHeader("Пользователь").setFlexGrow(1).setResizable(true);
        grid.addColumn(AuditLog::getAction)
                .setHeader("Действие").setFlexGrow(1).setResizable(true);
        grid.addColumn(a -> a.getEntityType() + (a.getEntityId() != null
                        ? " #" + a.getEntityId() : ""))
                .setHeader("Объект").setFlexGrow(1).setResizable(true);
        grid.addComponentColumn(this::detailsButton)
                .setHeader("Детали").setFlexGrow(0).setWidth("110px");

        grid.setDataProvider(provider);
        add(grid);
        updateTotal();
    }

    private Button detailsButton(AuditLog a) {
        Button b = new Button("Развернуть", new Icon(VaadinIcon.EYE));
        b.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        b.addClickListener(e -> openDetails(a));
        return b;
    }

    /** Диалог «было → стало»: oldValue/newValue бывают длинными (formatState до 2000 симв.). */
    private void openDetails(AuditLog a) {
        Dialog d = new Dialog();
        d.setHeaderTitle("Изменение: " + a.getEntityType()
                + (a.getEntityId() != null ? " #" + a.getEntityId() : ""));
        d.setWidth("720px");

        VerticalLayout content = new VerticalLayout(
                labeled("Было", a.getOldValue()),
                labeled("Стало", a.getNewValue()),
                labeled("Детали", a.getDetails()));
        content.setPadding(false);

        Button close = new Button("Закрыть", ev -> d.close());
        content.add(close);
        d.add(content);
        d.open();
    }

    private VerticalLayout labeled(String caption, String value) {
        com.vaadin.flow.component.html.H3 cap = new H3(caption);   // ФИКС: valueOf("Было") кидал исключение
        Span val = new Span(value != null ? value : "—");
        val.addClassNames(LumoUtility.FontSize.SMALL);
        val.getStyle().set("font-family", "var(--lumo-font-family-mono, monospace)");
        val.getStyle().set("white-space", "pre-wrap");
        val.getStyle().set("word-break", "break-all");
        return new VerticalLayout(cap, val);
    }

    // ------------------------------------------------------------------

    private void loadFilterDictionaries() {
        try {
            entityTypeBox.setItems(auditService.distinctEntityTypes());
            actionBox.setItems(auditService.distinctActions());
            actorBox.setItems(auditService.distinctActors());
        } catch (Exception ignore) { /* пустая таблица при первом запуске */ }
    }

    private void updateTotal() {
        try {
            totalLabel.setText("Записей: " + auditService.count(
                    entityType(), action(), actor(), fromTs(), toTs()));
        } catch (Exception ignore) { totalLabel.setText(""); }
    }

    private String entityType() { return trimToNull(entityTypeBox.getValue()); }
    private String action()     { return trimToNull(actionBox.getValue()); }
    private String actor()      { return trimToNull(actorBox.getValue()); }

    /** to — ЭКСКЛЮЗИВНО: выбранный день включается целиком (next day 00:00). */
    private LocalDateTime fromTs() {
        return fromDate.getValue() != null ? fromDate.getValue().atStartOfDay() : null;
    }

    private LocalDateTime toTs() {
        return toDate.getValue() != null ? toDate.getValue().plusDays(1).atStartOfDay() : null;
    }

    private static String trimToNull(String v) {
        return v == null || v.isBlank() ? null : v.trim();
    }
}