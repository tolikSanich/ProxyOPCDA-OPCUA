package com.opcproxy.ui.views;

import com.opcproxy.opcda.BrowseNodeDto;
import com.opcproxy.opcda.OpcDaClient;
import com.opcproxy.opcda.OpcDaConnectionManager;
import com.opcproxy.opcda.async.OpcDaExecutorService;
import com.opcproxy.persistence.entity.OpcDaConnection;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.enums.DataType;
import com.opcproxy.persistence.enums.SourceType;
import com.opcproxy.ui.dto.HierarchyNodeDto;
import com.opcproxy.ui.services.ConnectionService;
import com.opcproxy.ui.services.HierarchyService;
import com.opcproxy.ui.services.TagService;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.data.value.ValueChangeMode;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Поиск тегов (ТЗ 4.2 §4.7) + фильтр по структуре завода (мини-ТЗ).
 *
 * <p>Два режима:
 * <ul>
 *   <li><b>Зарегистрированные теги</b> (по умолчанию): поиск по БД с фильтрами
 *       сервер / структура завода (объект + потомки / «Непривязанные») / шаблон.
 *       «Показать в таблице» передаёт id выбранных тегов в MasterDetail —
 *       детайл-таблица показывает ровно их (обход остальных фильтров);</li>
 *   <li><b>Browse DA</b> (галочка снята): прежний поиск по пространству имён
 *       серверов с кнопкой «Добавить выбранные». После добавления новые теги
 *       тоже передаются в детайл-таблицу — раньше они прятались за фильтром
 *       выбранного сервера.</li>
 * </ul>
 */
@Slf4j
public class TagSearchDialog extends Dialog {

    private static final long UNASSIGNED_ID = -1L;

    /** Строка результата: tag != null в режиме зарегистрированных. */
    private record Row(Tag tag, OpcDaConnection server, String name, String itemId, String path) {}

    private final ConnectionService connectionService;
    private final OpcDaConnectionManager connectionManager;
    private final OpcDaExecutorService executor;
    private final TagService tagService;
    private final HierarchyService hierarchyService;
    private final Runnable onDone;
    private final Consumer<List<Long>> onShowInTable;

    private final ComboBox<OpcDaConnection> serverBox = new ComboBox<>("Сервер");
    private final Checkbox allServers = new Checkbox("Все подключённые серверы");
    private final Checkbox registeredMode = new Checkbox("Зарегистрированные теги");
    private final ComboBox<HierarchyNodeDto> plantBox = new ComboBox<>("Структура завода");
    private final TextField patternField = new TextField("Шаблон (имя/ItemID)",
            "напр. Tank* или sensor_?");
    private final Grid<Row> resultGrid = new Grid<>();
    private final Button findButton = new Button("Найти");
    private final Button addButton = new Button("Добавить выбранные");
    private final Button showButton = new Button("Показать в таблице");

    private List<HierarchyNodeDto> plantNodes = List.of();

