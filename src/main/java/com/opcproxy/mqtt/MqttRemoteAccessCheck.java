package com.opcproxy.mqtt;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;

/**
 * Диагностика удалённого доступа к встроенному MQTT-брокеру.
 *
 * <p>Ключевая проверка: порт слушает на 127.0.0.1, но НЕ на LAN-адресе
 * => bindAddress=127.0.0.1, удалённые клиенты не подключатся никогда.
 * Если оба адреса доступны локально, а извне нет — виноват файрвол.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MqttRemoteAccessCheck {

    private final MqttProperties props;
    private final MqttPublisherService publisher;
    private final JdbcTemplate jdbc;
    private final Environment env;

    @Scheduled(initialDelay = 20_000, fixedDelay = 120_000)
    public void report() {
        try {
            int port = resolvePort();
            boolean loopback = reachable("127.0.0.1", port);
            List<String> lan = lanAddresses();
            List<String> lanOk = new ArrayList<>();
            for (String ip : lan) {
                if (reachable(ip, port)) lanOk.add(ip);
            }

            log.info("MQTT-REMOTE: порт={} | 127.0.0.1 доступен={} | LAN-адреса={} | из них доступны={} "
                            + "| publisher.connected={}",
                    port, loopback, lan, lanOk, publisher.isConnected());

            // Все mqtt-настройки из БД — чтобы видеть фактические имена ключей и значения
            try {
                List<Map<String, Object>> rows = jdbc.queryForList(
                        "SELECT key, value FROM system_setting WHERE key LIKE 'mqtt%' ORDER BY key");
                for (Map<String, Object> r : rows) {
                    log.info("MQTT-REMOTE: setting {} = {}", r.get("key"), r.get("value"));
                }
            } catch (Exception ignore) { }

            if (!loopback && lanOk.isEmpty()) {
                log.warn("MQTT-REMOTE: порт {} не слушает никто — брокер не поднят. "
                        + "Ищите в логе старта 'fail-closed' (не заданы username/password publisher'а) "
                        + "или '❌ Встроенный MQTT-брокер НЕ запущен' (порт занят).", port);
            } else if (loopback && lanOk.isEmpty()) {
                log.error("MQTT-REMOTE: брокер слушает ТОЛЬКО петлю. Причина — bindAddress=127.0.0.1. "
                        + "Выставьте 0.0.0.0 (Settings → MQTT / system_setting) и перезапустите брокер. "
                        + "Удалённые клиенты при таком бинде не подключатся.");
            } else {
                log.info("MQTT-REMOTE: брокер доступен на {} — сеть/бинд в порядке. "
                        + "Если удалённый клиент всё равно не подключается: "
                        + "(1) файрвол Windows на профиле Public — правило Inbound TCP {} Allow Any; "
                        + "(2) requireAuth=true — логин/пароль клиента должны совпадать "
                        + "с кредами publisher'а из Settings → MQTT.", lanOk, port);
            }
        } catch (Exception e) {
            log.warn("MQTT-REMOTE check failed: {}", e.getMessage());
        }
    }

    private int resolvePort() {
        String v = setting("mqtt.embedded.port", env.getProperty("app.mqtt.embedded.port", "1883"));
        try { return Integer.parseInt(v.trim()); } catch (Exception e) { return 1883; }
    }

    private String setting(String key, String def) {
        try {
            List<String> r = jdbc.queryForList(
                    "SELECT value FROM system_setting WHERE key = ?", String.class, key);
            return r.isEmpty() ? def : r.get(0);
        } catch (Exception e) {
            return def;
        }
    }

    private static boolean reachable(String host, int port) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, port), 1200);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** Все не-петлевые IPv4 адреса машины — включая host-only 192.168.56.1. */
    private static List<String> lanAddresses() {
        List<String> out = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs.hasMoreElements()) {
                NetworkInterface ni = ifs.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        out.add(a.getHostAddress());
                    }
                }
            }
        } catch (Exception ignore) { }
        return out;
    }
}