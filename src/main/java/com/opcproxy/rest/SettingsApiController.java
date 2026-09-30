package com.opcproxy.rest;

import com.opcproxy.ui.services.SettingsService;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.annotation.security.RolesAllowed;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * REST API настроек (ТЗ §5.9.3).
 * P0-4: только ADMIN (изменение конфигурации шлюза); секретные ключи
 * (пароли) в GET всегда маскируются — plaintext/ENC не покидают сервер.
 */
@Slf4j
@io.swagger.v3.oas.annotations.tags.Tag(name = "Settings API",
        description = "Управление настройками системы (ТЗ §5.9.3)")
@RestController
@RequestMapping("/api/v1/settings")
@RequiredArgsConstructor
@RolesAllowed("ADMIN")
public class SettingsApiController {

    /** Ключи, которые НИКОГДА не отдаются через REST. */
    private static final Set<String> SECRET_KEYS = Set.of("password", "opcUaPassword");

    private final SettingsService settingsService;

    @Operation(summary = "Получить настройки секции (секреты замаскированы)")
    @GetMapping("/{section}")
    public ResponseEntity<Map<String, String>> getSettings(@PathVariable String section) {
        Map<String, String> settings = switch (section.toLowerCase()) {
            case "opcua" -> new HashMap<>(settingsService.getOpcUaSettings());
            case "mqtt"  -> new HashMap<>(settingsService.getMqttSettings());
            case "opcda" -> new HashMap<>(settingsService.getOpcDaSettings());
            default      -> new HashMap<>(settingsService.getSettings(section));
        };
        settings.replaceAll((k, v) -> SECRET_KEYS.contains(k) ? "••••••••" : v);
        return ResponseEntity.ok(settings);
    }

    @Operation(summary = "Сохранить настройки секции (секретные ключи запрещены)")
    @PutMapping("/{section}")
    public ResponseEntity<Void> saveSettings(@PathVariable String section,
                                             @RequestBody Map<String, String> settings) {
        var secrets = settings.keySet().stream().filter(SECRET_KEYS::contains).toList();
        if (!secrets.isEmpty()) {
            // Решение заказчика 29.09: секреты задаются ТОЛЬКО через UI —
            // там ENC-шифрование на месте (ТЗ §5.10), plaintext не оседает в логах интеграторов
            throw new IllegalArgumentException(
                    "Секретные ключи настраиваются только через UI (шифрование ENC): " + secrets);
        }
        settingsService.saveSettings(section, settings);
        return ResponseEntity.ok().build();
    }

    @Operation(summary = "Удалить настройку (секретные ключи запрещены)")
    @DeleteMapping("/{section}/{key}")
    public ResponseEntity<Void> deleteSetting(@PathVariable String section,
                                              @PathVariable String key) {
        if (SECRET_KEYS.contains(key)) {
            throw new IllegalArgumentException("Секретный ключ '" + key + "' управляется только через UI");
        }
        settingsService.deleteSetting(section + "." + key);
        return ResponseEntity.noContent().build();
    }
}