    public TagSearchDialog(ConnectionService connectionService,
                           OpcDaConnectionManager connectionManager,
                           OpcDaExecutorService executor,
                           TagService tagService,
                           HierarchyService hierarchyService,
                           OpcDaConnection preselected,
                           Runnable onDone,
                           Consumer<List<Long>> onShowInTable) {
        this.connectionService = connectionService;
        this.connectionManager = connectionManager;
        this.executor = executor;
        this.tagService = tagService;
        this.hierarchyService = hierarchyService;
        this.onDone = onDone;
        this.onShowInTable = onShowInTable;

        setHeaderTitle("Поиск тегов");
        setWidth("960px");
        setCloseOnOutsideClick(false);

        serverBox.setItems(connectionService.findAll());
        serverBox.setItemLabelGenerator(OpcDaConnection::getName);
        serverBox.setClearButtonVisible(true);
        if (preselected != null) serverBox.setValue(preselected);
        serverBox.addValueChangeListener(e -> {
            allServers.setValue(false);
            if (Boolean.TRUE.equals(registeredMode.getValue())) find();
        });
        allServers.addValueChangeListener(e -> {
            if (Boolean.TRUE.equals(e.getValue())) serverBox.clear();
        });

        // Фильтр по структуре завода: «Непривязанные» + все объекты (полный путь)
        plantNodes = hierarchyService.findAllDtos();
        List<HierarchyNodeDto> plantItems = new ArrayList<>();
        plantItems.add(new HierarchyNodeDto(UNASSIGNED_ID, null, "Непривязанные (unsigned)",
                "unsigned", "Теги без привязки к объекту", null, 999,
                "Непривязанные (unsigned)", "unsigned"));
        plantItems.addAll(plantNodes);
        plantBox.setItems(plantItems);
        plantBox.setItemLabelGenerator(d -> d.id() != null && d.id() == UNASSIGNED_ID
                ? "Непривязанные (unsigned)" : d.path());
        plantBox.setClearButtonVisible(true);
        plantBox.setWidth("260px");
        plantBox.setTooltipText("Объект и все вложенные; доступно для зарегистрированных тегов");
        plantBox.addValueChangeListener(e -> {
            if (Boolean.TRUE.equals(registeredMode.getValue())) find();
        });

        registeredMode.setValue(true);
        registeredMode.setTooltipText("Вкл — поиск по существующим тегам шлюза; "
                + "выкл — browse пространства имён DA-серверов (для добавления новых)");
        registeredMode.addValueChangeListener(e -> updateMode());

        patternField.setClearButtonVisible(true);
        patternField.setValueChangeMode(ValueChangeMode.LAZY);

        resultGrid.setSizeFull();
        resultGrid.setHeight("380px");
        resultGrid.setSelectionMode(Grid.SelectionMode.MULTI);
        resultGrid.addColumn(Row::name).setHeader("Имя").setFlexGrow(2).setResizable(true);
        resultGrid.addColumn(Row::itemId).setHeader("ItemID").setFlexGrow(2).setResizable(true);
        resultGrid.addColumn(r -> r.server() != null ? r.server().getName() : "—")
                .setHeader("Сервер").setFlexGrow(1).setResizable(true);
        resultGrid.addColumn(Row::path).setHeader("Структура").setFlexGrow(2).setResizable(true);
        resultGrid.addSelectionListener(e -> updateButtons());

        findButton.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        findButton.addClickListener(e -> find());

        showButton.addThemeVariants(ButtonVariant.LUMO_SUCCESS);
        showButton.setEnabled(false);
        showButton.setTooltipText("Показать выбранные теги в детайл-таблице Servers & Tags");
        showButton.addClickListener(e -> showSelectedInTable());

        addButton.addThemeVariants(ButtonVariant.LUMO_SUCCESS);
        addButton.setEnabled(false);
        addButton.addClickListener(e -> addSelected());

        HorizontalLayout filters = new HorizontalLayout(registeredMode, serverBox, allServers,
                plantBox, patternField, findButton);
        filters.setAlignItems(FlexComponent.Alignment.END);
        filters.setWidthFull();

        Button closeButton = new Button("Закрыть", e -> close());
        closeButton.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        HorizontalLayout actions = new HorizontalLayout(closeButton, new Span(), showButton, addButton);
        actions.setWidthFull();
        actions.setAlignItems(FlexComponent.Alignment.CENTER);

        VerticalLayout layout = new VerticalLayout(filters, resultGrid, actions);
        layout.setPadding(false);
        layout.expand(resultGrid);
        add(layout);
        updateMode();
    }

    // ------------------------------------------------------------------
    private void updateMode() {
        boolean reg = Boolean.TRUE.equals(registeredMode.getValue());
        plantBox.setEnabled(reg);
        allServers.setVisible(!reg);
        showButton.setVisible(reg);
        addButton.setVisible(!reg);
        resultGrid.setItems(List.of());
        updateButtons();
    }

    private void updateButtons() {
        boolean hasSelection = !resultGrid.getSelectedItems().isEmpty();
        boolean reg = Boolean.TRUE.equals(registeredMode.getValue());
        showButton.setEnabled(reg && hasSelection);
        addButton.setEnabled(!reg && hasSelection);
    }

    /** Wildcard (* и ?) → Pattern, кейс-независимо; пустой шаблон = всё. */
    private Pattern compilePattern() {
        String raw = patternField.getValue();
        if (raw == null || raw.isBlank()) return null;
        String regex = Pattern.quote(raw.trim())
                .replace("*", "\\E.*\\Q")
                .replace("?", "\\E.\\Q");
        return Pattern.compile(regex, Pattern.CASE_INSENSITIVE);
    }

    private static boolean matches(Pattern p, String s) {
        return p == null || (s != null && p.matcher(s).matches());
    }

    private void find() {
        if (Boolean.TRUE.equals(registeredMode.getValue())) {
            findRegistered();
        } else {
            findBrowseAsync();
        }
    }

    // ------------------------------------------------------------------
    // Режим 1: зарегистрированные теги (БД) — сервер + структура + шаблон
    // ------------------------------------------------------------------
    private void findRegistered() {
        OpcDaConnection srv = serverBox.getValue();
        HierarchyNodeDto plant = plantBox.getValue();
        Set<Long> subtree = (plant == null || plant.id() == null || plant.id() == UNASSIGNED_ID)
                ? Set.of() : subtreeOf(plant.id());
        Pattern p = compilePattern();
        Map<Long, String> paths = new HashMap<>();
        for (HierarchyNodeDto d : plantNodes) paths.put(d.id(), d.path());

        List<Row> rows = new ArrayList<>();
        for (Tag t : tagService.findAll()) {
            if (srv != null && (t.getConnection() == null
                    || !srv.getId().equals(t.getConnection().getId()))) continue;
            Long nid = t.getHierarchyNode() != null ? t.getHierarchyNode().getId() : null;
            if (plant != null && plant.id() != null) {
                if (plant.id() == UNASSIGNED_ID) {
                    if (nid != null) continue;
                } else if (nid == null || !subtree.contains(nid)) {
                    continue;
                }
            }
            if (!matches(p, t.getName()) && !matches(p, t.getSourceItemId())) continue;
            String path = nid == null ? "Непривязанные (unsigned)"
                    : paths.getOrDefault(nid, "Объект #" + nid);
            rows.add(new Row(t, t.getConnection(), t.getName(), t.getSourceItemId(), path));
        }
        rows.sort(Comparator.comparing(Row::name, String.CASE_INSENSITIVE_ORDER));
        resultGrid.setItems(rows);
        updateButtons();
        Notification.show("Найдено: " + rows.size(), 2000, Notification.Position.BOTTOM_END);
    }

