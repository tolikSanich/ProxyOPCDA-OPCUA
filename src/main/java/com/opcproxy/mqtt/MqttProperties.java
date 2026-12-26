package com.opcproxy.mqtt;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Data
@Component
@ConfigurationProperties(prefix = "app.mqtt")
public class MqttProperties {

    private boolean enabled = false;
    private String broker = "tcp://localhost:1883";
    private String clientId = "opc-da-ua-proxy";
    private String username;
    private String password;
    private String baseTopic = "gateway/default";
    private int qos = 1;
    private boolean retain = false;

    // Batch-публикация (ТЗ §5.6)
    private int batchIntervalMs = 100;
    private int batchSize = 50;

    // Буферизация при обрыве связи
    private int bufferCapacity = 10000;

    // Интервал проверки конфигурации
    private int configRefreshMs = 5000;

    private Embedded embedded = new Embedded();

    /** TLS публикатора (ТЗ §5.10). Активируется схемой адреса ssl:// / mqtts://. */
    private Tls tls = new Tls();

    public boolean isValid() {
        return broker != null && !broker.isBlank()
                && baseTopic != null && !baseTopic.isBlank();
    }

    /**
     * Встроенный Moquette-брокер — стендовая фича. ПРОД — внешний брокер.
     */
    @Data
    public static class Embedded {
        private boolean enabled = false;
        private int port = 1883;
        /** 127.0.0.1 — только локальные клиенты; 0.0.0.0 при анонимном доступе в проде ЗАПРЕЩЕНО. */
        private String bindAddress = "127.0.0.1";
        private boolean requireAuth = false;
        /**
         * Каталог персистентности встроенного брокера (сессии, подписки, retained).
         * Пусто null → "data" в корне рабочего каталога шлюза.
         * Потребляется EmbeddedMqttBrokerService при старте Moquette.
         */
        private String dataPath = "data";
    }

    /**
     * TLS-параметры клиента. Пути — к файлам PKCS12/JKS на диске шлюза.
     * Пароли хранилищ в проде задаются переменными окружения, не в yml.
     */
    @Data
    public static class Tls {
        /** TLS-протокол: "TLS" (согласует максимум), либо "TLSv1.2" / "TLSv1.3". */
        private String protocol = "TLS";
        /** Truststore с CA брокера; пусто = системные доверенные CA. */
        private String trustStore;
        private String trustStorePassword;
        private String trustStoreType = "PKCS12";
        /** Keystore клиентского сертификата (mTLS); пусто = без клиентского сертификата. */
        private String keyStore;
        private String keyStorePassword;
        private String keyStoreType = "PKCS12";
        /** Проверка имени хоста в сертификате брокера. */
        private boolean verifyHostname = true;
        /** СТЕНД: отключить проверку цепочки и имени. В проде — false. */
        private boolean insecureSkipVerify = false;
    }
}