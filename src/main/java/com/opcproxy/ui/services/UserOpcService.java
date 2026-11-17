package com.opcproxy.ui.services;

import com.opcproxy.opcda.async.ConnectionStateChangedEvent;
import com.opcproxy.opcda.ConnectionState;
import com.opcproxy.persistence.entity.OpcDaConnectionUserOpc;
import com.opcproxy.persistence.entity.UserOpc;
import com.opcproxy.persistence.enums.ServerType;
import com.opcproxy.persistence.repository.OpcDaConnectionUserOpcRepository;
import com.opcproxy.persistence.repository.UserOpcRepository;
import com.opcproxy.security.PasswordCipher;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Сервис справочника учётных данных (ТЗ 4.2 §3.1).
 *
 * Особенности против CRUD-по-умолчанию:
 *  - delete блокируется, если учётка используется привязками (RESTRICT-семантика
 *    — FK в БД есть, но без ON DELETE CASCADE, §2.5);
 *  - setEnabled(false) НЕ разрывает живые DCOM-сессии (Q-05): они аутентифицированы
 *    и продолжают работать; помечаем привязки FAILED и уведомляем UI через
 *    ConnectionStateChangedEvent (не разрывающий CONNECTED->CONNECTED warning).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class UserOpcService {

    private final UserOpcRepository repository;
    private final OpcDaConnectionUserOpcRepository bindingRepository;
    private final PasswordCipher passwordCipher;
    private final ApplicationEventPublisher eventPublisher;

    /** Все записи (включая отключённых) — для страницы справочника (Этап 2). */
    public List<UserOpc> findAll() { return repository.findAll(); }

    /** Только включённые нужного типа — для ComboBox в диалоге подключения. */
    public List<UserOpc> findAllEnabledByType(ServerType type) {
        return repository.findAllByServerTypeAndEnabled(type, true);
    }

    public java.util.Optional<UserOpc> findById(Long id) { return repository.findById(id); }

    /**
     * Сохранение: plaintext-пароль шифруется; пусто при редактировании —
     * сохраняется старый; новый без пароля — ошибка (ТЗ 4.2 §3.1).
     */
    @Transactional
    public UserOpc save(UserOpc user, String rawPasswordPlain) {
        if (user.getId() == null
                && repository.existsByUsernameAndDomainAndServerType(
                user.getUsername(), user.getDomain(), user.getServerType())) {
            throw new IllegalArgumentException(
                    "Пользователь с таким именем/доменом/типом уже существует");
        }
        if (rawPasswordPlain != null && !rawPasswordPlain.isBlank()) {
            user.setPasswordEncrypted(passwordCipher.encrypt(rawPasswordPlain));
        } else if (user.getId() != null) {
            repository.findById(user.getId())
                    .ifPresent(old -> user.setPasswordEncrypted(old.getPasswordEncrypted()));
        } else {
            throw new IllegalArgumentException("Пароль обязателен для нового пользователя");
        }

        String actor = currentActor();
        if (user.getId() == null) user.setCreatedBy(actor);
        user.setUpdatedBy(actor);
        return repository.save(user);
    }
    /**
     * Если хост задан — возвращает только учётки, которые уже работали с этим хостом.
     * Если хост пустой — возвращает все активные учётки.
     */
    public List<UserOpc> findEnabledByHost(String host) {
        if (host == null || host.isBlank()) {
            return findAllEnabledByType(ServerType.OPC_DA);
        }
        return repository.findByHostAndServerType(host.trim(), ServerType.OPC_DA);
    }
    /** Сверка пароля (для CSV-импорта серверов, Этап 5). */
    public boolean verifyCredentials(String username, String domain,
                                     ServerType type, String plainPassword) {
        return repository.findByUsernameAndDomainAndServerType(username, domain, type)
                .filter(UserOpc::getEnabled)
                .map(u -> passwordCipher.decrypt(u.getPasswordEncrypted())
                        .equals(plainPassword))
                .orElse(false);
    }

    /** RESTRICT: удалять учётку с живыми привязками нельзя — перечисляем подключения. */
    @Transactional
    public void delete(Long id) {
        UserOpc user = repository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Учётка не найдена: " + id));
        List<OpcDaConnectionUserOpc> bindings = bindingRepository.findAllByUserOpcId(id);
        if (!bindings.isEmpty()) {
            String names = bindings.stream()
                    .map(b -> b.getConnection() != null ? b.getConnection().getName() : "?")
                    .collect(Collectors.joining(", "));
            throw new IllegalStateException(
                    "Учётка используется подключениями: " + names
                            + ". Сначала отвяжите её (удалите привязки).");
        }
        repository.deleteById(id);
    }

    /**
     * Q-05: отключение учётки НЕ трогает живые сессии. Привязки помечаются FAILED
     * (следующий реконнект упадёт с понятной ошибкой резолвера), UI получает
     * предупреждающее событие (CONNECTED -> CONNECTED с errorMessage — broadcaster
     * покажет Notification, статус не изменится).
     */
    @Transactional
    public void setEnabled(Long id, boolean enabled) {
        repository.findById(id).ifPresent(user -> {
            user.setEnabled(enabled);
            user.setUpdatedBy(currentActor());
            repository.save(user);
            if (!enabled) {
                for (OpcDaConnectionUserOpc b : bindingRepository.findAllByUserOpcId(id)) {
                    b.setLastVerifyStatus(OpcDaConnectionUserOpc.VerifyStatus.FAILED);
                    b.setUpdatedAt(LocalDateTime.now());
                    bindingRepository.save(b);
                    if (b.getConnection() != null) {
                        eventPublisher.publishEvent(new ConnectionStateChangedEvent(
                                b.getConnection().getId(),
                                b.getConnection().getName(),
                                ConnectionState.CONNECTED, ConnectionState.CONNECTED,
                                "Учётка '" + user.getUsername()
                                        + "' отключена: подключение работает, "
                                        + "но не переживёт реконнект"));
                    }
                }
            }
        });
    }

    private String currentActor() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return (auth != null && auth.isAuthenticated()
                && !"anonymousUser".equals(auth.getName()))
                ? auth.getName() : "system";
    }
}