    /** Поддерево узла в памяти по parent-карте, с защитой от цикла. */
    private Set<Long> subtreeOf(Long rootId) {
        Set<Long> ids = new LinkedHashSet<>();
        ids.add(rootId);
        boolean grew = true;
        int guard = 0;
        while (grew && guard++ < 64) {
            grew = false;
            for (HierarchyNodeDto d : plantNodes) {
                if (d.parentId() != null && ids.contains(d.parentId()) && ids.add(d.id())) {
                    grew = true;
                }
            }
        }
        return ids;
    }

    /** «Показать в таблице»: детайл MasterDetail покажет ровно выбранные теги. */
    private void showSelectedInTable() {
        List<Long> ids = resultGrid.getSelectedItems().stream()
                .filter(r -> r.tag() != null && r.tag().getId() != null)
                .map(r -> r.tag().getId())
                .toList();
        if (ids.isEmpty()) {
            Notification.show("Выберите теги в таблице", 2000, Notification.Position.MIDDLE);
            return;
        }
        onShowInTable.accept(ids);
        close();
    }

    // ------------------------------------------------------------------
    // Режим 2: browse DA (добавление новых тегов) — как раньше
    // ------------------------------------------------------------------
    private void findBrowseAsync() {
        findButton.setEnabled(false);
        resultGrid.setItems(List.of());
        updateButtons();
        List<OpcDaConnection> targets;
        if (Boolean.TRUE.equals(allServers.getValue())) {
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
        Pattern p = compilePattern();
        long key = Objects.requireNonNullElse(targets.get(0).getId(), -999L);
        executor.submitBackground(key, "tag-search", () -> {
            List<Row> found = new ArrayList<>();
            for (OpcDaConnection c : targets) {
                try {
                    collectLeaves(connectionManager.browse(c.getId()), c, p, found);
                } catch (Exception e) {
                    log.debug("browse failed for '{}' in search: {}", c.getName(), e.getMessage());
                }
            }
            found.sort(Comparator.comparing(Row::name, String.CASE_INSENSITIVE_ORDER));
            return found;
        }).whenComplete((result, ex) -> getUI().ifPresent(ui -> ui.access(() -> {
            findButton.setEnabled(true);
            if (ex != null) {
                Notification.show("Ошибка поиска: " + ex.getMessage(), 5000,
                        Notification.Position.MIDDLE);
                return;
            }
            resultGrid.setItems(result);
            updateButtons();
            Notification.show("Найдено: " + result.size(), 2500, Notification.Position.BOTTOM_END);
        })));
    }

    private void collectLeaves(List<BrowseNodeDto> nodes, OpcDaConnection server,
                               Pattern p, List<Row> out) {
        for (BrowseNodeDto n : nodes) {
            if (!n.isBranch() && n.itemId() != null
                    && (matches(p, n.name()) || matches(p, n.itemId()))) {
                out.add(new Row(null, server, n.name(), n.itemId(), "—"));
            }
            if (n.children() != null) collectLeaves(n.children(), server, p, out);
        }
    }

    private void addSelected() {
        List<Row> selected = new ArrayList<>(resultGrid.getSelectedItems());
        if (selected.isEmpty()) return;
        addButton.setEnabled(false);
        Set<String> used = tagService.findAll().stream()
                .map(Tag::getName).collect(Collectors.toSet());
        List<Tag> tags = selected.stream().map(f -> {
            String base = lastSegment(f.itemId());
            String name = base;
            int i = 1;
            while (!used.add(name)) name = base + "_" + i++;
            Tag t = new Tag();
            t.setName(name);
            t.setSourceType(SourceType.DA);
            t.setConnection(f.server());
            t.setSourceItemId(f.itemId());
            t.setDataType(DataType.STRING);
            t.setPublishMqtt(false);
            t.setEnabled(true);
            t.setDescription("Найден поиском на " + f.server().getName());
            return t;
        }).toList();
        try {
            List<Tag> saved = tagService.saveAll(tags);
            Notification.show("Добавлено тегов: " + saved.size(), 3000,
                    Notification.Position.BOTTOM_END);
            onDone.run();
            // п.3: новые теги сразу видны в детайле, независимо от selectedServer
            onShowInTable.accept(saved.stream().map(Tag::getId).toList());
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