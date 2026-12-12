package com.opcproxy.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import java.util.List;

/**
 * Конфигурация OPC UA-сервера (ТЗ §5.6).
 * P1-5: поля username/password переименованы из opcUaUsername/opcUaPassword —
 * теперь ключи yml app.opcua.username / app.opcua.password реально биндятся.
 * Поверх yml при старте мержится system_setting/opcua (UaSettingsApplier).
 */
@Data
@Configuration
@ConfigurationProperties(prefix = "app.opcua")
public class OpcUaConfig {
    private int port = 4840;
    private String hostname = "localhost";
    private String applicationName = "OPC DA-UA Proxy";
    private String applicationUri = "urn:opcproxy:ua:application";
    private String namespaceUri = "urn:opcproxy:ua";
    private int minPublishingIntervalMs = 100;

    /** true = «Доверять всем» (небезопасно, для стенда). */
    private boolean trustAllClients = true;

    private int defaultSamplingIntervalMs = 1000;

    /** Политики защищённых endpoint'ов (None добавляется всегда в менеджере). */
    private List<String> enabledPolicies = List.of("Basic256Sha256");

    /**
     * Режимы сообщений для защищённых политик: Sign и/или SignAndEncrypt.
     * Для каждой включённой политики создаётся endpoint на каждый режим —
     * клиенты со старыми стеками (только Sign) тоже смогут подключиться.
     */
    private List<String> securityModes = List.of("Sign", "SignAndEncrypt");

    private String trustStoreDir = "pki/trusted";
    private String rejectedStoreDir = "pki/rejected";

    /** Разрешить анонимный доступ. */
    private boolean allowAnonymous = true;

    /** Логин UA-аутентификации (когда анонимный доступ отключён). */
    private String username;

    /** Пароль UA-аутентификации; источник — env/yml или ENC из БД (applier). */
    private String password;

    /** Название корневого узла (аналог "Configuration" в arOPC). */
    private String rootNodeName = "Configuration";

    /** P1-adj: дефолтный sampling interval для виртуальных _status узлов (ТЗ §5.6). */
    private double statusSamplingIntervalMs = 1000.0;

    /** Путь к файлу сертификата (опционально). */
    private String certificatePath;

    /** Путь к приватному ключу (опционально). */
    private String privateKeyPath;
}