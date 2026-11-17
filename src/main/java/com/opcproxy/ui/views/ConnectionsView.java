package com.opcproxy.ui.views;

import com.opcproxy.opcda.ConnectionState;
import com.opcproxy.opcda.OpcDaConnectionManager;
import com.opcproxy.opcda.async.ConnectionTestService;
import com.opcproxy.opcda.discovery.OpcDaDiscoveryService;
import com.opcproxy.persistence.entity.OpcDaConnection;
import com.opcproxy.security.PasswordCipher;
import com.opcproxy.ui.MainLayout;
import com.opcproxy.ui.services.ConnectionService;
import com.opcproxy.ui.services.ConnectionStatusBroadcaster;
import com.opcproxy.ui.services.UserOpcService;
import com.vaadin.flow.component.AttachEvent;
import com.vaadin.flow.component.DetachEvent;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.confirmdialog.ConfirmDialog;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.grid.contextmenu.GridContextMenu;
import com.vaadin.flow.component.grid.contextmenu.GridMenuItem;
import com.vaadin.flow.component.html.H2;
import com.vaadin.flow.component.html.Hr;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.Icon;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.router.PageTitle;
import com.vaadin.flow.router.Route;
import com.vaadin.flow.theme.lumo.LumoUtility;
import jakarta.annotation.security.PermitAll;
import lombok.extern.slf4j.Slf4j;

import java.util.List;

@Slf4j
@PageTitle("OPC DA Connections")
@Route(value = "connections", layout = MainLayout.class)
@PermitAll
public class ConnectionsView extends VerticalLayout {

    private final ConnectionService connectionService;
    private final ConnectionTestService connectionTestService;
    private final ConnectionStatusBroadcaster statusBroadcaster;
    private final Grid<OpcDaConnection> grid = new Grid<>();
    private final ConnectionsDialog dialog;
    private final OpcDaConnectionManager opcDaConnectionManager;
    private Runnable statusUnsubscribe;

    public ConnectionsView(ConnectionService connectionService,
                           ConnectionTestService connectionTestService,
                           ConnectionStatusBroadcaster statusBroadcaster,
                           UserOpcService userOpcService,
                           OpcDaDiscoveryService discoveryService,
                           PasswordCipher passwordCipher,
                           OpcDaConnectionManager opcDaConnectionManager) {
        this.connectionService = connectionService;
        this.connectionTestService = connectionTestService;
        this.statusBroadcaster = statusBroadcaster;
        this.opcDaConnectionManager = opcDaConnectionManager;
        this.dialog = new ConnectionsDialog(connectionService, connectionTestService, userOpcService, this::refreshGrid, discoveryService, passwordCipher);

        addClassNames(LumoUtility.Padding.MEDIUM, LumoUtility.Gap.MEDIUM);
        setWidthFull();
        createHeader();
        createGrid();
        createContextMenu();
        refreshGrid();
    }

    private void createHeader() {
        H2 title = new H2("OPC DA Connections");
        title.addClassNames(LumoUtility.Margin.Bottom.NONE);

        Button addButton = new Button("Add Connection", new Icon(VaadinIcon.PLUS_CIRCLE));
        addButton.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        addButton.addClickListener(e -> dialog.edit(null));

        Button refreshButton = new Button("Refresh", new Icon(VaadinIcon.REFRESH));
        refreshButton.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        refreshButton.addClickListener(e -> refreshGrid());

        HorizontalLayout header = new HorizontalLayout(title, addButton, refreshButton);
        header.setWidthFull();
        header.setAlignItems(FlexComponent.Alignment.CENTER);
        header.expand(title);
        add(header);
    }

    private void createGrid() {
        grid.setWidthFull();
        grid.setHeight("500px");
        grid.setSelectionMode(Grid.SelectionMode.SINGLE);

        grid.addColumn(OpcDaConnection::getName).setHeader("Name").setFlexGrow(2).setSortable(true).setResizable(true);
        grid.addColumn(OpcDaConnection::getHost).setHeader("Host").setFlexGrow(1).setResizable(true);
        grid.addColumn(OpcDaConnection::getProgIdOrClsid).setHeader("ProgID / CLSID").setFlexGrow(1).setResizable(true);
        grid.addComponentColumn(this::createStatusBadge).setHeader("Status").setFlexGrow(1);
        grid.addColumn(conn -> conn.getDefaultReadMode().name()).setHeader("Mode").setFlexGrow(1).setResizable(true);
        grid.addColumn(conn -> conn.getDefaultRefreshPeriodMs() + " ms").setHeader("Polling").setFlexGrow(1).setResizable(true);
        grid.addColumn(conn -> {
            int errors = connectionService.getErrorCount(conn.getId());
            return errors > 0 ? String.valueOf(errors) : "-";
        }).setHeader("Errors").setFlexGrow(1).setResizable(true);

        grid.addComponentColumn(conn -> {
            Span badge = new Span(Boolean.TRUE.equals(conn.getEnabled()) ? "YES" : "NO");
            badge.addClassNames(LumoUtility.Padding.Horizontal.SMALL, LumoUtility.Padding.Vertical.XSMALL, LumoUtility.BorderRadius.MEDIUM, LumoUtility.FontSize.XSMALL, LumoUtility.FontWeight.BOLD);
            if (Boolean.TRUE.equals(conn.getEnabled())) {
                badge.getStyle().set("background-color", "var(--lumo-success-contrast-color)");
                badge.getStyle().set("color", "var(--lumo-success-color)");
            } else {
                badge.getStyle().set("background-color", "var(--lumo-error-contrast-color)");
                badge.getStyle().set("color", "var(--lumo-error-color)");
            }
            return badge;
        }).setHeader("Enabled").setFlexGrow(1);

        grid.addComponentColumn(conn -> {
            boolean isForced = opcDaConnectionManager.isForceDisconnected(conn.getId());
            Icon icon = new Icon(isForced ? VaadinIcon.PLUG : VaadinIcon.POWER_OFF);
            icon.setSize("20px");
            icon.setColor(isForced ? "var(--lumo-success-color)" : "var(--lumo-error-color)");

            Button forceDiscBtn = new Button(icon);
            forceDiscBtn.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
            forceDiscBtn.setTooltipText(isForced ? "Восстановить DCOM-связь" : "Разорвать DCOM-связь");
            forceDiscBtn.addClickListener(e -> {
                opcDaConnectionManager.toggleForceDisconnect(conn.getId());
                refreshGrid();
            });
            return forceDiscBtn;
        }).setHeader("Detach").setFlexGrow(1);

        add(grid);
    }

