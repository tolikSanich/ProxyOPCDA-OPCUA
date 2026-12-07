package com.opcproxy.ui.views;

import com.opcproxy.opcda.aropc.ArOpcImportService;
import com.opcproxy.opcda.aropc.ArOpcImportService.Preview;
import com.opcproxy.opcda.aropc.ArOpcImportService.Row;
import com.opcproxy.opcda.aropc.ArOpcImportService.ServerInfo;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.grid.GridVariant;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.splitlayout.SplitLayout;
import com.vaadin.flow.component.textfield.TextArea;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.component.upload.Upload;
import com.vaadin.flow.data.value.ValueChangeMode;
import com.vaadin.flow.server.streams.UploadHandler;

import java.io.ByteArrayInputStream;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Импорт конфигурации arOPC.
 *
 * <p>п.10.1: окно перетаскивается и меняет размер (setDraggable/setResizable),
 * содержимое тянется вместе с ним — грид предпросмотра забирает всё свободное
 * место, предупреждения сидят в нижнем отсеке сплиттера.
 * <p>п.10.2: компактные метрики Lumo; Upload — одна маленькая кнопка без
 * drop-зоны и без списка файлов.
 * <p>п.10.3: слева список серверов с чекбоксами; импортируются только
 * отмеченные серверы и их теги.
 * <p>п.10.4: быстрый поиск по имени/хосту/ProgID сервера + «Все»/«Снять»;
 * выделение сохраняется при фильтрации.
 */
public class ArOpcImportDialog extends Dialog {

    private final transient ArOpcImportService service;
    private final Runnable onDone;

    private final Upload upload = new Upload();
    private final Span fileName = new Span("файл не загружен");
    private final Span counters = new Span();
    private final Checkbox updateExisting = new Checkbox("Обновлять существующие");
    private final TextField search = new TextField();
    private final Grid<ServerInfo> serverGrid = new Grid<>();
    private final Grid<Row> rowGrid = new Grid<>();
    private final TextArea warnings = new TextArea();
    private final Button applyBtn = new Button("Импортировать");

    private byte[] content;
    private Preview preview;
    private List<ServerInfo> allServers = List.of();
    private List<ServerInfo> visibleServers = List.of();
    private final Set<String> selected = new LinkedHashSet<>();
    private boolean syncing;

    public ArOpcImportDialog(ArOpcImportService service) {
        this(service, null);
    }

    public ArOpcImportDialog(ArOpcImportService service, Runnable onDone) {
        this.service = service;
        this.onDone = onDone;

        setHeaderTitle("Импорт конфигурации arOPC");
        setWidth("1060px");
        setHeight("720px");
        setResizable(true);
        setDraggable(true);
        setCloseOnOutsideClick(false);
        getElement().getStyle().set("min-width", "640px").set("min-height", "440px");
        compact(this);

        // корневой layout диалога должен тянуть тело
        VerticalLayout root = new VerticalLayout(buildTopBar(), buildBody());
        root.setPadding(false);
        root.setSpacing(false);
        root.setSizeFull();
        root.expand(root.getComponentAt(1));
        add(root);
        getFooter().add(buildFooter());
        refreshRows();
    }

