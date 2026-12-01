package com.opcproxy.ui.views;
import com.opcproxy.persistence.entity.OpcDaConnection;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.ui.dto.HierarchyNodeDto;
import com.opcproxy.ui.services.ConnectionService;
import com.opcproxy.ui.services.HierarchyService;
import com.opcproxy.ui.services.TagService;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.confirmdialog.ConfirmDialog;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.TextField;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
/**
 * Мини-ТЗ п.4.2.2: массовый поиск и перемещение тегов по структуре завода.
 *
 * <p>Три фазы:
 * <ol>
 *   <li>Фильтры (сервер / исходная папка / шаблон имени) + таблица с мультивыбором;</li>
 *   <li>«Задать» — заполняет колонку «Новая папка» (предпросмотр, БД не меняется);</li>
 *   <li>«ОК» — диалог подтверждения, затем атомарная запись одной транзакцией.</li>
 * </ol>
 *
 * <p>Частичный перенос запрещён: если между предпросмотром и записью кто-то
 * удалил тег или целевую папку, операция откатывается целиком.
 */
public class BulkMoveDialog extends Dialog {
    private record Row(Tag tag, String currentPath, String newPath) {}
    private final TagService tagService;
    private final HierarchyService hierarchyService;
    private final ConnectionService connectionService;
    private final Runnable onDone;
    private final ComboBox<OpcDaConnection> serverFilter = new ComboBox<>("Сервер");
    private final ComboBox<HierarchyNodeDto> sourceFilter = new ComboBox<>("Исходная папка");
    private final TextField namePattern = new TextField("Шаблон имени");
    private final ComboBox<HierarchyNodeDto> targetBox = new ComboBox<>("Целевая папка");
    private final Grid<Row> grid = new Grid<>();
    private final Span summary = new Span();
    private final Button assignBtn = new Button("Задать", VaadinIcon.ANGLE_RIGHT.create());
    private final Button okBtn = new Button("ОК", VaadinIcon.CHECK.create());
    private final Button cancelBtn = new Button("Отмена", VaadinIcon.CLOSE.create());
    private final List<HierarchyNodeDto> allNodes;
    private final Map<Long, String> pathCache = new LinkedHashMap<>();
    /** Текущий предпросмотр: tagId → новый nodeId (null = отвязка). */
    private final Map<Long, Long> pending = new LinkedHashMap<>();
    public BulkMoveDialog(TagService tagService, HierarchyService hierarchyService,
                          ConnectionService connectionService, Runnable onDone) {
        this.tagService = tagService;
        this.hierarchyService = hierarchyService;
        this.connectionService = connectionService;
        this.onDone = onDone;
        this.allNodes = hierarchyService.findAllDtos();
        for (HierarchyNodeDto d : allNodes) pathCache.put(d.id(), d.path());
        setHeaderTitle("Массовое перемещение тегов");
        setWidth("980px");
        setHeight("680px");
        setCloseOnOutsideClick(false);
        buildFilters();
        buildGrid();
        buildTarget();
        buildButtons();
        VerticalLayout content = new VerticalLayout(filtersRow(), grid, targetRow(), summary);
        content.setPadding(false);
        content.setSpacing(true);
        content.setSizeFull();
        content.expand(grid);
        add(content);
        refreshSummary();
    }
    // ------------------------------------------------------------------
    private void buildFilters() {
        serverFilter.setItems(connectionService.findAll());
        serverFilter.setItemLabelGenerator(OpcDaConnection::getName);
        serverFilter.setPlaceholder("Все серверы");
        serverFilter.setClearButtonVisible(true);
        serverFilter.setWidth("200px");
        List<HierarchyNodeDto> withAll = new ArrayList<>();
        withAll.add(new HierarchyNodeDto(-1L, null, "Любая", "", null, null, 0, "", ""));
        withAll.addAll(allNodes);
        sourceFilter.setItems(withAll);
        sourceFilter.setItemLabelGenerator(d -> d.id() != null && d.id() == -1L ? "Любая" : d.path());
        sourceFilter.setValue(withAll.get(0));
        sourceFilter.setWidth("260px");
        namePattern.setPlaceholder("* — любая подстрока, ? — один символ");
        namePattern.setClearButtonVisible(true);
        namePattern.setWidth("260px");
        Button apply = new Button("Найти", VaadinIcon.SEARCH.create(), e -> reloadGrid());
        apply.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
    }
    private HorizontalLayout filtersRow() {
        HorizontalLayout h = new HorizontalLayout(serverFilter, sourceFilter, namePattern, applyBtn());
        h.setWidthFull();
        h.setPadding(false);
        h.setAlignItems(FlexComponent.Alignment.END);
        h.setSpacing(true);
        return h;
    }
    private Button applyBtn() {
        Button b = new Button("Найти", VaadinIcon.SEARCH.create(), e -> reloadGrid());
        b.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        return b;
    }
    private void buildGrid() {
        grid.setSizeFull();
        grid.setSelectionMode(Grid.SelectionMode.MULTI);
        grid.addColumn(r -> r.tag().getName()).setHeader("Тег").setFlexGrow(2).setSortable(true);
        grid.addColumn(r -> r.tag().getConnection() != null ? r.tag().getConnection().getName() : "—")
                .setHeader("Сервер").setFlexGrow(1);
        grid.addColumn(Row::currentPath).setHeader("Текущая папка").setFlexGrow(2);
        grid.addColumn(this::newPathCell).setHeader("Новая папка").setFlexGrow(2);
        grid.addColumn(this::statusCell).setHeader("Статус").setWidth("110px");
    }
    private String newPathCell(Row r) {
        String s = pending.get(r.tag().getId()) == null
                ? null : pathOf(pending.get(r.tag().getId()));
        return s == null ? "—" : s;
    }
    private Span statusCell(Row r) {
        Span s = new Span();
        Long target = pending.get(r.tag().getId());
        if (target == null) {
            s.setText("—");
            s.getStyle().set("color", "var(--lumo-tertiary-text-color)");
        } else if (java.util.Objects.equals(currentNodeId(r.tag()), target)) {
            s.setText("без изменений");
            s.getStyle().set("color", "var(--lumo-secondary-text-color)");
        } else {
            s.setText("будет перемещён");
            s.getStyle().set("color", "var(--lumo-primary-color)").set("font-weight", "600");
        }
        return s;
    }
    private Long currentNodeId(Tag t) {
        return t.getHierarchyNode() != null ? t.getHierarchyNode().getId() : null;
    }
    private String pathOf(Long nodeId) {
        if (nodeId == null) return "Непривязанные (unsigned)";
        String p = pathCache.get(nodeId);
        return p != null ? p : ("Объект #" + nodeId);
    }
    private void buildTarget() {
        List<HierarchyNodeDto> withUnassigned = new ArrayList<>();
        withUnassigned.add(new HierarchyNodeDto(-1L, null, "Непривязанные (unsigned)",
                "unsigned", null, null, 0, "Непривязанные (unsigned)", "unsigned"));
        withUnassigned.addAll(allNodes);
        targetBox.setItems(withUnassigned);
        targetBox.setItemLabelGenerator(d -> d.id() != null && d.id() == -1L
                ? "Непривязанные (unsigned)" : d.path());
        targetBox.setWidthFull();
    }
    private HorizontalLayout targetRow() {
        assignBtn.addThemeVariants(ButtonVariant.LUMO_CONTRAST);
        assignBtn.addClickListener(e -> assignTargetToSelected());
        HorizontalLayout h = new HorizontalLayout(targetBox, assignBtn);
        h.setWidthFull();
        h.setAlignItems(FlexComponent.Alignment.END);
        h.setSpacing(true);
        h.expand(targetBox);
        return h;
    }
    private void buildButtons() {
        okBtn.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        okBtn.addClickListener(e -> confirmApply());
        cancelBtn.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        cancelBtn.addClickListener(e -> {
            if (!pending.isEmpty()) confirmDiscard();
            else close();
        });
        HorizontalLayout footer = new HorizontalLayout(cancelBtn, new Span(), okBtn);
        footer.setWidthFull();
        footer.setJustifyContentMode(FlexComponent.JustifyContentMode.BETWEEN);
        footer.setAlignItems(FlexComponent.Alignment.CENTER);
        footer.expand(new Span());
        getFooter().add(footer);
    }
    // ------------------------------------------------------------------
// Загрузка и фильтры
// ------------------------------------------------------------------
    private void reloadGrid() {
        List<Tag> all = tagService.findAll();
        OpcDaConnection srv = serverFilter.getValue();
        HierarchyNodeDto src = sourceFilter.getValue();
        boolean anySource = src == null || src.id() == null || src.id() == -1L;
        Set<Long> sourceSubtree = anySource ? null : subtreeIds(src.id());
        Pattern nameRx = compilePattern(namePattern.getValue());
        List<Row> rows = new ArrayList<>();
        for (Tag t : all) {
            if (srv != null && (t.getConnection() == null
                    || !srv.getId().equals(t.getConnection().getId()))) continue;
            if (!anySource) {
                Long cur = currentNodeId(t);
                if (cur == null || !sourceSubtree.contains(cur)) continue;
            }
            if (nameRx != null && !nameRx.matcher(t.getName() == null ? "" : t.getName()).matches()) continue;
            rows.add(new Row(t, pathOf(currentNodeId(t)), null));
        }
        grid.setItems(rows);
        pending.clear();
        refreshSummary();
    }
    private Set<Long> subtreeIds(Long rootId) {
        Set<Long> out = new LinkedHashSet<>();
        out.add(rootId);
        boolean grew = true;
        int guard = 0;
        while (grew && guard++ < 32) {
            grew = false;
            for (HierarchyNodeDto d : allNodes) {
                if (d.parentId() != null && out.contains(d.parentId()) && out.add(d.id())) grew = true;
            }
        }
        return out;
    }
    private Pattern compilePattern(String raw) {
        if (raw == null || raw.isBlank()) return null;
        StringBuilder rx = new StringBuilder("(?i)");
        for (char c : raw.toCharArray()) {
            if (c == '*') rx.append(".*");
            else if (c == '?') rx.append(".");
            else if ("\\^$.|+()[]{}".indexOf(c) >= 0) rx.append('\\').append(c);
            else rx.append(c);
        }
        return Pattern.compile(rx.toString());
    }
    // ------------------------------------------------------------------
// Предпросмотр
// ------------------------------------------------------------------
    private void assignTargetToSelected() {
        HierarchyNodeDto target = targetBox.getValue();
        if (target == null) {
            Notification.show("Выберите целевую папку", 2000, Notification.Position.MIDDLE);
            return;
        }
        Set<Row> sel = grid.getSelectedItems();
        if (sel.isEmpty()) {
            Notification.show("Отметьте теги в таблице", 2000, Notification.Position.MIDDLE);
            return;
        }
        Long targetId = target.id() != null && target.id() == -1L ? null : target.id();
        int added = 0;
        for (Row r : sel) {
            Long prev = pending.put(r.tag().getId(), targetId);
            if (prev == null || !java.util.Objects.equals(prev, targetId)) added++;
        }
        grid.getDataProvider().refreshAll();
        refreshSummary();
        Notification.show("Подготовлено: " + pending.size()
                        + (added > 0 ? " (новых " + added + ")" : ""),
                2000, Notification.Position.BOTTOM_END);
    }
    private void refreshSummary() {
        int prepared = pending.size();
        int withMqtt = countMqttAffected();
        summary.setText("Подготовлено: " + prepared
                + " · с изменением MQTT-маршрута: " + withMqtt
                + " · для применения нажмите «ОК»");
        okBtn.setEnabled(prepared > 0);
    }
    /** Сколько из подготовленных тегов реально изменят MQTT (autoGenerated + override пуст). */
    private int countMqttAffected() {
        int n = 0;
        for (Map.Entry<Long, Long> e : pending.entrySet()) {
            Tag t = tagService.findById(e.getKey()).orElse(null);
            if (t == null) continue;
            boolean hasOverride = t.getMqttTopicOverride() != null && !t.getMqttTopicOverride().isBlank();
            boolean auto = Boolean.TRUE.equals(t.getMqttTopicAutoGenerated());
            if (!hasOverride && auto && e.getValue() != null) n++;
        }
        return n;
    }
    // ------------------------------------------------------------------
// Подтверждение и применение
// ------------------------------------------------------------------
    private void confirmApply() {
        if (pending.isEmpty()) return;
        int total = pending.size();
        int mqtt = countMqttAffected();
        ConfirmDialog c = new ConfirmDialog();
        c.setHeader("Подтверждение массового перемещения");
        StringBuilder text = new StringBuilder();
        text.append("Будет изменена привязка <b>").append(total).append("</b> тегов.");
        if (mqtt > 0) {
            text.append("<br>Из них у <b>").append(mqtt)
                    .append("</b> будет пересчитан MQTT-топик по новой иерархии. ")
                    .append("Теги с ручным override не меняются.");
        }
        text.append("<br><br>Операция выполняется одной транзакцией. "
                + "В аудит будет записана одна операция с общим correlationId.");
        c.setText(text.toString());
        c.setConfirmText("Сохранить");
        c.setRejectText("Не сохранять");
        c.setCancelText("Отмена");
        c.setCancelable(true);
        c.setRejectable(true);
        c.addConfirmListener(ev -> doApply());
        c.addRejectListener(ev -> {
            pending.clear();
            grid.getDataProvider().refreshAll();
            refreshSummary();
            Notification.show("Изменения отброшены", 2000, Notification.Position.BOTTOM_END);
        });
        c.open();
    }
    private void confirmDiscard() {
        ConfirmDialog c = new ConfirmDialog();
        c.setHeader("Есть неподтверждённые изменения");
        c.setText("Подготовлено перемещений: " + pending.size() + ". Отбросить?");
        c.setConfirmText("Отбросить");
        c.setCancelText("Вернуться");
        c.setCancelable(true);
        c.addConfirmListener(ev -> { pending.clear(); close(); });
        c.open();
    }
    private void doApply() {
// Группируем по целевому узлу: один bulkMoveTags на группу — один correlationId
        Map<Long, List<Long>> byTarget = new LinkedHashMap<>();
        for (Map.Entry<Long, Long> e : pending.entrySet()) {
            byTarget.computeIfAbsent(e.getValue() == null ? -1L : e.getValue(),
                    k -> new ArrayList<>()).add(e.getKey());
        }
        int moved = 0, mqtt = 0, skipped = 0;
        List<String> problems = new ArrayList<>();
        try {
            for (Map.Entry<Long, List<Long>> g : byTarget.entrySet()) {
                Long target = g.getKey() == -1L ? null : g.getKey();
                TagService.BulkMoveResult r = tagService.bulkMoveTags(g.getValue(), target);
                moved += r.moved();
                mqtt += r.mqttUpdated();
                skipped += r.skipped();
                problems.addAll(r.skippedDetails());
            }
            Notification.show("Перемещено: " + moved
                            + (mqtt > 0 ? " · MQTT: " + mqtt : "")
                            + (skipped > 0 ? " · пропущено: " + skipped : ""),
                    4000, Notification.Position.BOTTOM_END);
            if (!problems.isEmpty()) {
                logSkipped(problems);
            }
            pending.clear();
            close();
            if (onDone != null) onDone.run();
        } catch (Exception ex) {
            Notification.show("Ошибка перемещения: " + ex.getMessage()
                            + " — изменения не сохранены (откат транзакции)",
                    6000, Notification.Position.MIDDLE);
        }
    }
    private void logSkipped(List<String> problems) {
        for (String p : problems) {
            org.slf4j.LoggerFactory.getLogger(BulkMoveDialog.class)
                    .info("Bulk move skipped: {}", p);
        }
    }
}