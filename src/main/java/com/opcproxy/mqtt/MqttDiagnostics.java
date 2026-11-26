package com.opcproxy.mqtt;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.List;
import java.util.Map;

/**
 * Диагностика MQTT: почему publisher не подключается.
 *
 * <p>Разделяет три причины, которые в логе выглядят одинаково
 * («broker недоступен, повторит watchdog»):
 * publisher выключен, встроенный брокер выключен, порт не слушает.
 * Настройки читаются из БД поверх yml — как это делает MqttSettingsApplier.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MqttDiagnostics {

    private final MqttProperties props;
    private final MqttPublisherService publisher;
    private final JdbcTemplate jdbc;
    private final Environment env;

    @Scheduled(initialDelay = 15_000, fixedDelay = 60_000)
    public void report() {
        try {
            boolean pubEnabled = props.isEnabled();
            boolean embedded = props.getEmbedded() != null && props.getEmbedded().isEnabled();
            boolean connected = publisher.isConnected();

            String url = setting("mqtt.brokerUrl",
                    env.getProperty("app.mqtt.broker-url", "tcp://localhost:1883"));
            String host = hostOf(url);
            int port = portOf(url);
            boolean listening = listening(host, port);

            Integer pubTags = jdbc.queryForObject(
                    "SELECT count(*) FROM tag WHERE publish_mqtt AND enabled", Integer.class);

            log.info("MQTT-DIAG: publisher.enabled={} | embedded.enabled={} | broker={} "
                            + "| порт {}:{} слушает={} | publisher.connected={} | тегов publishMqtt={}",
                    pubEnabled, embedded, url, host, port, listening, connected, pubTags);

            if (!pubEnabled) {
                log.warn("MQTT-DIAG: publisher выключен — включите app.mqtt.enabled / Settings → MQTT");
            } else if (connected) {
                if (pubTags != null && pubTags == 0) {
                    log.warn("MQTT-DIAG: брокер доступен, но ни один тег не публикуется — "
                            + "включите «Publish to MQTT» у тегов (группа G приёмки не проверяема)");
                }
            } else if (!listening) {
                if (embedded) {
                    log.error("MQTT-DIAG: встроенный брокер включён, но порт {}:{} не слушает — "
                            + "bind не удался. Ищите ERROR EmbeddedMqttBrokerService в логе старта "
                            + "(чаще всего порт занят внешним Mosquitto).", host, port);
                } else {
                    log.warn("MQTT-DIAG: встроенный брокер выключен, внешнего на {}:{} нет. "
                            + "Включите app.mqtt.embedded.enabled=true либо укажите адрес "
                            + "работающего брокера в Settings → MQTT.", host, port);
                }
            } else {
                log.warn("MQTT-DIAG: порт слушает, но publisher не подключён — "
                        + "проверьте учётные данные/clientId и лог Paho на уровне DEBUG");
            }
        } catch (Exception e) {
            log.warn("MQTT-DIAG failed: {}", e.getMessage());
        }
    }

    /** БД поверх yml — тот же приоритет, что у MqttSettingsApplier. */
    private String setting(String key, String def) {
        try {
            List<String> r = jdbc.queryForList(
                    "SELECT value FROM system_setting WHERE key = ?", String.class, key);
            return r.isEmpty() ? def : r.get(0);
        } catch (Exception e) {
            return def;
        }
    }

    private static boolean listening(String host, int port) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, port), 1200);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static String hostOf(String url) {
        String s = url == null ? "" : url.trim();
        int i = s.indexOf("://");
        if (i >= 0) s = s.substring(i + 3);
        int colon = s.lastIndexOf(':');
        return colon > 0 ? s.substring(0, colon) : (s.isEmpty() ? "localhost" : s);
    }

    private static int portOf(String url) {
        String s = url == null ? "" : url.trim();
        int colon = s.lastIndexOf(':');
        if (colon > 0) {
            try { return Integer.parseInt(s.substring(colon + 1)); } catch (Exception ignore) { }
        }
        return 1883;
    }
}