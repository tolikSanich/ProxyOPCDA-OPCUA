package com.opcproxy.ui.security;

import com.vaadin.flow.component.UI;
import com.vaadin.flow.server.VaadinRequest;
import com.vaadin.flow.server.VaadinService;
import com.vaadin.flow.server.VaadinServletRequest;
import com.vaadin.flow.server.VaadinSession;
import com.vaadin.flow.server.WrappedSession;
import com.vaadin.flow.spring.security.VaadinAwareSecurityContextHolderStrategy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * Единая точка выхода из учётной записи.
 *
 * <p>ФИКС инцидента «Не удалось выйти: Cannot invoke WrappedSession.invalidate()
 * because VaadinSession.getSession() is null» (Яндекс.Браузер): обёрнутая
 * HTTP-сессия может отсутствовать — браузер иначе ведёт сессионный cookie,
 * либо сессия уже инвалидирована таймаутом. Каждый шаг защищён проверкой null
 * и не прерывает остальные: контекст безопасности сбрасывается всегда,
 * переход на страницу входа выполняется всегда.
 */
@Slf4j
public final class SessionLogout {

    private SessionLogout() {
    }

    public static void perform() {
        UI ui = UI.getCurrent();

        // 1. Контекст Spring Security: и Vaadin-aware, и обычный thread-local
        try {
            new VaadinAwareSecurityContextHolderStrategy().clearContext();
        } catch (Exception e) {
            log.debug("Выход: сброс Vaadin-aware контекста не удался: {}", e.getMessage());
        }
        SecurityContextHolder.clearContext();

        // 2. Servlet-логаут (снимает аутентификацию в Spring Security фильтре)
        VaadinRequest req = VaadinService.getCurrentRequest();
        if (req instanceof VaadinServletRequest vsr) {
            try {
                vsr.getHttpServletRequest().logout();
            } catch (Exception e) {
                log.debug("Выход: servlet logout пропущен: {}", e.getMessage());
            }
        }

        // 3. Инвалидация HTTP-сессии — только если обёртка существует
        VaadinSession session = ui != null ? ui.getSession() : VaadinSession.getCurrent();
        if (session != null) {
            try {
                WrappedSession wrapped = session.getSession();
                if (wrapped != null) {
                    wrapped.invalidate();
                } else {
                    log.debug("Выход: WrappedSession отсутствует — инвалидация пропущена");
                }
            } catch (Exception e) {
                log.debug("Выход: инвалидация сессии пропущена: {}", e.getMessage());
            }
        }

        // 4. Переход на страницу входа: выполняется в любом случае
        if (ui != null) {
            ui.getPage().setLocation("login");
        } else {
            log.warn("Выход: UI отсутствует, переход на /login не выполнен");
        }
    }
}