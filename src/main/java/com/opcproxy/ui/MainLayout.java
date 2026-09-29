package com.opcproxy.ui;

import com.opcproxy.ui.views.*;
import com.vaadin.flow.component.applayout.AppLayout;
import com.vaadin.flow.component.html.H1;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.sidenav.SideNav;
import com.vaadin.flow.component.sidenav.SideNavItem;
import com.vaadin.flow.router.Layout;
import com.vaadin.flow.router.RouterLayout;
import com.vaadin.flow.theme.lumo.LumoUtility;
import jakarta.annotation.security.PermitAll;

@Layout
@PermitAll
public class MainLayout extends AppLayout implements RouterLayout {

    public MainLayout() {
        createHeader();
        createDrawer();
    }

    private void createHeader() {
        H1 logo = new H1("OPC DA-UA Proxy");
        logo.addClassNames(LumoUtility.FontSize.LARGE, LumoUtility.Margin.MEDIUM);
        HorizontalLayout header = new HorizontalLayout(logo);
        header.setDefaultVerticalComponentAlignment(FlexComponent.Alignment.CENTER);
        header.setWidthFull();
        header.addClassNames(LumoUtility.Padding.Vertical.NONE, LumoUtility.Padding.Horizontal.MEDIUM);
        addToNavbar(header);
    }

    private void createDrawer() {
        VerticalLayout drawerLayout = new VerticalLayout();
        drawerLayout.addClassNames(LumoUtility.Padding.MEDIUM, LumoUtility.Gap.MEDIUM);
        SideNav nav = new SideNav();
//        nav.addItem(new SideNavItem("Dashboard", DashboardView.class));
//        nav.addItem(new SideNavItem("Connections", ConnectionsView.class));
//        nav.addItem(new SideNavItem("Tags", TagsView.class));
//        nav.addItem(new SideNavItem("Browse", BrowseView.class));
//        nav.addItem(new SideNavItem("Calculations", CalcView.class));
        nav.addItem(new SideNavItem("Servers & Tags", MasterDetailView.class));
        nav.addItem(new SideNavItem("Import/Export", ImportExportView.class));
        nav.addItem(new SideNavItem("MQTT Dashboard", MqttDashboardView.class));
        nav.addItem(new SideNavItem("Settings", SettingsView.class));
        // Этап 2: ранее отсутствовавшие страницы пользователей
        nav.addItem(new SideNavItem("Users", UsersView.class));            // @RolesAllowed(ADMIN)
        nav.addItem(new SideNavItem("Users OPC", UsersOpcView.class));     // @RolesAllowed(ADMIN), ТЗ 4.2 §4.10
        nav.addItem(new SideNavItem("Profile", ProfileView.class));   // личный кабинет — всем
        drawerLayout.add(nav);
        addToDrawer(drawerLayout);
    }
}