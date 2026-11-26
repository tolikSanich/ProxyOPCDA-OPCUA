package com.opcproxy.opcda.credentials;

import com.opcproxy.persistence.entity.OpcDaConnection;
import com.opcproxy.persistence.entity.OpcDaConnectionUserOpc;
import com.opcproxy.persistence.repository.OpcDaConnectionUserOpcRepository;
import com.opcproxy.security.PasswordCipher;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * Единая точка разрешения учётных данных для OpcDaClient (ТЗ 4.2 §3.2).
 * Приоритет: override-поля привязки -> UserOpc -> legacy-поля OpcDaConnection.
 *
 * Особенности:
 *  - connectionId == null (несохранённое/тестовое подключение) -> сразу legacy:
 *    JPQL-запрос с null не выполняем (Hibernate вернул бы пусто, но явно быстрее
 *    и читаемее; важно для ConnectionTestService.cloneForTest новых записей).
 *  - Отключённая учётка при живой привязке — ошибка с человекочитаемым текстом
 *    (прилетит в TestResult/lifecycle-лог).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ConnectionCredentialsResolver {

    private final OpcDaConnectionUserOpcRepository bindingRepository;
    private final PasswordCipher passwordCipher;

    public ResolvedCredentials resolve(OpcDaConnection conn) {
        if (conn == null) throw new IllegalArgumentException("Connection is null");

        if (conn.getId() != null) {
            var bindingOpt = bindingRepository.findByConnectionId(conn.getId());
            if (bindingOpt.isPresent()) {
                OpcDaConnectionUserOpc b = bindingOpt.get();
                var user = b.getUserOpc();
                if (!Boolean.TRUE.equals(user.getEnabled())) {
                    throw new IllegalStateException(
                            "Учётка '" + user.getUsername() + "' отключена в справочнике");
                }
                String username = firstNonBlank(b.getUsernameOverride(), user.getUsername());
                String password = passwordCipher.decrypt(firstNonBlank(
                        b.getPasswordOverrideEncrypted(), user.getPasswordEncrypted()));
                String domain   = firstNonBlank(b.getDomainOverride(), user.getDomain(), "");
                if (username == null || username.isBlank() || password == null || password.isBlank()) {
                    throw new IllegalStateException(
                            "Учётные данные пусты для подключения '" + conn.getName() + "' " +
                                    "(user_opc id=" + user.getId() + ")");
                }
                return new ResolvedCredentials(username, password, domain, CredentialSource.USER_OPC,
                        user.getId());
            }
        }

        // Legacy fallback (поля OpcDaConnection; удалим отдельным решением после обкатки)
        if (conn.getId() != null) {
            throw new IllegalStateException(
                    "Подключение '" + conn.getName() + "' (id=" + conn.getId() + ") "
                            + "не имеет привязки к учётной записи. Этап 9: legacy-поля не используются. "
                            + "Создайте учётку в Users OPC и выберите её в подключении, "
                            + "либо выполните перенос на /credentials-migration.");
        }
        if (conn.getUsername() == null || conn.getUsername().isBlank()
                || conn.getPasswordEncrypted() == null || conn.getPasswordEncrypted().isBlank()) {
            throw new IllegalStateException(
                    "Для подключения '" + conn.getName() + "' не заданы учётные данные.");
        } else {
            log.debug("Connection '{}' uses LEGACY credentials (no binding)", conn.getName());
            return new ResolvedCredentials(
                    conn.getUsername(),
                    passwordCipher.decrypt(conn.getPasswordEncrypted()),
                    conn.getDomain() != null ? conn.getDomain() : "",
                    CredentialSource.LEGACY, null);
        }

    }

    private String firstNonBlank(String... values) {
        for (String v : values) if (v != null && !v.isBlank()) return v;
        return null;
    }

    public record ResolvedCredentials(String username, String password,
                                      String domain, CredentialSource source,
                                      Long userOpcId) {}
    public enum CredentialSource { USER_OPC, LEGACY }
}