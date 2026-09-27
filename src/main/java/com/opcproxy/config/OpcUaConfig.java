package com.opcproxy.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import java.util.List;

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

    /** true = «Доверять всем» — принимать любые клиентские сертификаты (небезопасно, для стенда). */
    private boolean trustAllClients = true;

    private int defaultSamplingIntervalMs = 1000;

    /** Политики безопасности защищённых endpoint'ов (аналог чек-боксов arOPC). */
    private List<String> enabledPolicies = List.of("None");

    private String trustStoreDir = "pki/trusted";
    private String rejectedStoreDir = "pki/rejected";

    // НОВЫЕ ПОЛЯ: Аутентификация (по подобию arOPC)
    /** Разрешить анонимный доступ (аналог чекбокса "Анонимный" в arOPC). */
    private boolean allowAnonymous = true;

    /** Имя пользователя для аутентификации (если анонимный доступ отключён). */
    private String opcUaUsername;

    /** Пароль для аутентификации (если анонимный доступ отключён). */
    private String opcUaPassword;

    /** Название корневого узла (аналог "Configuration" в arOPC). */
    private String rootNodeName = "Configuration";

    /** Путь к файлу сертификата (опционально, аналог поля "Сертификаты"). */
    private String certificatePath;

    /** Путь к приватному ключу (опционально). */
    private String privateKeyPath;
}