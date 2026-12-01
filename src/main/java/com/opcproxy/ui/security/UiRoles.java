package com.opcproxy.ui.security;

import com.vaadin.flow.spring.security.VaadinAwareSecurityContextHolderStrategy;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;

/**
 * Проверка ролей для UI (RBAC).
 *
 * <p>Контекст читается через {@link VaadinAwareSecurityContextHolderStrategy} —
 * тот же паттерн, что в {@code MainLayout.beforeEnter} и {@code ChangePasswordView}:
 * голый thread-local {@code SecurityContextHolder} пуст в push/ui.access-потоках.
 *
 * <p>Скрытие кнопок через {@code setVisible(false)} в Vaadin Flow — серверная мера:
 * сервер игнорирует RPC-события невидимых компонентов, обход через devtools не сработает.
 */
public final class UiRoles {

    private UiRoles() {}

    private static Authentication auth() {
        return new VaadinAwareSecurityContextHolderStrategy().getContext().getAuthentication();
    }

    /** Роль без префикса: "ADMIN", "OPERATOR", "USER". */
    public static boolean hasRole(String role) {
        Authentication a = auth();
        if (a == null || !a.isAuthenticated()) return false;
        String needle = "ROLE_" + role;
        for (GrantedAuthority ga : a.getAuthorities()) {
            if (needle.equals(ga.getAuthority())) return true;
        }
        return false;
    }

    public static boolean hasAnyRole(String... roles) {
        for (String r : roles) {
            if (hasRole(r)) return true;
        }
        return false;
    }

    /** ADMIN или OPERATOR — редактирование конфигурации разрешено. */
    public static boolean canEdit() {
        return hasAnyRole("ADMIN", "OPERATOR");
    }

    public static boolean isAdmin() {
        return hasRole("ADMIN");
    }
}