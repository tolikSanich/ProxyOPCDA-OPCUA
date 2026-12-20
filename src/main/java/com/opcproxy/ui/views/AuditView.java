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
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.data.provider.DataProvider;
import com.vaadin.flow.router.BeforeEnterEvent;
import com.vaadin.flow.router.BeforeEnterObserver;
import com.vaadin.flow.router.PageTitle;
import com.vaadin.flow.router.Route;
import com.vaadin.flow.theme.lumo.LumoUtility;
import jakarta.annotation.security.RolesAllowed;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * Экран журнала аудита (ТЗ §5.9 «Audit», §5.10.5): все изменения конфигурации,
 * пишущиеся AuditInterceptor. Ленивый грид (CallbackDataProvider) — таблица
 * растёт неограниченно, грузим страницами от БД (индексы V2: entity + timestamp).
 * Доступ — только ADMIN (ТЗ §5.10: аудит конфигурации шлюза).
 *
 * <p>Этап 5: выгрузка отфильтрованного журнала в CSV (Blob, без StreamResource)
 * и переход «Аудит тега» — deep-link {@code /audit?entityType=Tag&entityId=N}.
 */
@PageTitle("Аудит")
@Route(value = "audit", layout = MainLayout.class)
@RolesAllowed("ADMIN")
public class AuditView extends VerticalLayout implements BeforeEnterObserver {

    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss");
    /** Потолог выгрузки: журнал может быть на миллионы строк. */
    private static final int EXPORT_LIMIT = 50_000;

    private final AuditService auditService;

    private final ComboBox<String> entityTypeBox = new ComboBox<>("Объект");
    private final ComboBox<String> actionBox = new ComboBox<>("Действие");
    private final ComboBox<String> actorBox = new ComboBox<>("Пользователь");
    private final DatePicker fromDate = new DatePicker("С");
    private final DatePicker toDate = new DatePicker("По");
    private final Span totalLabel = new Span();
    private final Button entityChip = new Button();

    /** Фильтр по конкретному объекту из deep-link; null — не задан. */
    private Long entityIdFilter;

    private final Grid<AuditLog> grid = new Grid<>(AuditLog.class, false);
    private final DataProvider<AuditLog, Void> provider;

    public AuditView(AuditService auditService) {
        this.auditService = auditService;
        // DataProvider строим ПОСЛЕ присвоения зависимости. Сортировка всегда
        // по id DESC (id растёт вместе со временем, стабильна при равных timestamp).
        this.provider = DataProvider.fromCallbacks(
                query -> {
                    int limit = Math.max(1, query.getLimit());
                    var pageable = PageRequest.of(query.getOffset() / limit, limit,
                            Sort.by(Sort.Direction.DESC, "id"));
                    return auditService.search(entityType(), entityIdFilter, action(), actor(),
                            fromTs(), toTs(), pageable).stream();
                },
                query -> (int) auditService.count(entityType(), entityIdFilter, action(),
                        actor(), fromTs(), toTs()));
        addClassNames(LumoUtility.Padding.MEDIUM, LumoUtility.Gap.MEDIUM);
        setSizeFull();

        createHeader();
        createFilters();
        createGrid();
    }

    /** Deep-link «Аудит тега»: /audit?entityType=Tag&entityId=123. */
    @Override
    public void beforeEnter(BeforeEnterEvent event) {
        Map<String, List<String>> params = event.getLocation().getQueryParameters().getParameters();
        String type = first(params.get("entityType"));
        String idRaw = first(params.get("entityId"));

        Long id = null;
        if (idRaw != null) {
            try {
                id = Long.valueOf(idRaw.trim());
            } catch (NumberFormatException ignore) {
                // мусорный параметр игнорируем, фильтр по объекту не применяем
            }
        }
        entityIdFilter = id;

        if (type != null && !type.isBlank()) {
            List<String> items = new ArrayList<>(auditService.distinctEntityTypes());
            if (!items.contains(type)) {
                items.add(type);
            }
            entityTypeBox.setItems(items);
            entityTypeBox.setValue(type);
        }
        updateEntityChip();
        updateTotal();
        provider.refreshAll();
    }

    private static String first(List<String> values) {
        return values == null || values.isEmpty() ? null : values.get(0);
    }

