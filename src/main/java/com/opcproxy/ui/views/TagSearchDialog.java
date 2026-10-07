package com.opcproxy.ui.views;

import com.opcproxy.opcda.BrowseNodeDto;
import com.opcproxy.opcda.OpcDaClient;
import com.opcproxy.opcda.OpcDaConnectionManager;
import com.opcproxy.opcda.async.OpcDaExecutorService;
import com.opcproxy.persistence.entity.OpcDaConnection;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.enums.DataType;
import com.opcproxy.persistence.enums.SourceType;
import com.opcproxy.ui.services.ConnectionService;
import com.opcproxy.ui.services.TagService;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.data.value.ValueChangeMode;
import lombok.extern.slf4j.Slf4j;

import java.util.*;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Поиск тегов по браузингу серверов (ТЗ 4.2 §4.7, И-07: БЕЗ DataType-фильтра).
 * Фильтры: сервер (или «Все подключённые»), wildcard по имени/ItemID (* и ?).
 * MULTI-выбор -> «Добавить выбранные» (создание DA-тегов на сервере-источнике).
 * Browse — фоново (кеш 60 c), UI не блокируется (T-33).
 */
@Slf4j
public class TagSearchDialog extends Dialog {

    private final ConnectionService connectionService;
    private final OpcDaConnectionManager connectionManager;
    private final OpcDaExecutorService executor;
    private final TagService tagService;

    private final ComboBox<OpcDaConnection> serverBox = new ComboBox<>("Сервер");
    private final Checkbox allServers = new Checkbox("Все подключённые серверы");
    private final TextField patternField = new TextField("Шаблон (имя/ItemID)",
            "напр. Tank* или sensor_?");
    private final Grid<FoundTag> resultGrid = new Grid<>();
    private final Button findButton = new Button("Найти");
    private final Button addButton = new Button("Добавить выбранные");

    /** Найденный лист + сервер-источник (нужен при «Все серверы»). */
    public record FoundTag(OpcDaConnection server, BrowseNodeDto node) {}

    public TagSearchDialog(ConnectionService connectionService,
                           OpcDaConnectionManager connectionManager,
                           OpcDaExecutorService executor,
                           TagService tagService,
                           OpcDaConnection preselected,
                           Runnable onDone) {
        this.connectionService = connectionService;
        this.connectionManager = connectionManager;
        this.executor = executor;
        this.tagService = tagService;

        setHeaderTitle("Поиск тегов");
        setWidth("860px");
        setCloseOnOutsideClick(false);

        serverBox.setItems(connectionService.findAll());
        serverBox.setItemLabelGenerator(OpcDaConnection::getName);
        if (preselected != null) serverBox.setValue(preselected);
        serverBox.addValueChangeListener(e -> allServers.setValue(false));
        allServers.addValueChangeListener(e -> {
            if (Boolean.TRUE.equals(e.getValue())) serverBox.clear();
        });

        patternField.setClearButtonVisible(true);
        patternField.setValueChangeMode(ValueChangeMode.LAZY);

        resultGrid.setSizeFull();
        resultGrid.setHeight("380px");
        resultGrid.setSelectionMode(Grid.SelectionMode.MULTI);
        resultGrid.addColumn(f -> f.node().name()).setHeader("Имя").setResizable(true);
        resultGrid.addColumn(f -> f.node().itemId()).setHeader("ItemID").setResizable(true);
        resultGrid.addColumn(f -> f.server().getName()).setHeader("Сервер").setResizable(true);

        findButton.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        findButton.addClickListener(e -> findAsync());

        addButton.addThemeVariants(ButtonVariant.LUMO_SUCCESS);
        addButton.setEnabled(false);
        resultGrid.addSelectionListener(e ->
                addButton.setEnabled(!e.getAllSelectedItems().isEmpty()));
        addButton.addClickListener(e -> addSelected(onDone));

        HorizontalLayout filters = new HorizontalLayout(serverBox, allServers,
                patternField, findButton);
        filters.setAlignItems(com.vaadin.flow.component.orderedlayout.FlexComponent.Alignment.END);

        Button closeButton = new Button("Закрыть", e -> close());
        closeButton.addThemeVariants(ButtonVariant.LUMO_TERTIARY);

        VerticalLayout layout = new VerticalLayout(filters, resultGrid,
                new HorizontalLayout(new Span(""), closeButton, addButton));
        layout.setPadding(false);
        layout.expand(resultGrid);
        add(layout);
    }

    // ------------------------------------------------------------------

