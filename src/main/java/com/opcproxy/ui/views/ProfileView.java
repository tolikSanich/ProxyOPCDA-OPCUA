package com.opcproxy.ui.views;

import com.opcproxy.ui.MainLayout;
import com.opcproxy.ui.components.SupportDialog;
import com.opcproxy.ui.security.SessionLogout;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.html.H2;
import com.vaadin.flow.component.html.Paragraph;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.router.PageTitle;
import com.vaadin.flow.router.Route;
import com.vaadin.flow.spring.security.VaadinAwareSecurityContextHolderStrategy;
import com.vaadin.flow.theme.lumo.LumoUtility;
import jakarta.annotation.security.PermitAll;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;

/**
 * Личный кабинет. Выход — через SessionLogout: прежний вызов
 * ui.getSession().getSession().invalidate() падал NPE в Яндекс.Браузере,
 * где обёрнутая HTTP-сессия к моменту клика отсутствует.
 */
@Slf4j
@PageTitle("Личный кабинет")
@Route(value = "profile", layout = MainLayout.class)
@PermitAll
public class ProfileView extends VerticalLayout {

    public ProfileView() {
        addClassNames(LumoUtility.Padding.MEDIUM, LumoUtility.Gap.MEDIUM);
        setWidthFull();

        Authentication auth = new VaadinAwareSecurityContextHolderStrategy()
                .getContext().getAuthentication();
        String user = auth != null ? auth.getName() : "не определён";

        H2 title = new H2("Личный кабинет");
        title.addClassNames(LumoUtility.Margin.Bottom.NONE);
        Paragraph who = new Paragraph("Пользователь: " + user + " · Роль: " + roleLabel(auth));
        who.addClassNames(LumoUtility.TextColor.SECONDARY);
        add(title, who);

        Button support = new Button("Написать в техподдержку", VaadinIcon.HEADSET.create());
        support.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        support.addClickListener(e -> new SupportDialog().open());

        Button changePassword = new Button("Сменить пароль", VaadinIcon.KEY.create());
        changePassword.addClickListener(e ->
                getUI().ifPresent(ui -> ui.navigate(ChangePasswordView.class)));

        Button logout = new Button("Выйти", VaadinIcon.SIGN_OUT.create());
        logout.addThemeVariants(ButtonVariant.LUMO_ERROR);
        logout.addClickListener(e -> SessionLogout.perform());

        HorizontalLayout actions = new HorizontalLayout(support, changePassword, logout);
        actions.setAlignItems(FlexComponent.Alignment.CENTER);
        add(actions);
    }

    private static String roleLabel(Authentication auth) {
        if (auth == null || auth.getAuthorities() == null) {
            return "—";
        }
        for (GrantedAuthority a : auth.getAuthorities()) {
            String v = a.getAuthority();
            if ("ROLE_ADMIN".equals(v)) {
                return "Администратор";
            }
            if ("ROLE_OPERATOR".equals(v)) {
                return "Оператор";
            }
        }
        return "Наблюдатель";
    }
}