    private void createHeader() {
        H2 title = new H2("Журнал аудита");
        title.addClassNames(LumoUtility.Margin.Bottom.NONE);

        Button export = new Button("Экспорт CSV", new Icon(VaadinIcon.DOWNLOAD));
        export.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        export.setTooltipText("Выгрузить отфильтрованный журнал (не более "
                + EXPORT_LIMIT + " последних записей)");
        export.addClickListener(e -> exportCsv());

        Button refresh = new Button("Обновить", new Icon(VaadinIcon.REFRESH));
        refresh.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        refresh.addClickListener(e -> {
            loadFilterDictionaries();
            updateTotal();
            provider.refreshAll();
        });

        HorizontalLayout header = new HorizontalLayout(title, totalLabel, export, refresh);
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

        entityChip.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        entityChip.setIcon(new Icon(VaadinIcon.CLOSE_SMALL));
        entityChip.setVisible(false);
        entityChip.setTooltipText("Снять фильтр по конкретному объекту");
        entityChip.addClickListener(e -> {
            entityIdFilter = null;
            updateEntityChip();
            apply.run();
        });

        HorizontalLayout filters = new HorizontalLayout(
                entityTypeBox, actionBox, actorBox, fromDate, toDate, entityChip);
        filters.setWidthFull();
        filters.setAlignItems(FlexComponent.Alignment.END);
        filters.expand(actorBox);
        add(filters);
    }

    private void updateEntityChip() {
        boolean on = entityIdFilter != null;
        entityChip.setVisible(on);
        if (on) {
            String type = entityType() == null ? "Объект" : entityType();
            entityChip.setText(type + " #" + entityIdFilter);
        }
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
        H3 cap = new H3(caption);
        Span val = new Span(value != null ? value : "—");
        val.addClassNames(LumoUtility.FontSize.SMALL);
        val.getStyle().set("font-family", "var(--lumo-font-family-mono, monospace)");
        val.getStyle().set("white-space", "pre-wrap");
        val.getStyle().set("word-break", "break-all");
        return new VerticalLayout(cap, val);
    }

    // ------------------------------------------------------------------
    // Экспорт CSV
    // ------------------------------------------------------------------

    private void exportCsv() {
        try {
            long total = auditService.count(entityType(), entityIdFilter, action(), actor(),
                    fromTs(), toTs());
            if (total == 0) {
                Notification.show("Нет записей для выгрузки — ослабьте фильтры",
                        3000, Notification.Position.BOTTOM_END);
                return;
            }
            var pageable = PageRequest.of(0, EXPORT_LIMIT, Sort.by(Sort.Direction.DESC, "id"));
            List<AuditLog> rows = auditService.search(entityType(), entityIdFilter, action(),
                    actor(), fromTs(), toTs(), pageable).getContent();

            StringBuilder sb = new StringBuilder("\uFEFF");   // BOM — кириллица в Excel
            sb.append("Время;Пользователь;Действие;Тип объекта;ID объекта;Было;Стало;Детали\n");
            for (AuditLog a : rows) {
                sb.append(csv(a.getTimestamp() != null ? TS_FMT.format(a.getTimestamp()) : "")).append(';')
                        .append(csv(a.getActor())).append(';')
                        .append(csv(a.getAction())).append(';')
                        .append(csv(a.getEntityType())).append(';')
                        .append(a.getEntityId() != null ? a.getEntityId() : "").append(';')
                        .append(csv(a.getOldValue())).append(';')
                        .append(csv(a.getNewValue())).append(';')
                        .append(csv(a.getDetails())).append('\n');
            }
            downloadCsv("audit.csv", sb.toString().getBytes(StandardCharsets.UTF_8));
            if (total > EXPORT_LIMIT) {
                Notification.show("Выгружены последние " + EXPORT_LIMIT + " из " + total
                                + " записей — сузьте период для полной выгрузки",
                        6000, Notification.Position.BOTTOM_END);
            }
        } catch (Exception ex) {
            Notification.show("Ошибка экспорта: " + ex.getMessage(),
                    5000, Notification.Position.MIDDLE);
        }
    }

    /** Экранирование CSV: кавычки удваиваются, поле берётся в кавычки при ; " или переводе строки. */
    private static String csv(String v) {
        if (v == null || v.isEmpty()) {
            return "";
        }
        boolean quote = v.indexOf(';') >= 0 || v.indexOf('"') >= 0
                || v.indexOf('\n') >= 0 || v.indexOf('\r') >= 0;
        String escaped = v.replace("\"", "\"\"");
        return quote ? "\"" + escaped + "\"" : escaped;
    }

    /** Blob на клиенте: без StreamResource/Anchor (deprecated) и без 403 на выдаче. */
    private void downloadCsv(String filename, byte[] bytes) {
        String base64 = Base64.getEncoder().encodeToString(bytes);
        getUI().ifPresent(ui -> ui.getPage().executeJs(
                "const bin = atob($0);"
                        + "const buf = new Uint8Array(bin.length);"
                        + "for (let i = 0; i < bin.length; i++) { buf[i] = bin.charCodeAt(i); }"
                        + "const blob = new Blob([buf], { type: 'text/csv;charset=utf-8' });"
                        + "const url = URL.createObjectURL(blob);"
                        + "const a = document.createElement('a');"
                        + "a.href = url; a.download = $1; a.style.display = 'none';"
                        + "document.body.appendChild(a); a.click();"
                        + "setTimeout(() => { URL.revokeObjectURL(url); a.remove(); }, 1000);",
                base64, filename));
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
                    entityType(), entityIdFilter, action(), actor(), fromTs(), toTs()));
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