    // ==================================================================
    // Компоновка
    // ==================================================================
    private HorizontalLayout buildTopBar() {
        upload.setAcceptedFileExtensions(".xml");
        upload.setMaxFiles(1);
        upload.setDropAllowed(false);
        Button upBtn = new Button("XML…", VaadinIcon.UPLOAD.create());
        upBtn.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        upBtn.setTooltipText("Загрузить конфигурацию arOPC (.xml)");
        upload.setUploadButton(upBtn);
        upload.setUploadHandler((UploadHandler) ctx -> {
            try {
                byte[] bytes = ctx.getInputStream().readAllBytes();
                Preview p = service.preview(new ByteArrayInputStream(bytes));
                String fn = ctx.getFileName();
                getUI().ifPresent(ui -> ui.access(() -> {
                    content = bytes;
                    preview = p;
                    fileName.setText(fn);
                    upload.clearFileList();
                    allServers = p.servers();
                    selected.clear();
                    allServers.forEach(s -> selected.add(s.name()));
                    search.clear();
                    warnings.setValue(String.join("\n", p.warnings()));
                    refreshServerGrid();
                }));
            } catch (Exception ex) {
                getUI().ifPresent(ui -> ui.access(() -> {
                    content = null;
                    preview = null;
                    allServers = List.of();
                    selected.clear();
                    fileName.setText("ошибка разбора");
                    upload.clearFileList();
                    warnings.setValue("");
                    refreshServerGrid();
                    Notification.show("Не удалось разобрать файл arOPC: " + ex.getMessage(),
                            5000, Notification.Position.MIDDLE);
                }));
            }
        });
        upload.getStyle().set("padding", "0").set("margin", "0");

        fileName.getStyle().set("font-size", "12px")
                .set("color", "var(--lumo-secondary-text-color)")
                .set("white-space", "nowrap");
        counters.getStyle().set("font-size", "12px").set("font-weight", "600")
                .set("font-variant-numeric", "tabular-nums");
        updateExisting.getStyle().set("font-size", "12px");
        updateExisting.setTooltipText("Менять тип/ItemID/подключение у существующих тегов; "
                + "описание, привязка и включённость сохраняются");

        Span spacer = new Span();
        spacer.getStyle().set("flex", "1 1 auto");
        HorizontalLayout bar = new HorizontalLayout(upload, fileName, spacer, counters, updateExisting);
        bar.setWidthFull();
        bar.setPadding(false);
        bar.setSpacing(true);
        bar.setAlignItems(FlexComponent.Alignment.CENTER);
        bar.getStyle().set("gap", "8px").set("padding", "2px 0 6px");
        return bar;
    }

    private SplitLayout buildBody() {
        // ---- левая панель: серверы ----
        search.setPlaceholder("Поиск: имя / хост / ProgID…");
        search.setPrefixComponent(VaadinIcon.SEARCH.create());
        search.setClearButtonVisible(true);
        search.setValueChangeMode(ValueChangeMode.LAZY);
        search.setValueChangeTimeout(150);
        search.setWidthFull();
        search.getStyle().set("--lumo-font-size-s", "12px");
        search.addValueChangeListener(e -> refreshServerGrid());

        Button all = new Button("Все", e -> {
            allServers.forEach(s -> selected.add(s.name()));
            refreshServerGrid();
        });
        Button none = new Button("Снять", e -> {
            selected.clear();
            refreshServerGrid();
        });
        all.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        none.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        HorizontalLayout searchRow = new HorizontalLayout(search, all, none);
        searchRow.setWidthFull();
        searchRow.setPadding(false);
        searchRow.setSpacing(false);
        searchRow.setAlignItems(FlexComponent.Alignment.CENTER);
        searchRow.expand(search);

        serverGrid.setSelectionMode(Grid.SelectionMode.MULTI);
        serverGrid.addThemeVariants(GridVariant.LUMO_COMPACT, GridVariant.LUMO_NO_BORDER);
        serverGrid.setSizeFull();
        serverGrid.addColumn(ServerInfo::name).setHeader("Сервер")
                .setFlexGrow(1).setResizable(true)
                .setTooltipGenerator(s -> s.host() + " · " + s.progId());
        serverGrid.addColumn(ServerInfo::tags).setHeader("Тегов")
                .setWidth("70px").setFlexGrow(0).setResizable(true);
        serverGrid.addSelectionListener(e -> {
            if (syncing) {
                return;
            }
            // выделение вне видимого фильтра не трогаем
            for (ServerInfo s : visibleServers) {
                selected.remove(s.name());
            }
            for (ServerInfo s : serverGrid.getSelectedItems()) {
                selected.add(s.name());
            }
            refreshRows();
        });

        VerticalLayout left = new VerticalLayout(searchRow, serverGrid);
        left.setPadding(false);
        left.setSpacing(false);
        left.setSizeFull();
        left.expand(serverGrid);

        // ---- правая часть: предпросмотр + предупреждения ----
        rowGrid.addThemeVariants(GridVariant.LUMO_COMPACT, GridVariant.LUMO_ROW_STRIPES);
        rowGrid.setSizeFull();
        rowGrid.addColumn(Row::kind).setHeader("Тип").setWidth("110px").setFlexGrow(0).setResizable(true);
        rowGrid.addColumn(Row::server).setHeader("Сервер").setWidth("160px").setFlexGrow(0).setResizable(true);
        rowGrid.addColumn(Row::name).setHeader("Имя").setFlexGrow(2).setResizable(true);
        rowGrid.addColumn(Row::detail).setHeader("Детали").setFlexGrow(2).setResizable(true);
        rowGrid.addColumn(Row::action).setHeader("Действие").setWidth("130px").setFlexGrow(0).setResizable(true);
        rowGrid.setEmptyStateText("Загрузите XML и отметьте серверы слева");

        warnings.setLabel("Предупреждения");
        warnings.setReadOnly(true);
        warnings.setWidthFull();
        warnings.setHeightFull();
        warnings.getStyle().set("--lumo-font-size-s", "11px")
                .set("font-family", "var(--lumo-font-family-monospace, monospace)");

        SplitLayout right = new SplitLayout(rowGrid, warnings);
        right.setOrientation(SplitLayout.Orientation.VERTICAL);
        right.setSplitterPosition(72);
        right.setSizeFull();

        SplitLayout split = new SplitLayout(left, right);
        split.setSplitterPosition(27);
        split.setSizeFull();
        return split;
    }