    /** Wildcard -> Predicate (кейс-независимо). Пустой шаблон = всё. */
    private Predicate<FoundTag> matcher() {
        String raw = patternField.getValue();
        if (raw == null || raw.isBlank()) return f -> true;
        String regex = Pattern.quote(raw.trim())
                .replace("*", "\\E.*\\Q")
                .replace("?", "\\E.\\Q");
        Pattern p = Pattern.compile(regex, Pattern.CASE_INSENSITIVE);
        return f -> p.matcher(f.node().name()).matches()
                || p.matcher(f.node().itemId() != null ? f.node().itemId() : "").matches();
    }

    private void findAsync() {
        findButton.setEnabled(false);
        resultGrid.setItems(List.of());
        addButton.setEnabled(false);

        List<OpcDaConnection> targets;
        if (Boolean.TRUE.equals(allServers.getValue())) {
            // только реально подключённые — browse недоступен для мёртвых
            targets = connectionManager.getAllClients().values().stream()
                    .map(OpcDaClient::getConnectionConfig)
                    .collect(Collectors.toList());
            if (targets.isEmpty()) {
                findButton.setEnabled(true);
                Notification.show("Нет подключённых серверов", 3000, Notification.Position.MIDDLE);
                return;
            }
        } else {
            OpcDaConnection one = serverBox.getValue();
            if (one == null) {
                findButton.setEnabled(true);
                Notification.show("Выберите сервер или включите «Все»", 2500,
                        Notification.Position.MIDDLE);
                return;
            }
            targets = List.of(one);
        }

        Predicate<FoundTag> filter = matcher();
        long key = Objects.requireNonNullElse(targets.get(0).getId(), -999L);

        executor.submitBackground(key, "tag-search", () -> {
            List<FoundTag> found = new ArrayList<>();
            for (OpcDaConnection c : targets) {
                try {
                    collectLeaves(connectionManager.browse(c.getId()), c, found);
                } catch (Exception e) {
                    log.debug("browse failed for '{}' in search: {}", c.getName(), e.getMessage());
                }
            }
            return found.stream().filter(filter).sorted(
                    Comparator.comparing(f -> f.node().name(), String.CASE_INSENSITIVE_ORDER)
            ).toList();
        }).whenComplete((result, ex) -> getUI().ifPresent(ui -> ui.access(() -> {
            findButton.setEnabled(true);
            if (ex != null) {
                Notification.show("Ошибка поиска: " + ex.getMessage(), 5000,
                        Notification.Position.MIDDLE);
                return;
            }
            resultGrid.setItems(result);
            Notification.show("Найдено: " + result.size(), 2500, Notification.Position.BOTTOM_END);
        })));
    }

    private void collectLeaves(List<BrowseNodeDto> nodes, OpcDaConnection server,
                               List<FoundTag> out) {
        for (BrowseNodeDto n : nodes) {
            if (!n.isBranch() && n.itemId() != null) out.add(new FoundTag(server, n));
            if (n.children() != null) collectLeaves(n.children(), server, out);
        }
    }

    private void addSelected(Runnable onDone) {
        List<FoundTag> selected = new ArrayList<>(resultGrid.getSelectedItems());
        if (selected.isEmpty()) return;
        addButton.setEnabled(false);

        Set<String> used = tagService.findAll().stream()
                .map(Tag::getName).collect(Collectors.toSet());

        List<Tag> tags = selected.stream().map(f -> {
            String base = lastSegment(f.node().itemId());
            String name = base;
            int i = 1;
            while (!used.add(name)) name = base + "_" + i++;
            Tag t = new Tag();
            t.setName(name);
            t.setSourceType(SourceType.DA);
            t.setConnection(f.server());          // сервер-источник (важно при «Все»)
            t.setSourceItemId(f.node().itemId());
            t.setDataType(DataType.STRING);
            t.setPublishMqtt(false);
            t.setEnabled(true);
            t.setDescription("Найден поиском на " + f.server().getName());
            return t;
        }).toList();

        // saveAll синхронно: чистые JPA-вставки (<100 мс на десятки строк), транзакция одна
        try {
            tagService.saveAll(tags);
            Notification.show("Добавлено тегов: " + tags.size(), 3000,
                    Notification.Position.BOTTOM_END);
            onDone.run();
            close();
        } catch (Exception e) {
            addButton.setEnabled(true);
            Notification.show("Ошибка добавления: " + e.getMessage(), 5000,
                    Notification.Position.MIDDLE);
        }
    }

    private String lastSegment(String itemId) {
        String[] parts = itemId.split("[\\\\/]");
        String base = parts[parts.length - 1].trim();
        return base.isBlank() ? itemId : base;
    }
}