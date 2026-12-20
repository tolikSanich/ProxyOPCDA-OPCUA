package com.opcproxy.ui.views;

import com.opcproxy.csv.HierarchyCsvService;
import com.opcproxy.persistence.entity.HierarchyNode;
import com.opcproxy.ui.MainLayout;
import com.opcproxy.ui.dto.HierarchyNodeDto;
import com.opcproxy.ui.services.HierarchyService;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.confirmdialog.ConfirmDialog;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.grid.contextmenu.GridContextMenu;
import com.vaadin.flow.component.html.Anchor;
import com.vaadin.flow.component.html.H2;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.Icon;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.splitlayout.SplitLayout;
import com.vaadin.flow.component.textfield.TextArea;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.component.treegrid.TreeGrid;
import com.vaadin.flow.component.upload.Upload;
import com.vaadin.flow.data.provider.hierarchy.TreeData;
import com.vaadin.flow.data.provider.hierarchy.TreeDataProvider;
import com.vaadin.flow.data.value.ValueChangeMode;
import com.vaadin.flow.router.PageTitle;
import com.vaadin.flow.router.Route;
import com.vaadin.flow.server.StreamResource;
import com.vaadin.flow.server.streams.UploadHandler;
import com.vaadin.flow.spring.security.VaadinAwareSecurityContextHolderStrategy;
import jakarta.annotation.security.PermitAll;

import java.io.ByteArrayInputStream;
import java.util.*;
import java.util.stream.Collectors;

@PageTitle("Иерархия предприятия")
@Route(value = "hierarchy", layout = MainLayout.class)
@PermitAll
public class HierarchyView extends VerticalLayout {

    private final HierarchyService service;
    private final HierarchyCsvService csvService;
    private final TreeGrid<HierarchyNodeDto> treeGrid = new TreeGrid<>();
    private final VerticalLayout detailsPanel = new VerticalLayout();
    private final SplitLayout splitLayout;
    private final HierarchyNodePanel nodePanel;

    private final TextField searchField = new TextField();
    private List<HierarchyNodeDto> allNodesCache = List.of();

    public HierarchyView(HierarchyService service, HierarchyCsvService csvService) {
        this.service = service;
        this.csvService = csvService;
        this.nodePanel = new HierarchyNodePanel(service, this::refreshData, this::hideDetailsPanel);

        addClassNames("padding-m", "gap-m");
        setSizeFull();

        createHeader();
        createTreeGrid();

        detailsPanel.setSizeFull();
        detailsPanel.setPadding(false);
        detailsPanel.add(new Span("Выберите узел или создайте новый"));

        splitLayout = new SplitLayout(treeGrid, detailsPanel);
        splitLayout.setSizeFull();
        splitLayout.setSplitterPosition(65);
        add(splitLayout);

        refreshData();
    }

