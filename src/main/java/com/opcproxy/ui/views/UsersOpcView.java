package com.opcproxy.ui.views;

import com.opcproxy.persistence.entity.UserOpc;
import com.opcproxy.ui.MainLayout;
import com.opcproxy.ui.services.UserOpcService;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.confirmdialog.ConfirmDialog;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.html.H2;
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
import jakarta.annotation.security.RolesAllowed;
import lombok.extern.slf4j.Slf4j;

import java.util.List;

/**
 * Страница справочника учётных записей OPC (ТЗ 4.2 §4.10).
 * Удаление учётки с привязками блокируется сервисом (RESTRICT, §2.5).
 */
@Slf4j
@PageTitle("Users OPC")
@Route(value = "users-opc", layout = MainLayout.class)
@RolesAllowed("ADMIN")
public class UsersOpcView extends VerticalLayout {

    private final UserOpcService userOpcService;
    private final Grid<UserOpc> grid = new Grid<>();
    private final UserOpcDialog dialog;

    public UsersOpcView(UserOpcService userOpcService) {
        this.userOpcService = userOpcService;
        this.dialog = new UserOpcDialog(userOpcService, saved -> refreshGrid());

        addClassNames(LumoUtility.Padding.MEDIUM, LumoUtility.Gap.MEDIUM);
        setWidthFull();
        createHeader();
        createGrid();
        refreshGrid();
    }

    private void createHeader() {
        H2 title = new H2("Учётные записи OPC");
        title.addClassNames(LumoUtility.Margin.Bottom.NONE);

        Button add = new Button("Add User OPC", new Icon(VaadinIcon.PLUS_CIRCLE));
        add.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        add.addClickListener(e -> dialog.edit(null));

        Button refresh = new Button("Refresh", new Icon(VaadinIcon.REFRESH));
        refresh.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        refresh.addClickListener(e -> refreshGrid());

        HorizontalLayout header = new HorizontalLayout(title, add, refresh);
        header.setWidthFull();
        header.setAlignItems(FlexComponent.Alignment.CENTER);
        header.expand(title);
        add(header);
    }

    private void createGrid() {
        grid.setWidthFull();
        grid.setHeight("500px");
        grid.setSelectionMode(Grid.SelectionMode.SINGLE);

        grid.addColumn(UserOpc::getUsername).setHeader("Username")
                .setFlexGrow(2).setSortable(true).setResizable(true);
        grid.addColumn(u -> u.getDomain() != null ? u.getDomain() : "").setHeader("Domain")
                .setFlexGrow(1).setResizable(true);
        grid.addColumn(u -> u.getServerType().name()).setHeader("Type")
                .setFlexGrow(1).setResizable(true);
        grid.addColumn(UserOpc::getDescription).setHeader("Description")
                .setFlexGrow(2).setResizable(true);
        grid.addColumn(UserOpc::getUpdatedBy).setHeader("Updated By")
                .setFlexGrow(1).setResizable(true);
        grid.addComponentColumn(this::createEnabledBadge).setHeader("Status").setFlexGrow(1);
        grid.addComponentColumn(this::createActions).setHeader("Actions")
                .setFlexGrow(0).setWidth("150px");

        grid.addContextMenu().addItem("Edit", e -> e.getItem().ifPresent(dialog::edit));
        add(grid);
    }

    private Span createEnabledBadge(UserOpc user) {
        Span badge = new Span(Boolean.TRUE.equals(user.getEnabled()) ? "ACTIVE" : "DISABLED");
        badge.addClassNames(LumoUtility.Padding.Horizontal.SMALL, LumoUtility.FontSize.XSMALL,
                LumoUtility.FontWeight.BOLD, LumoUtility.BorderRadius.MEDIUM);
        badge.getStyle().set("color", Boolean.TRUE.equals(user.getEnabled())
                ? "var(--lumo-success-color)" : "var(--lumo-error-color)");
        return badge;
    }

    private HorizontalLayout createActions(UserOpc user) {
        boolean enabled = Boolean.TRUE.equals(user.getEnabled());

        Button toggle = new Button(enabled ? "Disable" : "Enable");
        toggle.addThemeVariants(ButtonVariant.LUMO_SMALL,
                enabled ? ButtonVariant.LUMO_ERROR : ButtonVariant.LUMO_SUCCESS);
        // Q-05: disable НЕ рвёт живые сессии — только помечает привязки FAILED + warning в UI
        toggle.addClickListener(e -> {
            userOpcService.setEnabled(user.getId(), !enabled);
            refreshGrid();
        });

        Button edit = new Button(new Icon(VaadinIcon.EDIT));
        edit.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        edit.addClickListener(e -> userOpcService.findById(user.getId()).ifPresent(dialog::edit));

        Button delete = new Button(new Icon(VaadinIcon.TRASH));
        delete.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY,
                ButtonVariant.LUMO_ERROR);
        delete.addClickListener(e -> confirmDelete(user));

        HorizontalLayout h = new HorizontalLayout(toggle, edit, delete);
        h.setSpacing(false);
        h.setJustifyContentMode(FlexComponent.JustifyContentMode.CENTER);
        return h;
    }

    private void confirmDelete(UserOpc user) {
        ConfirmDialog dialog = new ConfirmDialog();
        dialog.setHeader("Delete User OPC");
        dialog.setText("Удалить учётку '" + user.getUsername()
                + "'? Используемые подключениями учётки удалить нельзя.");
        dialog.setConfirmText("Delete");
        dialog.setConfirmButtonTheme("error primary");
        dialog.addConfirmListener(e -> {
            try {
                userOpcService.delete(user.getId());
                refreshGrid();
                Notification.show("Учётка удалена", 2000, Notification.Position.BOTTOM_END);
            } catch (Exception ex) {
                // RESTRICT: список подключений приходит из сервиса (§2.5)
                Notification.show(ex.getMessage(), 5000, Notification.Position.MIDDLE);
            }
        });
        dialog.open();
    }

    private void refreshGrid() {
        grid.setItems(userOpcService.findAll());
    }
}