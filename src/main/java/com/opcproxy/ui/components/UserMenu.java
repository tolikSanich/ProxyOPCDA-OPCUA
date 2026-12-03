package com.opcproxy.ui.components;

import com.opcproxy.ui.security.SessionLogout;
import com.opcproxy.ui.views.ChangePasswordView;
import com.vaadin.flow.component.avatar.Avatar;
import com.vaadin.flow.component.avatar.AvatarVariant;
import com.vaadin.flow.component.contextmenu.ContextMenu;
import com.vaadin.flow.component.contextmenu.MenuItem;
import com.vaadin.flow.component.html.Hr;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.Icon;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.spring.security.VaadinAwareSecurityContextHolderStrategy;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;

/**
 * Меню учётной записи в шапке: круглый аватар с инициалами + имя пользователя.
 * По клику — меню: смена пароля, обращение в техподдержку, выход.
 *
 * <p>Контекст читается через VaadinAwareSecurityContextHolderStrategy:
 * голый thread-local пуст в push/ui.access-потоках.
 *
 * <p>Vaadin 25: ContextMenu не реализует HasComponents — произвольные
 * компоненты (шапка, разделитель) добавляются через addItem(Component)
 * и делаются неактивными, а не через add(...).
 */
public class UserMenu extends HorizontalLayout {

    public UserMenu() {
        setAlignItems(FlexComponent.Alignment.CENTER);
        setPadding(false);
        setSpacing(false);
        getStyle().set("gap", "8px").set("margin-left", "auto")
                .set("padding", "0 10px").set("cursor", "pointer");

        Authentication auth = new VaadinAwareSecurityContextHolderStrategy()
                .getContext().getAuthentication();
        boolean authed = auth != null && auth.isAuthenticated()
                && !"anonymousUser".equals(auth.getName());
        if (!authed) {
            setVisible(false);
            return;
        }

        String username = auth.getName();
        String role = roleLabel(auth);

        Avatar avatar = new Avatar();
        avatar.setName(username);
        avatar.addThemeVariants(AvatarVariant.LUMO_SMALL);
        avatar.getElement().setAttribute("title", username + " · " + role);

        Span name = new Span(username);
        name.getStyle().set("font-size", "13px").set("font-weight", "600")
                .set("white-space", "nowrap");

        Icon caret = VaadinIcon.CHEVRON_DOWN_SMALL.create();
        caret.setSize("14px");
        caret.getStyle().set("color", "var(--lumo-tertiary-text-color)");

        add(avatar, name, caret);

        ContextMenu menu = new ContextMenu(this);
        menu.setOpenOnClick(true);

        // Шапка меню: имя + роль, неактивный пункт (клик не закрывает меню)
        Span head = new Span(username);
        head.getStyle().set("font-weight", "700").set("font-size", "13px")
                .set("color", "var(--lumo-body-text-color)");
        Span sub = new Span(role);
        sub.getStyle().set("font-size", "11px")
                .set("color", "var(--lumo-secondary-text-color)");
        VerticalLayout header = new VerticalLayout(head, sub);
        header.setPadding(false);
        header.setSpacing(false);
        header.getStyle().set("padding", "4px 10px");

        MenuItem headItem = menu.addItem(header);
        headItem.setEnabled(false);
        // Инлайн-стиль на хосте перебивает :host([disabled]) из Lumo —
        // шапка остаётся читаемой, но некликабельной
        headItem.getElement().getStyle().set("opacity", "1");

        separator(menu);

        menu.addItem(item(VaadinIcon.KEY, "Сменить пароль"),
                e -> getUI().ifPresent(ui -> ui.navigate(ChangePasswordView.class)));
        menu.addItem(item(VaadinIcon.HEADSET, "Написать в техподдержку"),
                e -> new SupportDialog().open());

        separator(menu);

        menu.addItem(item(VaadinIcon.SIGN_OUT, "Выйти"),
                e -> SessionLogout.perform());
    }

    /** Разделитель меню: Hr как неактивный пункт (ContextMenu.add отсутствует в Vaadin 25). */
    private static void separator(ContextMenu menu) {
        Hr hr = new Hr();
        hr.getStyle().set("margin", "2px 0").set("width", "100%");
        MenuItem sep = menu.addItem(hr);
        sep.setEnabled(false);
        sep.getElement().getStyle().set("opacity", "1").set("padding", "0 6px");
    }

    private static HorizontalLayout item(VaadinIcon icon, String label) {
        Icon i = icon.create();
        i.setSize("15px");
        i.getStyle().set("color", "var(--lumo-secondary-text-color)");
        HorizontalLayout row = new HorizontalLayout(i, new Span(label));
        row.setPadding(false);
        row.setSpacing(false);
        row.setAlignItems(FlexComponent.Alignment.CENTER);
        row.getStyle().set("gap", "9px");
        return row;
    }

    private static String roleLabel(Authentication auth) {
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