    private void createHeader() {
        H2 title = new H2("Структура предприятия");
        title.addClassName("margin-b-none");
        boolean canEdit = hasAnyRole("ADMIN", "OPERATOR");

        searchField.setPlaceholder("Поиск по имени, тегу или описанию...");
        searchField.setClearButtonVisible(true);
        searchField.setValueChangeMode(ValueChangeMode.LAZY);
        searchField.addValueChangeListener(e -> applyFilter(e.getValue()));
        searchField.setWidth("300px");

        // Экспорт: Blob вместо StreamResource+Anchor (deprecated for removal).
        // Заодно нет гонки «Anchor отсоединён до GET» → нет 403 на выдаче файла.
        Button exportBtn = new Button("Экспорт CSV", new Icon(VaadinIcon.DOWNLOAD));
        exportBtn.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        exportBtn.addClickListener(e -> exportHierarchyCsv());

        Upload upload = new Upload();
        upload.setAcceptedFileExtensions(".csv");
        upload.setUploadHandler((UploadHandler) ctx -> {
            try {
                var report = csvService.importCsv(ctx.getInputStream());
                UI.getCurrent().access(() -> {
                    refreshData();
                    if (report.hasErrors()) {
                        showImportErrorsDialog(report);
                    } else {
                        Notification.show("Импорт завершен: создано " + report.created()
                                        + ", обновлено " + report.updated(),
                                5000, Notification.Position.BOTTOM_END);
                    }
                });
            } catch (Exception ex) {
                UI.getCurrent().access(() -> Notification.show(
                        "Критическая ошибка импорта: " + ex.getMessage(),
                        5000, Notification.Position.MIDDLE));
            }
        });
        Button uploadBtn = new Button("Импорт CSV", new Icon(VaadinIcon.UPLOAD));
        uploadBtn.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        upload.setUploadButton(uploadBtn);
        upload.setDropAllowed(false);

        Button addRootBtn = new Button("Добавить Завод", new Icon(VaadinIcon.PLUS));
        addRootBtn.setVisible(canEdit);
        addRootBtn.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        addRootBtn.addClickListener(e -> openDetailsPanel(null, null));

        Button refreshBtn = new Button(new Icon(VaadinIcon.REFRESH), e -> refreshData());
        refreshBtn.addThemeVariants(ButtonVariant.LUMO_TERTIARY);

        HorizontalLayout header = new HorizontalLayout(title, searchField, refreshBtn,
                upload, exportBtn, addRootBtn);
        header.setWidthFull();
        header.setAlignItems(FlexComponent.Alignment.CENTER);
        header.expand(title);
        add(header);
    }

    /** Экспорт иерархии в CSV. */
    private void exportHierarchyCsv() {
        try {
            byte[] bytes = csvService.exportAll();
            if (bytes == null || bytes.length == 0) {
                Notification.show("Экспорт пуст: в иерархии нет узлов",
                        3000, Notification.Position.BOTTOM_END);
                return;
            }
            downloadCsv("hierarchy.csv", bytes);
        } catch (Exception ex) {
            Notification.show("Ошибка экспорта: " + ex.getMessage(),
                    5000, Notification.Position.MIDDLE);
        }
    }

    /**
     * Выгрузка без HTTP-запроса: байты → base64 → Blob → ссылка с download.
     * Blob, а не data-URI: нет ограничения на длину URL.
     */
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

    private void showImportErrorsDialog(HierarchyCsvService.ImportReport report) {
        Dialog d = new Dialog();
        d.setHeaderTitle("Импорт завершен с ошибками");
        d.setWidth("600px");

        Span summary = new Span("Создано: " + report.created() + ", Обновлено: " + report.updated() + ", Ошибок: " + report.errors().size());
        summary.addClassName("font-weight-bold");

        TextArea errorLog = new TextArea();
        errorLog.setWidthFull();
        errorLog.setHeight("300px");
        errorLog.setReadOnly(true);

        StringBuilder sb = new StringBuilder();
        for (var err : report.errors()) {
            sb.append("Строка ").append(err.line()).append(" [").append(err.name()).append("]: ").append(err.error()).append("\n");
        }
        errorLog.setValue(sb.toString());

        Button copyBtn = new Button("Скопировать в буфер", new Icon(VaadinIcon.COPY));
        copyBtn.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        copyBtn.addClickListener(e -> {
            UI.getCurrent().getPage().executeJs("navigator.clipboard.writeText($0)", sb.toString());
            Notification.show("Лог ошибок скопирован", 2000, Notification.Position.BOTTOM_END);
        });

        Button closeBtn = new Button("Закрыть", ev -> d.close());

        VerticalLayout content = new VerticalLayout(summary, errorLog, new HorizontalLayout(copyBtn, closeBtn));
        content.setPadding(false);
        d.add(content);
        d.open();
    }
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
    private void createTreeGrid() {
        treeGrid.setSizeFull();

        treeGrid.addHierarchyColumn(HierarchyNodeDto::name).setHeader("Имя узла").setResizable(true);
        treeGrid.addColumn(HierarchyNodeDto::node).setHeader("Техническое имя").setResizable(true).setSortable(true);
        treeGrid.addColumn(HierarchyNodeDto::nodeType).setHeader("Тип").setSortable(true).setResizable(true);
        treeGrid.addColumn(HierarchyNodeDto::description).setHeader("Описание").setResizable(true);

        treeGrid.addSelectionListener(e -> {
            e.getFirstSelectedItem().ifPresentOrElse(
                    dto -> openDetailsPanel(service.findById(dto.id()).orElse(null), null),
                    this::hideDetailsPanel
            );
        });

        GridContextMenu<HierarchyNodeDto> menu = treeGrid.addContextMenu();
        menu.addItem("Добавить дочерний узел", e -> e.getItem().ifPresent(dto -> {
            HierarchyNode parent = service.findById(dto.id()).orElse(null);
            openDetailsPanel(null, parent);
        }));
        menu.addItem("Редактировать", e -> e.getItem().ifPresent(dto -> {
            HierarchyNode node = service.findById(dto.id()).orElse(null);
            openDetailsPanel(node, null);
        }));
        menu.addItem("Удалить", e -> e.getItem().ifPresent(dto -> confirmDelete(dto.id())));
    }