    private HorizontalLayout buildFooter() {
        Button close = new Button("Закрыть", e -> close());
        close.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        applyBtn.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        applyBtn.addClickListener(e -> apply());
        HorizontalLayout footer = new HorizontalLayout(close, applyBtn);
        footer.setSpacing(true);
        return footer;
    }

    // ==================================================================
    // Состояние
    // ==================================================================
    private void refreshServerGrid() {
        syncing = true;
        try {
            String q = search.getValue() == null ? ""
                    : search.getValue().trim().toLowerCase(Locale.ROOT);
            visibleServers = allServers.stream()
                    .filter(s -> q.isEmpty()
                            || s.name().toLowerCase(Locale.ROOT).contains(q)
                            || s.host().toLowerCase(Locale.ROOT).contains(q)
                            || s.progId().toLowerCase(Locale.ROOT).contains(q))
                    .toList();
            serverGrid.setItems(visibleServers);
            for (ServerInfo s : visibleServers) {
                if (selected.contains(s.name())) {
                    serverGrid.select(s);
                }
            }
        } finally {
            syncing = false;
        }
        refreshRows();
    }

    private void refreshRows() {
        if (preview == null) {
            rowGrid.setItems(List.of());
            counters.setText("");
            applyBtn.setText("Импортировать");
            applyBtn.setEnabled(false);
            return;
        }
        List<Row> rows = preview.rows().stream()
                .filter(r -> selected.contains(r.server()))
                .toList();
        rowGrid.setItems(rows);
        int tags = allServers.stream()
                .filter(s -> selected.contains(s.name()))
                .mapToInt(ServerInfo::tags)
                .sum();
        counters.setText("Серверов: " + selected.size() + "/" + allServers.size()
                + " · тегов: " + tags);
        applyBtn.setText("Импортировать (" + tags + ")");
        applyBtn.setEnabled(content != null && !selected.isEmpty());
    }

    private void apply() {
        if (content == null || selected.isEmpty()) {
            return;
        }
        applyBtn.setEnabled(false);
        try {
            var result = service.apply(new ByteArrayInputStream(content),
                    updateExisting.getValue(), new LinkedHashSet<>(selected));
            Notification.show("Импорт arOPC: подключений +" + result.connectionsCreated()
                    + ", тегов +" + result.tagsCreated()
                    + ", обновлено " + result.tagsUpdated()
                    + ", пропущено " + result.skipped(), 5000, Notification.Position.BOTTOM_END);
            warnings.setValue(String.join("\n", result.warnings()));
            if (onDone != null) {
                onDone.run();
            }
            close();
        } catch (Exception ex) {
            applyBtn.setEnabled(true);
            Notification.show("Ошибка импорта: " + ex.getMessage(), 6000, Notification.Position.MIDDLE);
        }
    }

    /** Компактные метрики Lumo в пределах диалога (п.10.2). */
    private static void compact(Component c) {
        c.getElement().getStyle()
                .set("--lumo-size-xs", "18px")
                .set("--lumo-size-s", "22px")
                .set("--lumo-size-m", "28px")
                .set("--lumo-font-size-xs", "11px")
                .set("--lumo-font-size-s", "12px")
                .set("--lumo-font-size-m", "13px")
                .set("--lumo-space-xs", "3px")
                .set("--lumo-space-s", "6px")
                .set("--lumo-space-m", "10px");
    }
}