package com.opcproxy.ui;

import com.opcproxy.ui.components.UserMenu;
import com.opcproxy.ui.security.UiRoles;
import com.opcproxy.ui.services.UserService;
import com.opcproxy.ui.views.*;
import com.vaadin.flow.component.applayout.AppLayout;
import com.vaadin.flow.component.html.H1;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.sidenav.SideNav;
import com.vaadin.flow.component.sidenav.SideNavItem;
import com.vaadin.flow.router.BeforeEnterEvent;
import com.vaadin.flow.router.BeforeEnterObserver;
import com.vaadin.flow.router.Layout;
import com.vaadin.flow.router.RouterLayout;
import com.vaadin.flow.spring.security.VaadinAwareSecurityContextHolderStrategy;
import com.vaadin.flow.theme.lumo.LumoUtility;
import jakarta.annotation.security.PermitAll;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;

/**
 * P1-2 (ТЗ §5.10): forcePasswordChange=true => единственная доступная
 * страница — смена пароля. Флаг снимает UserService.changePassword().
 *
 * Доработка после инцидента «не могу зайти / нет форварда»:
 *  - SecurityContext читается через VaadinAwareSecurityContextHolderStrategy
 *    (тот же класс, что использует ChangePasswordView): голый thread-local
 *    SecurityContextHolder пуст в push/ui.access-потоках, и проверка
 *    молча пропускалась;
 *  - решения логируются — при следующем инциденте причина видна в логе сразу.
 */
@Layout
@PermitAll
@Slf4j
public class MainLayout extends AppLayout implements RouterLayout, BeforeEnterObserver {

    private final UserService userService;

    public MainLayout(UserService userService) {
        this.userService = userService;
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
        addToNavbar(new UserMenu());
    }

    private void createDrawer() {
        VerticalLayout drawerLayout = new VerticalLayout();
        drawerLayout.addClassNames(LumoUtility.Padding.MEDIUM, LumoUtility.Gap.MEDIUM);
        SideNav nav = new SideNav();

        // Общие для всех аутентифицированных (просмотр)
        nav.addItem(new SideNavItem("Серверы и теги", MasterDetailView.class));
        nav.addItem(new SideNavItem("Иерархия", HierarchyView.class, VaadinIcon.SITEMAP.create()));
        nav.addItem(new SideNavItem("Тренды", TrendsView.class, VaadinIcon.CHART.create()));
        nav.addItem(new SideNavItem("Журнал алармов", AlarmJournalView.class, VaadinIcon.BELL.create()));

        // ADMIN + OPERATOR: экраны с мутациями (импорт CSV, управление брокером)
        if (UiRoles.canEdit()) {
            nav.addItem(new SideNavItem("Импорт и экспорт", ImportExportView.class));
            nav.addItem(new SideNavItem("Панель MQTT", MqttDashboardView.class));
        }

        // Только ADMIN (ТЗ §5.10): пользователи, справочник кредов, аудит,
        // настройки, приёмка, миграция. Дублируется аннотациями на views —
        // прямой ввод URL тоже отсекается NavigationAccessControl.
        if (UiRoles.isAdmin()) {
            nav.addItem(new SideNavItem("Учётные записи OPC", UsersView.class));
            nav.addItem(new SideNavItem("Учётные записи OPC", UsersOpcView.class));
            nav.addItem(new SideNavItem("Аудит", AuditView.class));
            nav.addItem(new SideNavItem("Настройки", SettingsView.class));
//            nav.addItem(new SideNavItem("Приёмка", AcceptanceView.class, VaadinIcon.CLIPBOARD_CHECK.create()));
//            nav.addItem(new SideNavItem("Миграция учётных данных",
//                    CredentialsMigrationView.class, VaadinIcon.KEY.create()));
        }

        drawerLayout.add(nav);
        addToDrawer(drawerLayout);
    }

    /** Проверка роли текущего пользователя. */
    private boolean hasRole(String role) {
        var auth = new VaadinAwareSecurityContextHolderStrategy().getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated()) return false;
        return auth.getAuthorities().stream()
                .anyMatch(a -> a.getAuthority().equals("ROLE_" + role));
    }

    /** Проверка наличия хотя бы одной из ролей. */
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

    @Override
    public void beforeEnter(BeforeEnterEvent event) {
        // Vaadin-aware чтение контекста: работает и в servlet-потоке,
        // и в push/access-потоках (см. javadoc класса).
        SecurityContext ctx = new VaadinAwareSecurityContextHolderStrategy().getContext();
        Authentication auth = ctx.getAuthentication();
        boolean authed = auth != null && auth.isAuthenticated()
                && !"anonymousUser".equals(auth.getName());
        if (!authed) {
            // Аноним сам уйдёт на /login силами Vaadin Security — не трогаем
            log.debug("forcePasswordChange: проверка пропущена (нет аутентификации)");
            return;
        }
        boolean need = userService.needsPasswordChange(auth.getName());
        log.debug("forcePasswordChange[{}] = {} (target={})",
                auth.getName(), need, event.getNavigationTarget().getSimpleName());
        if (need && !ChangePasswordView.class.equals(event.getNavigationTarget())) {
            log.info("P1-2: пользователь '{}' не сменил пароль — форвард на смену пароля",
                    auth.getName());
            event.forwardTo(ChangePasswordView.class);
        }
    }
}