    private void createContextMenu() {

        GridContextMenu<OpcDaConnection> contextMenu = grid.addContextMenu();
        GridMenuItem<OpcDaConnection> editItem = contextMenu.addItem("Edit");
        editItem.addMenuItemClickListener(e -> e.getItem().ifPresent(this::editConnection));


        contextMenu.addComponent(new Hr());
        GridMenuItem<OpcDaConnection> testItem = contextMenu.addItem("Test Connection");
        testItem.addMenuItemClickListener(e -> e.getItem().ifPresent(this::testConnection));

        GridMenuItem<OpcDaConnection> reconnectItem = contextMenu.addItem("Reconnect");
        reconnectItem.addMenuItemClickListener(e -> e.getItem().ifPresent(this::reconnect));
        contextMenu.addComponent(new Hr());

        GridMenuItem<OpcDaConnection> deleteItem = contextMenu.addItem("Delete");
        deleteItem.addMenuItemClickListener(e -> e.getItem().ifPresent(this::confirmDelete));

        GridMenuItem<OpcDaConnection> forceDiscItem = contextMenu.addItem("Force Disconnect / Reconnect");
        forceDiscItem.addMenuItemClickListener(e -> e.getItem().ifPresent(conn -> {
            opcDaConnectionManager.toggleForceDisconnect(conn.getId());
            refreshGrid();
        }));
    }

    private Span createStatusBadge(OpcDaConnection connection) {
        ConnectionState state = connectionService.getStatus(connection.getId());
        Span badge = new Span(state.name());
        badge.addClassNames(LumoUtility.Padding.Horizontal.SMALL, LumoUtility.Padding.Vertical.XSMALL, LumoUtility.BorderRadius.MEDIUM, LumoUtility.FontSize.XSMALL, LumoUtility.FontWeight.BOLD);

        switch (state) {
            case CONNECTED -> {
                badge.getStyle().set("background-color", "var(--lumo-success-contrast-color)");
                badge.getStyle().set("color", "var(--lumo-success-color)");
            }
            case CONNECTING, RECONNECTING -> {
                badge.getStyle().set("background-color", "var(--lumo-warning-contrast-color)");
                badge.getStyle().set("color", "var(--lumo-warning-color)");
            }
            case FAILED, DISCONNECTED -> {
                badge.getStyle().set("background-color", "var(--lumo-error-contrast-color)");
                badge.getStyle().set("color", "var(--lumo-error-color)");
            }
        }
        return badge;
    }

    private void editConnection(OpcDaConnection connection) { dialog.edit(connection); }

    private void testConnection(OpcDaConnection connection) {
        Notification.show("Проверка подключения запущена...", 2000, Notification.Position.BOTTOM_END);
        connectionTestService.testAsync(connection)
                .whenComplete((result, ex) -> getUI().ifPresent(ui -> ui.access(() -> {
                    if (ex != null) Notification.show("Ошибка: " + ex.getMessage(), 5000, Notification.Position.MIDDLE);
                    else Notification.show(result.message(), result.success() ? 3000 : 6000, Notification.Position.MIDDLE);
                })));
    }

    private void reconnect(OpcDaConnection connection) {
        connectionService.reconnect(connection.getId());
        Notification.show("Reconnecting to " + connection.getName(), 2000, Notification.Position.BOTTOM_END);
    }

    private void confirmDelete(OpcDaConnection connection) {
        ConfirmDialog dialog = new ConfirmDialog();
        dialog.setHeader("Delete Connection");
        dialog.setText("Are you sure you want to delete connection '" + connection.getName() + "'?");
        dialog.setConfirmText("Delete");
        dialog.setConfirmButtonTheme("error primary");
        dialog.addConfirmListener(e -> {
            connectionService.delete(connection.getId());
            refreshGrid();
            Notification.show("Connection deleted", 2000, Notification.Position.BOTTOM_END);
        });
        dialog.open();
    }

    @Override
    protected void onAttach(AttachEvent event) {
        super.onAttach(event);
        UI ui = event.getUI();
        statusUnsubscribe = statusBroadcaster.subscribe(ev -> {
            try { ui.access(this::refreshGrid); } catch (Exception ignore) { }
        });
    }

    @Override
    protected void onDetach(DetachEvent event) {
        if (statusUnsubscribe != null) { statusUnsubscribe.run(); statusUnsubscribe = null; }
        super.onDetach(event);
    }

    private void refreshGrid() {
        List<OpcDaConnection> connections = connectionService.findAll();
        grid.setItems(connections);
    }
}