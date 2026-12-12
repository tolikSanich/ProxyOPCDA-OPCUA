package com.opcproxy.opcua;

import com.opcproxy.config.OpcUaConfig;
import com.opcproxy.security.PasswordCipher;
import com.opcproxy.ui.services.SettingsService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Применение настроек OPC UA из БД (секция "opcua") поверх OpcUaConfig
 * (ТЗ §5.6). Вариант 1 (apply-on-restart): вызывается в doStart() ДО конфига.
 * Приоритет: system_setting (БД) > application.yml > дефолты.
 * Пароль — ENC(...) в БД (решение заказчика от 29.09), расшифровка — только в память.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class UaSettingsApplier {

    private static final String SECTION = "opcua";

    /** Нормализованные имена политик, РЕАЛЬНО поддерживаемых Milo (источник — enum). */
    private static final Set<String> KNOWN_POLICIES = Arrays.stream(SecurityPolicy.values())
            .map(p -> normalize(p.name()))
            .collect(Collectors.toUnmodifiableSet());

    private final SettingsService settingsService;
    private final PasswordCipher passwordCipher;

    public void applyFromDb(OpcUaConfig config) {
        Map<String, String> s = settingsService.getSettings(SECTION);
        if (s.isEmpty()) return;

        ifPresent(s, "port", v -> config.setPort(parseInt(v, config.getPort())));
        ifPresent(s, "hostname", config::setHostname);
        ifPresent(s, "trustAllClients", v -> config.setTrustAllClients(Boolean.parseBoolean(v)));
        ifPresent(s, "allowAnonymous", v -> config.setAllowAnonymous(Boolean.parseBoolean(v)));
        ifPresent(s, "rootNodeName", config::setRootNodeName);
        ifPresent(s, "defaultSamplingIntervalMs",
                v -> config.setDefaultSamplingIntervalMs(parseInt(v, config.getDefaultSamplingIntervalMs())));

        // P0-фикс старта: санитизация политик. Неизвестное имя раньше долетало
        // до SecurityPolicy.valueOf() и валило приложение; теперь — WARN + пропуск.
        String policiesRaw = s.get("enabledPolicies");
        if (policiesRaw != null && !policiesRaw.isBlank()) {
            List<String> known = new ArrayList<>();
            List<String> skipped = new ArrayList<>();
            for (String raw : policiesRaw.split(",")) {
                String name = raw.trim();
                if (name.isEmpty()) continue;
                if (KNOWN_POLICIES.contains(normalize(name))) known.add(name);
                else skipped.add(name);
            }
            if (!known.isEmpty()) config.setEnabledPolicies(known);
            if (!skipped.isEmpty()) {
                log.warn("OPC UA: политики из БД не поддерживаются Milo, пропущены: {} "
                        + "(доступный список — Settings → OPC UA)", skipped);
            }
        }

        // Режимы сообщений (Sign / SignAndEncrypt) для защищённых политик.
        // Пустое значение в БД = дефолт конфига (оба режима).
        String modesRaw = s.get("securityModes");
        if (modesRaw != null && !modesRaw.isBlank()) {
            List<String> modes = Arrays.stream(modesRaw.split(","))
                    .map(String::trim)
                    .filter(v -> !v.isEmpty())
                    .toList();
            if (!modes.isEmpty()) config.setSecurityModes(modes);
        }

        // Логин/пароль: оба варианта ключей (новый "username" и исторический
        // "opcUaUsername") — безболезненная миграция
        ifPresent(s, "username",      config::setUsername);
        ifPresent(s, "opcUaUsername", config::setUsername);
        ifPresent(s, "password",      v -> config.setPassword(passwordCipher.decrypt(v)));
        ifPresent(s, "opcUaPassword", v -> config.setPassword(passwordCipher.decrypt(v)));

        log.info("OPC UA: настройки из БД применены (port={}, hostname={}, policies={}, anonymous={})",
                config.getPort(), config.getHostname(), config.getEnabledPolicies(),
                config.isAllowAnonymous());
    }

    private void ifPresent(Map<String, String> s, String key, java.util.function.Consumer<String> setter) {
        String v = s.get(key);
        if (v != null && !v.isBlank()) setter.accept(v.trim());
    }

    private int parseInt(String v, int fallback) {
        try { return Integer.parseInt(v); } catch (NumberFormatException e) { return fallback; }
    }

    private static String normalize(String s) {
        return s == null ? "" : s.replace("_", "").trim().toLowerCase(Locale.ROOT);
    }
}