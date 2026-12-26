package com.opcproxy.security;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/**
 * Редирект HTTP → HTTPS (ТЗ §5.10).
 *
 * <p>Реализован на {@code com.sun.net.httpserver.HttpServer} (модуль jdk.httpserver),
 * а не на дополнительном коннекторе Tomcat: в Spring Boot 4.1 пакеты
 * {@code TomcatServletWebServerFactory} / {@code WebServerFactoryCustomizer}
 * переехали, точное положение не подтверждено — угадывать импорт нельзя.
 * Listener отвечает 301/308 и ничего больше: статику, API и Vaadin не обслуживает.
 *
 * <p>Порт HTTP освобождается автоматически: {@link HttpsBootstrap} выставляет
 * {@code server.port = app.https.port}, Tomcat слушает только HTTPS.
 *
 * <p>Безопасность: заголовок Host не отражается в Location дословно — иначе
 * получаем open redirect и инъекцию заголовков. Имя проверяется по allow-list
 * символов, при несоответствии подставляется настроенный hostname.
 *
 * <p>Отказ bind не валит приложение: HTTPS продолжает работать, редиректа нет.
 */
@Slf4j
@Component
public class HttpsRedirector {

    /** Имя хоста для Location: DNS-имя, IPv4 или [IPv6]. Без CRLF и слэшей. */
    private static final Pattern SAFE_HOST =
            Pattern.compile("^(?:[A-Za-z0-9._\\-]+|\\[[0-9A-Fa-f:]+])$");

    @Value("${app.https.enabled:false}")
    private boolean httpsEnabled;

    @Value("${app.https.redirect-http:true}")
    private boolean redirectHttp;

    @Value("${app.https.port:8443}")
    private int httpsPort;

    @Value("${app.https.http-port:8080}")
    private int httpPort;

    @Value("${app.https.redirect-bind:0.0.0.0}")
    private String bindAddress;

    @Value("${app.https.hostname:}")
    private String configuredHost;

    private volatile HttpServer server;
    private volatile ExecutorService executor;

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (!httpsEnabled || !redirectHttp) {
            log.debug("HTTP→HTTPS редирект выключен (https.enabled={}, redirect-http={})",
                    httpsEnabled, redirectHttp);
            return;
        }
        if (httpPort == httpsPort) {
            log.warn("HTTP→HTTPS редирект не запущен: app.https.http-port совпадает с "
                    + "app.https.port ({}). Задайте разные порты.", httpsPort);
            return;
        }
        try {
            HttpServer srv = HttpServer.create(new InetSocketAddress(bindAddress, httpPort), 0);
            // Виртуальные потоки: обработчик не блокирует (правило §7.1 п.14)
            ExecutorService ex = Executors.newVirtualThreadPerTaskExecutor();
            srv.setExecutor(ex);
            srv.createContext("/", this::handle);
            srv.start();
            this.server = srv;
            this.executor = ex;
            log.info("HTTP→HTTPS редирект запущен: http://{}:{} → https://<host>:{}",
                    bindAddress, httpPort, httpsPort);
        } catch (Exception e) {
            log.warn("HTTP→HTTPS редирект НЕ запущен на {}:{} — {}. "
                            + "HTTPS работает штатно; порт {} мог быть занят другим процессом.",
                    bindAddress, httpPort, e.getMessage(), httpPort);
        }
    }

    /**
     * GET/HEAD → 301 (постоянный), остальные методы → 308: тело и метод
     * сохраняются, иначе POST на HTTP молча превращался бы в GET на HTTPS.
     */
    private void handle(HttpExchange ex) throws IOException {
        try {
            String host = resolveHost(ex.getRequestHeaders().getFirst("Host"));
            String path = ex.getRequestURI().getRawPath();
            if (path == null || path.isEmpty()) path = "/";
            String query = ex.getRequestURI().getRawQuery();

            StringBuilder location = new StringBuilder("https://").append(host);
            if (httpsPort != 443) location.append(':').append(httpsPort);
            location.append(path);
            if (query != null && !query.isEmpty()) location.append('?').append(query);

            String method = ex.getRequestMethod() == null
                    ? "GET" : ex.getRequestMethod().toUpperCase(java.util.Locale.ROOT);
            int code = ("GET".equals(method) || "HEAD".equals(method)) ? 301 : 308;

            ex.getResponseHeaders().add("Location", location.toString());
            ex.getResponseHeaders().add("Cache-Control", "no-store");
            ex.getResponseHeaders().add("Connection", "close");
            ex.sendResponseHeaders(code, -1);   // -1 = без тела
        } catch (Exception e) {
            log.debug("redirect handler: {}", e.getMessage());
            try {
                ex.sendResponseHeaders(400, -1);
            } catch (Exception ignore) {
                // обмен уже закрыт — отвечать нечем
            }
        } finally {
            ex.close();
        }
    }

    /** Host из запроса (без порта) с проверкой; иначе настроенный/локальный hostname. */
    private String resolveHost(String hostHeader) {
        if (hostHeader != null && !hostHeader.isBlank()) {
            String h = hostHeader.trim();
            if (h.startsWith("[")) {                       // [::1]:8080
                int end = h.indexOf(']');
                if (end > 0) h = h.substring(0, end + 1);
            } else {
                int colon = h.indexOf(':');
                if (colon > 0) h = h.substring(0, colon);
            }
            if (SAFE_HOST.matcher(h).matches()) return h;
            log.debug("Host '{}' не прошёл проверку — подставляю настроенный hostname", hostHeader);
        }
        if (configuredHost != null && !configuredHost.isBlank()
                && SAFE_HOST.matcher(configuredHost.trim()).matches()) {
            return configuredHost.trim();
        }
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            return "localhost";
        }
    }

    @PreDestroy
    public void stop() {
        HttpServer srv = server;
        server = null;
        if (srv != null) {
            try {
                srv.stop(0);
                log.info("HTTP→HTTPS редирект остановлен");
            } catch (Exception e) {
                log.debug("stop redirector: {}", e.getMessage());
            }
        }
        ExecutorService ex = executor;
        executor = null;
        if (ex != null) ex.shutdownNow();
    }
}