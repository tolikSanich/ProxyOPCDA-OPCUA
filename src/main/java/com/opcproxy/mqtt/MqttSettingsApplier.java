package com.opcproxy.mqtt;

import com.opcproxy.security.PasswordCipher;
import com.opcproxy.settings.SettingsService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.Map;

/**
 * Применение настроек MQTT из БД (system_setting, секция "mqtt") к живому бину
 * MqttProperties (ТЗ §5.8: «настройки в Settings; переподключение брокера»).
 *
 * Приоритет источника (P0-1, вариант 1):
 *   system_setting (БД) > application.yml (@ConfigurationProperties) > дефолты кода.
 * Поэтому читаем ТОЛЬКО фактически сохранённые ключи через getSettings("mqtt") —
 * БЕЗ дефолтов getMqttSettings(): иначе кодовые дефолты затирали бы значения yml.
 *
 * Пароль хранится в БД как ENC(...) (PasswordCipher, ТЗ §5.10) и расшифровывается
 * ТОЛЬКО в память MqttProperties для Paho-клиента; в логи/REST не попадает.
 *
 * Зависимость mqtt -> ui.services допустима: прецедент — CsvFormatService
 * (вынос SettingsService в core-пакет — бэклог рефакторинга, см. ТЗ §8).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MqttSettingsApplier {

    private static final String SECTION = "mqtt";

    private final SettingsService settingsService;
    private final PasswordCipher passwordCipher;
    private final MqttProperties props;

    /** Мерж БД поверх текущих значений MqttProperties. Отсутствующий ключ = не трогаем. */
    /** Мерж БД поверх текущих значений MqttProperties. Отсутствующий ключ = не трогаем. */
    public void loadFromDb() {
        Map<String, String> s = settingsService.getSettings(SECTION);
        if (s.isEmpty()) {
            log.debug("MQTT: настроек в БД нет — действуют значения application.yml");
            return;
        }
        ifPresent(s, "enabled",         v -> props.setEnabled(Boolean.parseBoolean(v)));
        ifPresent(s, "broker",          props::setBroker);
        ifPresent(s, "clientId",        props::setClientId);
        ifPresent(s, "username",        props::setUsername);
        ifPresent(s, "password",        v -> props.setPassword(passwordCipher.decrypt(v)));
        ifPresent(s, "baseTopic",       props::setBaseTopic);
        ifPresent(s, "qos",             v -> props.setQos(parseInt(v, props.getQos())));
        ifPresent(s, "retain",          v -> props.setRetain(Boolean.parseBoolean(v)));
        ifPresent(s, "batchSize",       v -> props.setBatchSize(parseInt(v, props.getBatchSize())));
        ifPresent(s, "bufferCapacity",  v -> props.setBufferCapacity(parseInt(v, props.getBufferCapacity())));
        ifPresent(s, "configRefreshMs", v -> props.setConfigRefreshMs(parseInt(v, props.getConfigRefreshMs())));
        ifPresent(s, "embeddedEnabled", v -> props.getEmbedded().setEnabled(Boolean.parseBoolean(v)));
        ifPresent(s, "embeddedPort",    v -> props.getEmbedded().setPort(parseInt(v, props.getEmbedded().getPort())));
        ifPresent(s, "embeddedBindAddress", v -> {
            if (v.matches("^(\\d{1,3}\\.){3}\\d{1,3}$") || "localhost".equalsIgnoreCase(v)) {
                props.getEmbedded().setBindAddress(v);
            } else {
                log.warn("MQTT: некорректный embeddedBindAddress='{}' — оставляю '{}'",
                        v, props.getEmbedded().getBindAddress());
            }
        });
        ifPresent(s, "embeddedBind",    v -> props.getEmbedded().setBindAddress(v));
        ifPresent(s, "embeddedRequireAuth", v -> props.getEmbedded().setRequireAuth(Boolean.parseBoolean(v)));
        // ОГРАНИЧЕНИЕ: batchIntervalMs читается @Scheduled(fixedDelayString) при старте
        // контекста — смена в рантайме подхватится только после рестарта приложения.
        ifPresent(s, "batchIntervalMs", v -> props.setBatchIntervalMs(parseInt(v, props.getBatchIntervalMs())));

        // ---- TLS (ТЗ §5.10): активируется схемой адреса ssl:// / mqtts:// ----
        MqttProperties.Tls tls = props.getTls();
        ifPresent(s, "tlsProtocol",           tls::setProtocol);
        ifPresent(s, "tlsTrustStore",         tls::setTrustStore);
        ifPresent(s, "tlsTrustStorePassword", v -> tls.setTrustStorePassword(passwordCipher.decrypt(v)));
        ifPresent(s, "tlsTrustStoreType",     tls::setTrustStoreType);
        ifPresent(s, "tlsKeyStore",           tls::setKeyStore);
        ifPresent(s, "tlsKeyStorePassword",   v -> tls.setKeyStorePassword(passwordCipher.decrypt(v)));
        ifPresent(s, "tlsKeyStoreType",       tls::setKeyStoreType);
        ifPresent(s, "tlsVerifyHostname",     v -> tls.setVerifyHostname(Boolean.parseBoolean(v)));
        ifPresent(s, "tlsInsecureSkipVerify", v -> tls.setInsecureSkipVerify(Boolean.parseBoolean(v)));
        if (tls.isInsecureSkipVerify()) {
            log.warn("MQTT: tlsInsecureSkipVerify=true из БД — проверка сертификата брокера "
                    + "ОТКЛЮЧЕНА. Для прода снимите флаг (Settings → MQTT / system_setting).");
        }

        log.info("MQTT: настройки из БД применены (enabled={}, broker={}, qos={}, TLS={})",
                props.isEnabled(), props.getBroker(), props.getQos(),
                MqttTlsSupport.isTls(MqttTlsSupport.normalizeUrl(props.getBroker())));
    }

    private void ifPresent(Map<String, String> s, String key, java.util.function.Consumer<String> setter) {
        String v = s.get(key);
        if (v != null && !v.isBlank()) setter.accept(v.trim());
    }

    private int parseInt(String v, int fallback) {
        try { return Integer.parseInt(v); } catch (NumberFormatException e) { return fallback; }
    }
}