    private void openDetailsPanel(HierarchyNode node, HierarchyNode parent) {
        nodePanel.edit(node, parent);
        detailsPanel.removeAll();
        detailsPanel.add(nodePanel);
        detailsPanel.expand(nodePanel);
        splitLayout.setSplitterPosition(65);
    }

    private void hideDetailsPanel() {
        detailsPanel.removeAll();
        detailsPanel.add(new Span("Выберите узел или создайте новый"));
        splitLayout.setSplitterPosition(100);
        treeGrid.deselectAll();
    }

    private void refreshData() {
        allNodesCache = service.findAllDtos();
        applyFilter(searchField.getValue());
    }

    private void applyFilter(String filterText) {
        String filter = filterText != null ? filterText.toLowerCase() : "";

        Map<Long, HierarchyNodeDto> byId = new HashMap<>();
        allNodesCache.forEach(d -> byId.put(d.id(), d));

        Set<Long> matchingIds = new HashSet<>();
        for (HierarchyNodeDto dto : allNodesCache) {
            boolean matches = filter.isEmpty() ||
                    (dto.name() != null && dto.name().toLowerCase().contains(filter)) ||
                    (dto.node() != null && dto.node().toLowerCase().contains(filter)) ||
                    (dto.description() != null && dto.description().toLowerCase().contains(filter));

            if (matches) {
                matchingIds.add(dto.id());
                HierarchyNodeDto parent = byId.get(dto.parentId());
                while (parent != null) {
                    matchingIds.add(parent.id());
                    parent = byId.get(parent.parentId());
                }
            }
        }

        TreeData<HierarchyNodeDto> treeData = new TreeData<>();
        for (HierarchyNodeDto dto : allNodesCache) {
            if (matchingIds.contains(dto.id())) {
                if (dto.parentId() == null) {
                    treeData.addRootItems(dto);
                } else {
                    HierarchyNodeDto parent = byId.get(dto.parentId());
                    if (parent != null && matchingIds.contains(parent.id())) {
                        treeData.addItem(parent, dto);
                    }
                }
            }
        }

        treeGrid.setDataProvider(new TreeDataProvider<>(treeData));

        if (!filter.isEmpty()) {
            treeGrid.expandRecursively(treeData.getRootItems(), 10);
        } else {
            treeGrid.expand(allNodesCache.stream().filter(d -> d.nodeType() == com.opcproxy.persistence.enums.HierarchyNodeType.PLANT).toList());
        }
    }

    private void confirmDelete(Long id) {
        ConfirmDialog cd = new ConfirmDialog();
        cd.setHeader("Удаление узла");
        cd.setText("Вы уверены, что хотите удалить этот узел?");
        cd.setConfirmText("Удалить");
        cd.setConfirmButtonTheme("error primary");
        cd.addConfirmListener(e -> {
            try {
                service.delete(id);
                refreshData();
                hideDetailsPanel();
                Notification.show("Узел удален", 2000, Notification.Position.BOTTOM_END);
            } catch (Exception ex) {
                Notification.show(ex.getMessage(), 5000, Notification.Position.MIDDLE);
            }
        });
        cd.open();
    }
}