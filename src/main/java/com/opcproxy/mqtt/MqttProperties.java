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

    private long publishIntervalMs = 0;
    /**
     * Проверка валидности конфигурации.
     */
    public boolean isValid() {
        return broker != null && !broker.isBlank()
                && baseTopic != null && !baseTopic.isBlank();
    }
}