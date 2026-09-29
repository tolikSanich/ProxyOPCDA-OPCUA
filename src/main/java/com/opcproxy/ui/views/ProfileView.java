package com.opcproxy.ui.views;

import com.opcproxy.ui.MainLayout;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.html.H2;
import com.vaadin.flow.component.html.Paragraph;
import com.vaadin.flow.component.icon.Icon;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.router.PageTitle;
import com.vaadin.flow.router.Route;
import com.vaadin.flow.server.VaadinRequest;
import com.vaadin.flow.server.VaadinService;
import com.vaadin.flow.server.VaadinServletRequest;
import com.vaadin.flow.theme.lumo.LumoUtility;
import jakarta.annotation.security.PermitAll;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * Личный кабинет (ТЗ 4.2 §4.11, Этап 8-доработка):
 *  - карточка текущего пользователя;
 *  - Обращение в техподдержку — ЗАГЛУШКА (модуль в разработке);
 *  - Сменить пароль — навигация на существующий ChangePasswordView;
 *  - Выход — servlet-logout + инвалидация сессии (не зависит от конфигурации
 *    logout-URL в SecurityConfig).
 */
@Slf4j
@PageTitle("Profile")
@Route(value = "profile", layout = MainLayout.class)
@PermitAll
public class ProfileView extends VerticalLayout {

    public ProfileView() {
        addClassNames(LumoUtility.Padding.MEDIUM, LumoUtility.Gap.MEDIUM);
        setWidthFull();

        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        String user = auth != null ? auth.getName() : "unknown";
        var roles = auth != null && auth.getAuthorities() != null
                ? auth.getAuthorities().toString() : "[]";

        H2 title = new H2("Личный кабинет");
        title.addClassNames(LumoUtility.Margin.Bottom.NONE);
        Paragraph who = new Paragraph("Пользователь: " + user + "  |  Роли: " + roles);
        who.addClassNames(LumoUtility.TextColor.SECONDARY);
        add(title, who);

        Button support = new Button("Обращение в техподдержку", new Icon(VaadinIcon.HEADSET));
        support.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        support.addClickListener(e -> openSupportStub());

        Button changePassword = new Button("Сменить пароль", new Icon(VaadinIcon.KEY));
        changePassword.addClickListener(e ->
                getUI().ifPresent(ui -> ui.navigate(ChangePasswordView.class)));

        Button logout = new Button("Выйти из учётной записи", new Icon(VaadinIcon.SIGN_OUT));
        logout.addThemeVariants(ButtonVariant.LUMO_ERROR);
        logout.addClickListener(e -> logout());

        HorizontalLayout actions = new HorizontalLayout(support, changePassword, logout);
        actions.setAlignItems(FlexComponent.Alignment.CENTER);
        add(actions);
    }

    /** ЗАГЛУШКА техподдержки: контакты + признак будущей формы. */
    private void openSupportStub() {
        Dialog d = new Dialog();
        d.setHeaderTitle("Техническая поддержка");
        VerticalLayout v = new VerticalLayout(
                new Paragraph("Модуль обращений находится в разработке (Этап 9+)."),
                new Paragraph("Пока свяжитесь с нами:"),
                new Paragraph("📧 support@opcproxy.local   |   ☎ +7 (000) 000-00-00"));
        v.setPadding(false);
        Button close = new Button("Закрыть", e -> d.close());
        v.add(close);
        d.add(v);
        d.open();
    }

    /** Сессия + servlet-логаут: сработает независимо от настроек форм-логина. */
    private void logout() {
        var ui = getUI().orElseThrow();
        try {
            VaadinRequest req = VaadinService.getCurrentRequest();
            if (req instanceof VaadinServletRequest vsr) {
                vsr.getHttpServletRequest().logout();   // jakarta.servlet logout
            }
            ui.getSession().getSession().invalidate();
            ui.getPage().setLocation("");              // -> Security отправит на /login
        } catch (Exception e) {
            log.warn("Logout failed: {}", e.getMessage());
            Notification.show("Не удалось выйти: " + e.getMessage(), 4000,
                    Notification.Position.MIDDLE);
        }
    }
}