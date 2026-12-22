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

    /**
     * Проверка валидности конфигурации.
     */
    public boolean isValid() {
        return broker != null && !broker.isBlank()
                && baseTopic != null && !baseTopic.isBlank();
    }

    /**
     * Встроенный Moquette-брокер — стендовая фича (ТЗ §5.8: публикация MQTT
     * должна проверяться без инфраструктурных зависимостей). ПРОД — внешний брокер.
     */


    @Data
    public static class Embedded {
        private boolean enabled = false;
        private int port = 1883;
        /** 127.0.0.1 — только локальные клиенты. 0.0.0.0 = доступ по сети:
         *  при анонимном доступе для прода ЗАПРЕЩЕНО (ТЗ §5.10). */
        private String bindAddress = "127.0.0.1";
        /**
         * Фича B (ТЗ §5.10 для embedded): требовать у клиентов логин/пароль
         * ПУБЛИКАТОРА (app.mqtt.username/password — расшифрованный ENC в памяти).
         * false => allow_anonymous=true. Если включён, а креды публикатора не
         * заданы — брокер НЕ стартует (fail-closed, как ACL Moquette).
         */
        private boolean requireAuth = false;

        /**
         * Каталог H2-хранилища Moquette (сессии/подписки/retained).
         * Moquette по умолчанию берёт "data" относительно CWD — шлюз и тесты
         * писали в один файл и ловили "The file is locked". Тест подставляет
         * свой временный каталог, прод может указать отдельный var-путь.
         */
        private String dataPath = "data";
    }

}