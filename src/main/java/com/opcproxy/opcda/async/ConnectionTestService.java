package com.opcproxy.opcda.async;

import com.opcproxy.opcda.ConnectionState;
import com.opcproxy.opcda.OpcDaClient;
import com.opcproxy.opcda.credentials.ConnectionCredentialsResolver;
import com.opcproxy.persistence.entity.OpcDaConnection;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * Асинхронная проверка подключения (ТЗ 4.2 §6.4).
 * <p>
 * Этап 1: креды — через ConnectionCredentialsResolver. Семантика:
 * - подключение с привязкой  -> тестируются СПРАВОЧНЫЕ учётки (override -> UserOpc);
 * - без привязки / id == null -> legacy-поля временной копии (введённый plaintext
 * шифруется encrypt'ом; пусто у существующего -> старый пароль из БД).
 * publisher = null: состояния тестового клиента не сбивают UI/UA-статусы.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ConnectionTestService {

    private final ConnectionCredentialsResolver credentialsResolver;
    private final com.opcproxy.tags.TagRegistry tagRegistry;
    private final OpcDaExecutorService executor;

    public CompletableFuture<TestResult> testAsync(OpcDaConnection connection) {
        Long id = Objects.requireNonNullElse(connection.getId(), -1L);
        return executor.submitExclusive(id, "test-connection", () -> {
            OpcDaClient client = new OpcDaClient(connection, tagRegistry,
                    credentialsResolver, null);
            try {
                client.connect();
                boolean alive = client.checkAlive();
                client.disconnect();
                return alive
                        ? TestResult.success("Подключение успешно установлено")
                        : TestResult.failure("Сервер подключился, но health-check не прошёл");
            } catch (Exception e) {
                try {
                    client.disconnect();
                } catch (Exception ignore) { /* уже развалилось */ }
                return TestResult.failure(friendlyError(e));
            }
        });
    }

    /**
     * Тест несохранённого подключения: plaintext шифруется во временную копию.
     * id НЕ переносим для случая нового подключения (null -> резолвер сразу legacy);
     * для существующего id сохраняем — при живой привязке тестируются справочные учётки.
     */
    public CompletableFuture<TestResult> testAsyncWithPlainPassword(
            OpcDaConnection connection, String plainPassword) {
        OpcDaConnection tmp = new OpcDaConnection();
        tmp.setId(connection.getId());
        tmp.setName(connection.getName());
        tmp.setHost(connection.getHost());
        tmp.setProgIdOrClsid(connection.getProgIdOrClsid());
        tmp.setDomain(connection.getDomain());
        tmp.setUsername(connection.getUsername());
        tmp.setPasswordEncrypted(plainPassword != null && !plainPassword.isBlank()
                ? null : connection.getPasswordEncrypted());
        // Для plaintext: положим его как «legacy» напрямую — резолвер не шифрует вход,
        // поэтому используем канал testAsync с уже готовой entity ниже.
        if (plainPassword != null && !plainPassword.isBlank()) {
            // Обходим decrypt резолвера: временная entity без id => legacy-ветка
            // ожидает ENC(...). Проще и честнее — отдельный метод резолвера:
            return testAsync(withPlainLegacy(tmp, plainPassword));
        }
        return testAsync(tmp);
    }

    /**
     * Временная entity c plaintext-паролем и id=null: резолвер уйдёт в legacy,
     * где decrypt(plaintext) вернёт plaintext (PasswordCipher.decrypt проходит
     * не-ENC значения как legacy-plaintext с WARN — допустимо для теста).
     */
    private OpcDaConnection withPlainLegacy(OpcDaConnection src, String plain) {
        src.setId(null);
        src.setPasswordEncrypted(plain);
        return src;
    }

    /**
     * Человекочитаемая диагностика DCOM (ТЗ 4.2 §6.4; серверная сторона -> код).
     */
    private String friendlyError(Exception e) {
        String msg = e.getMessage();
        if (msg == null) return "Неизвестная ошибка: " + e.getClass().getSimpleName();
        if (msg.contains("0xC0000001") || msg.contains("SmbException") || msg.contains("Connection reset"))
            return "Ошибка DCOM/SMB: проверьте IP (не localhost), логин/пароль Windows и права DCOM (dcomcnfg).";
        if (msg.contains("Class not registered"))
            return "ProgID/CLSID не найден в реестре Windows. Укажите CLSID: ProgID\\{CLSID}.";
        if (msg.contains("Access is denied") || msg.contains("0x80070005"))
            return "Ошибка доступа: проверьте учётку (DOMAIN\\user), пароль и права DCOM.";
        if (msg.contains("TimeoutException") || msg.contains("превысила") || msg.contains("TIMEOUT"))
            return "Таймаут подключения (20 с). Проверьте доступность хоста/файрвол.";
        return "Ошибка подключения: " + msg;
    }

    public record TestResult(boolean success, String message) {
        public static TestResult success(String msg) {
            return new TestResult(true, msg);
        }

        public static TestResult failure(String msg) {
            return new TestResult(false, msg);
        }
    }
}