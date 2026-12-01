package com.opcproxy.security;

import com.opcproxy.persistence.entity.UserAccount;
import com.opcproxy.persistence.enums.UserRole;
import com.opcproxy.persistence.repository.UserAccountRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Component
@RequiredArgsConstructor
public class UserSeeder {

    private final UserAccountRepository userRepository;
    private final PasswordEncoder passwordEncoder;

    /**
     * Сидинг только на пустой БД. На существующей БД operator/viewer
     * создаются через UI: Users → Add User (роль OPERATOR / USER).
     * Пароли тестовые — для прода сменить немедленно.
     */
    @EventListener(ApplicationReadyEvent.class)
    @Transactional
    public void seedDefaultAdmin() {
        if (userRepository.count() > 0) {
            log.info("✅ База пользователей не пуста. Сидинг пропущен.");
            return;
        }
        create("admin", "admin", UserRole.ADMIN, true);
        create("operator", "operator", UserRole.OPERATOR, false);
        create("viewer", "viewer", UserRole.USER, false);
        log.info("✅ Созданы пользователи: admin/admin (ADMIN, требуется смена пароля), "
                + "operator/operator (OPERATOR), viewer/viewer (USER = просмотр)");
    }

    private void create(String username, String password, UserRole role, boolean forceChange) {
        UserAccount u = new UserAccount();
        u.setUsername(username);
        u.setPasswordHash(passwordEncoder.encode(password));
        u.setRole(role);
        u.setEnabled(true);
        u.setForcePasswordChange(forceChange);
        userRepository.save(u);
    }
}