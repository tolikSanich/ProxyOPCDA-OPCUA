// src/main/java/com/opcproxy/rest/MqttApiController.java
package com.opcproxy.rest;

import com.opcproxy.mqtt.MqttMetrics;
import com.opcproxy.mqtt.MqttPublisherService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * REST API для мониторинга MQTT (ТЗ §5.6, §5.9.3).
 */
@Tag(name = "MQTT API", description = "Мониторинг и управление MQTT")
@RestController
@RequestMapping("/api/v1/mqtt")
@RequiredArgsConstructor
public class MqttApiController {

    private final MqttPublisherService mqttPublisherService;
    private final MqttMetrics mqttMetrics;

    @Operation(summary = "Получить текущий статус и статистику MQTT")
    @GetMapping("/status")
    public Map<String, Object> getStatus() {
        return Map.of(
                "connected", mqttPublisherService.isConnected(),
                "statistics", mqttMetrics.getStatistics()
        );
    }
}