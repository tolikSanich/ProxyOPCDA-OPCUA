package com.opcproxy.opcda.async;

import com.opcproxy.opcda.OpcDaClient;
import com.opcproxy.opcda.credentials.ConnectionCredentialsResolver;
import com.opcproxy.persistence.entity.OpcDaConnection;
import com.opcproxy.persistence.repository.OpcDaConnectionUserOpcRepository;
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
    /** Q-12: фиксация результата теста в метаданных привязки (last_verified_at/status). */
    private final OpcDaConnectionUserOpcRepository bindingRepository;

    public CompletableFuture<TestResult> testAsync(OpcDaConnection connection) {
        Long id = Objects.requireNonNullElse(connection.getId(), -1L);
        return executor.submitExclusive(id, "test-connection", () -> {
            OpcDaClient client = new OpcDaClient(connection, tagRegistry,
                    credentialsResolver, null);
            try {
                client.connect();
                boolean alive = client.checkAlive();
                client.disconnect();
                recordVerifyResult(connection.getId(), alive);        // Q-12
                return alive
                        ? TestResult.success("Подключение успешно установлено")
                        : TestResult.failure("Сервер подключился, но health-check не прошёл");
            } catch (Exception e) {
                try {
                    client.disconnect();
                } catch (Exception ignore) { /* уже развалилось */ }
                recordVerifyResult(connection.getId(), false);        // Q-12
                return TestResult.failure(translateConnectError(e));
            }
        });
    }
    /**
     * Q-12: результат теста — в метаданные привязки (entity-комментарий
     * «пишутся Test-сервисом и tryConnect»). Записываем ТОЛЬКО когда тестируется
     * существующее подключение с id (временные probe-копии с id=null игнорируем).
     */
    private void recordVerifyResult(Long connectionId, boolean ok) {
        if (connectionId == null) return;
        try {
            bindingRepository.findByConnectionId(connectionId).ifPresent(b -> {
                b.setLastVerifiedAt(java.time.LocalDateTime.now());
                b.setLastVerifyStatus(ok
                        ? com.opcproxy.persistence.entity.OpcDaConnectionUserOpc.VerifyStatus.OK
                        : com.opcproxy.persistence.entity.OpcDaConnectionUserOpc.VerifyStatus.FAILED);
                bindingRepository.save(b);
            });
        } catch (Exception e) {
            // метаданные — не критичны: тест не должен падать из-за них
            org.slf4j.LoggerFactory.getLogger(ConnectionTestService.class)
                    .debug("recordVerifyResult({}) failed: {}", connectionId, e.getMessage());
        }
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



    public record TestResult(boolean success, String message) {
        public static TestResult success(String msg) {
            return new TestResult(true, msg);
        }

        public static TestResult failure(String msg) {
            return new TestResult(false, msg);
        }
    }
    /** P0-фикс: превращаем сырые DCOM/SMB-ошибки в человекочитаемую диагностику. */

    private static String translateConnectError(Throwable e) {
        String msg = e.getMessage() == null ? "" : e.getMessage();
        if (msg.contains("0xC0000001") || msg.contains("0xC0000002")) {
            return "Удалённый хост не отвечает (0xC0000001/STATUS_UNSUCCESSFUL, " +
                    "обычно таймаут). Проверьте: ping <host>, порт 135 (RPC Endpoint Mapper), " +
                    "диапазон 1024–65535 для DCOM, отсутствие блокировки файрволом. " +
                    "Оригинал: " + msg;
        }
        if (msg.contains("0x800706BA")) {
            return "RPC-сервер недоступен на <host>. Служба RPC (RpcSs) не запущена " +
                    "или блокируется файрволом. Оригинал: " + msg;
        }
        if (msg.contains("0x80070005") || msg.contains("Access is denied")) {
            return "DCOM Access Denied: проверьте права учётки (domain\\user) в dcomcnfg → " +
                    "My Computer → COM Security → Access/Launch Permissions. Оригинал: " + msg;
        }
        if (msg.contains("0x80040154") || msg.contains("Class not registered")) {
            return "ProgID/CLSID не зарегистрирован на удалённом хосте. " +
                    "Укажите ProgID\\{CLSID} вручную. Оригинал: " + msg;
        }
        if (msg.contains("getDualStringArrayForOxid")) {
            return "Сервер вернул неполный DCOM-ответ активации (типично для DeltaV/" +
                    "Honeywell). Укажите ProgID\\{CLSID} вместо ProgID. Оригинал: " + msg;
        }
        if (msg.contains("0x8001FFFF")) {
            return "DCOM internal error: проверьте java.net.preferIPv4Stack=true " +
                    "и доступность резолва хоста. Оригинал: " + msg;
        }
        return msg;
    }
}