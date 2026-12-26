package com.opcproxy.security;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Включение HTTPS одним переключателем {@code app.https.enabled}.
 *
 * <p>Почему BeanFactoryPostProcessor, а не бин/настройка из БД:
 * веб-сервер создаётся в {@code onRefresh()} — ДО инициализации обычных
 * синглтонов и до доступа к БД. Настройки TLS должны быть в Environment
 * раньше этого момента, поэтому источник — yml/env, а не system_setting
 * (осознанное исключение из правила «БД поверх yml»: Tomcat читает
 * пароль хранилища до подъёма контекста, ENC-расшифровка там недоступна).
 *
 * <p>Действия при enabled=true:
 * <ol>
 *   <li>если хранилища нет — генерируется self-signed (SAN DNS/IP хоста);</li>
 *   <li>в Environment добавляется server.ssl.* и server.port с наивысшим
 *       приоритетом — yml править не нужно;</li>
 *   <li>cookie сессии помечаются secure/http-only.</li>
 * </ol>
 *
 * <p>Отказ генерации НЕ валит приложение: пишем ERROR и оставляем HTTP,
 * чтобы доступ к Settings не потерялся (паттерн OpcUaServerManager).
 */
@Slf4j
@Component
public class HttpsBootstrap implements BeanFactoryPostProcessor, EnvironmentAware {

    private ConfigurableEnvironment env;

    @Override
    public void setEnvironment(Environment environment) {
        if (environment instanceof ConfigurableEnvironment ce) this.env = ce;
    }

    @Override
    public void postProcessBeanFactory(ConfigurableListableBeanFactory bf) throws BeansException {
        if (env == null) return;
        boolean enabled = Boolean.parseBoolean(env.getProperty("app.https.enabled", "false"));
        if (!enabled) {
            log.info("HTTPS выключен (app.https.enabled=false) — веб-интерфейс по HTTP");
            return;
        }
        String keystore = env.getProperty("app.https.keystore", "pki/https/keystore.pfx");
        String password = env.getProperty("app.https.keystore-password", "changeit");
        String alias = env.getProperty("app.https.key-alias", "https");
        int days = intProp("app.https.validity-days", 825);
        int keySize = intProp("app.https.key-size", 2048);
        int httpsPort = intProp("app.https.port", 8443);

        Path target = Path.of(keystore);
        try {
            if (!Files.isRegularFile(target)) {
                var dns = HttpsKeystoreService.localDnsNames();
                var ips = HttpsKeystoreService.localIpAddresses();
                HttpsKeystoreService.generateSelfSignedKeystore(
                        target, password, alias, dns.get(0), dns, ips, days, keySize);
                log.warn("HTTPS: хранилище отсутствовало — создан self-signed {}. "
                                + "Браузер покажет предупреждение: доверьте сертификат в ОС "
                                + "или импортируйте выданный CA (Settings → HTTPS).",
                        target.toAbsolutePath());
            }
        } catch (Exception e) {
            log.error("HTTPS: не удалось подготовить хранилище {} — остаёмся на HTTP. "
                    + "Причина: {}", target.toAbsolutePath(), e.getMessage(), e);
            return;
        }

        Map<String, Object> ssl = new LinkedHashMap<>();
        ssl.put("server.port", httpsPort);
        ssl.put("server.ssl.enabled", "true");
        ssl.put("server.ssl.key-store", target.toAbsolutePath().toUri().toString());
        ssl.put("server.ssl.key-store-type", "PKCS12");
        ssl.put("server.ssl.key-store-password", password);
        ssl.put("server.ssl.key-alias", alias);
        ssl.put("server.servlet.session.cookie.secure", "true");
        ssl.put("server.servlet.session.cookie.http-only", "true");
        ssl.put("server.servlet.session.cookie.same-site", "lax");
        env.getPropertySources().addFirst(new MapPropertySource("opcproxyHttps", ssl));

        log.info("HTTPS включён: порт {}, хранилище {}, алиас {}. "
                        + "UI: https://<host>:{}/ (Vaadin Push пойдёт по wss автоматически)",
                httpsPort, target.toAbsolutePath(), alias, httpsPort);
    }

    private int intProp(String key, int def) {
        try {
            return Integer.parseInt(env.getProperty(key, String.valueOf(def)).trim());
        } catch (Exception e) {
            return def;
        }
    }
}