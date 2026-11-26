package com.opcproxy.opcda.credentials;

import com.opcproxy.security.PasswordCipher;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Этап 9: перенос legacy-кредов из {@code opc_da_connection} в
 * {@code user_opc} + {@code opc_da_connection_user_opc}.
 *
 * <p>Правила:
 * <ul>
 *   <li>шифротекст переносится дословно — ключ {@link PasswordCipher} тот же,
 *       расшифровка выполняется только для проверки валидности;</li>
 *   <li>существующая учётка (username, domain, OPC_DA) переиспользуется;
 *       если её пароль отличается — он кладётся в
 *       {@code password_override_encrypted} привязки, общая учётка не меняется;</li>
 *   <li>исходные значения сохраняются в {@code legacy_credential_backup}
 *       и только затем очищаются в подключении;</li>
 *   <li>идемпотентно: повторный запуск не создаёт дублей.</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LegacyCredentialsMigrationService {

    private final JdbcTemplate jdbc;
    private final PasswordCipher passwordCipher;
    /** После V3 колонок нет — сервис становится no-op, а не падает. */
    private volatile Boolean legacyColumnsPresent;
    public record Plan(long connectionId, String connectionName, String username, String domain,
                       Long userId, boolean userExists, boolean passwordDiffers,
                       Long bindingId, String action, String problem) {}

    public record Result(int total, int migrated, int skipped, int errors, List<String> messages) {}

    /** Dry-run: что будет сделано, без записи. */
    public List<Plan> analyze() {
        if (!legacyColumns()) {
            log.info("Этап 9: колонки legacy-кредов удалены — перенос не требуется");
            return List.of();
        }
        List<Plan> out = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList(
                "SELECT id, name, username, domain, password_encrypted "
                        + "FROM opc_da_connection ORDER BY id")) {

            long id = ((Number) r.get("id")).longValue();
            String name = str(r.get("name"));
            String user = str(r.get("username"));
            String enc = str(r.get("password_encrypted"));
            String domain = str(r.get("domain"));

            if (user.isBlank() && enc.isBlank()) continue;   // уже чисто

            Long bindingId = queryId(
                    "SELECT id FROM opc_da_connection_user_opc WHERE opc_da_connection_id = ?", id);

            if (user.isBlank() || enc.isBlank()) {
                out.add(new Plan(id, name, user, domain, null, false, false, bindingId,
                        bindingId != null ? "CLEAR_ONLY" : "MANUAL",
                        "Заполнено только одно поле legacy-кредов — перенос невозможен"));
                continue;
            }

            String plain;
            try {
                plain = passwordCipher.decrypt(enc);
            } catch (Exception e) {
                out.add(new Plan(id, name, user, domain, null, false, false, bindingId,
                        "ERROR", "Шифротекст не расшифровывается: " + e.getMessage()));
                continue;
            }
            if (plain == null || plain.isBlank()) {
                out.add(new Plan(id, name, user, domain, null, false, false, bindingId,
                        "ERROR", "После расшифровки пароль пуст"));
                continue;
            }

            Map<String, Object> existing = queryRow(
                    "SELECT id, password_encrypted FROM user_opc "
                            + "WHERE username = ? AND domain = ? AND server_type = 'OPC_DA'",
                    user, domain);
            Long userId = existing == null ? null : ((Number) existing.get("id")).longValue();
            boolean differs = existing != null && !enc.equals(str(existing.get("password_encrypted")));

            String action = bindingId != null ? "CLEAR_ONLY"
                    : userId != null ? (differs ? "BIND_WITH_OVERRIDE" : "BIND_EXISTING")
                    : "CREATE_USER_AND_BIND";

            out.add(new Plan(id, name, user, domain, userId, userId != null, differs,
                    bindingId, action, ""));
        }
        return out;
    }
    private boolean legacyColumns() {
        Boolean p = legacyColumnsPresent;
        if (p == null) {
            try {
                legacyColumnsPresent = p = !jdbc.queryForList(
                        "SELECT 1 FROM information_schema.columns "
                                + "WHERE table_name = 'opc_da_connection' AND column_name = 'username'",
                        Integer.class).isEmpty();
            } catch (Exception e) {
                legacyColumnsPresent = p = Boolean.FALSE;
            }
        }
        return p;
    }
    /** Перенос. Одна транзакция на весь прогон — либо всё, либо ничего. */
    @Transactional
    public Result migrate(String actor) {
        List<Plan> plans = analyze();
        if (plans.isEmpty() && !legacyColumns()) {
            return new Result(0, 0, 0, 0,
                    List.of("Этап 9 завершён: колонки username/password_encrypted удалены из opc_da_connection"));
        }
        List<String> msg = new ArrayList<>();
        int migrated = 0, skipped = 0, errors = 0;
        String by = actor == null || actor.isBlank() ? "migration" : actor;

        for (Plan p : plans) {
            if ("ERROR".equals(p.action()) || "MANUAL".equals(p.action())) {
                errors++;
                msg.add("✗ " + p.connectionName() + ": " + p.problem());
                continue;
            }
            try {
                Long userId = p.userId();
                Long bindingId = p.bindingId();
                String enc = scalar("SELECT password_encrypted FROM opc_da_connection WHERE id = ?",
                        p.connectionId());
                String legacyUser = scalar("SELECT username FROM opc_da_connection WHERE id = ?",
                        p.connectionId());
                String legacyDomain = scalar("SELECT domain FROM opc_da_connection WHERE id = ?",
                        p.connectionId());

                if (userId == null) {
                    userId = jdbc.queryForObject(
                            "INSERT INTO user_opc(username, domain, server_type, password_encrypted, "
                                    + "enabled, version, description, created_at, created_by, updated_at, updated_by) "
                                    + "VALUES (?, ?, 'OPC_DA', ?, true, 0, ?, now(), ?, now(), ?) RETURNING id",
                            Long.class, legacyUser, legacyDomain, enc,
                            "Перенос из подключения " + p.connectionName(), by, by);
                    msg.add("+ учётка user_opc id=" + userId + " (" + legacyUser + "@" + legacyDomain + ")");
                }

                if (bindingId == null) {
                    String override = p.passwordDiffers() ? enc : null;
                    bindingId = jdbc.queryForObject(
                            "INSERT INTO opc_da_connection_user_opc(opc_da_connection_id, user_opc_id, "
                                    + "password_override_encrypted, notes, last_verify_status, "
                                    + "created_at, created_by, updated_at, updated_by) "
                                    + "VALUES (?, ?, ?, ?, 'UNKNOWN', now(), ?, now(), ?) RETURNING id",
                            Long.class, p.connectionId(), userId, override,
                            "Этап 9: перенос legacy-кредов", by, by);
                    msg.add("+ привязка id=" + bindingId + " → подключение " + p.connectionName()
                            + (override != null ? " (пароль в override)" : ""));
                }

                jdbc.update("INSERT INTO legacy_credential_backup(connection_id, connection_name, "
                                + "username, password_encrypted, domain, user_opc_id, binding_id, migrated_by) "
                                + "VALUES (?,?,?,?,?,?,?,?) ON CONFLICT (connection_id) DO NOTHING",
                        p.connectionId(), p.connectionName(), legacyUser, enc, legacyDomain,
                        userId, bindingId, by);

                jdbc.update("UPDATE opc_da_connection SET username = NULL, password_encrypted = NULL, "
                        + "updated_at = now() WHERE id = ?", p.connectionId());

                migrated++;
                msg.add("✓ " + p.connectionName() + ": legacy-креды очищены (бэкап сохранён)");
            } catch (Exception e) {
                errors++;
                msg.add("✗ " + p.connectionName() + ": " + e.getMessage());
                log.warn("Этап 9: перенос подключения {} не удался", p.connectionName(), e);
                throw new IllegalStateException("Перенос прерван на '" + p.connectionName()
                        + "': " + e.getMessage(), e);   // откат всей транзакции
            }
        }
        skipped = (int) plans.stream().filter(p -> "CLEAR_ONLY".equals(p.action())).count();
        log.info("Этап 9: планов={}, перенесено={}, ошибок={}", plans.size(), migrated, errors);
        return new Result(plans.size(), migrated, skipped, errors, msg);
    }

    /** Откат одного подключения из бэкапа. */
    @Transactional
    public boolean rollback(long connectionId) {
        if (!legacyColumns()) {
            log.warn("Этап 9: откат невозможен — колонки legacy-кредов удалены. "
                    + "Восстановление только через привязку user_opc.");
            return false;
        }
        Map<String, Object> b = queryRow(
                "SELECT username, password_encrypted FROM legacy_credential_backup WHERE connection_id = ?",
                connectionId);
        if (b == null) return false;
        jdbc.update("UPDATE opc_da_connection SET username = ?, password_encrypted = ?, "
                        + "updated_at = now() WHERE id = ?",
                str(b.get("username")), str(b.get("password_encrypted")), connectionId);
        log.warn("Этап 9: откат legacy-кредов для подключения id={}", connectionId);
        return true;
    }

    // ------------------------------------------------------------------

    private Long queryId(String sql, Object... args) {
        List<Long> r = jdbc.queryForList(sql, Long.class, args);
        return r.isEmpty() ? null : r.get(0);
    }

    private Map<String, Object> queryRow(String sql, Object... args) {
        List<Map<String, Object>> r = jdbc.queryForList(sql, args);
        return r.isEmpty() ? null : r.get(0);
    }

    private String scalar(String sql, Object... args) {
        List<String> r = jdbc.queryForList(sql, String.class, args);
        return r.isEmpty() ? "" : str(r.get(0));
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }
}