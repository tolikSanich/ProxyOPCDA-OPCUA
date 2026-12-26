package com.opcproxy.mqtt;

import lombok.extern.slf4j.Slf4j;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.Locale;

/**
 * TLS для MQTT-публикатора (ТЗ §5.10): {@code ssl://} / {@code mqtts://}.
 *
 * <p>Paho 1.2.5 понимает схемы tcp/ssl/ws/wss; {@code mqtts://} нормализуется
 * в {@code ssl://} до создания клиента — иначе «Unknown protocol».
 *
 * <p>Доверие: свой truststore (CA брокера) либо системный cacerts.
 * Клиентский сертификат (mTLS) — опциональный keystore.
 *
 * <p>Проверка имени хоста включена принудительно через JSSE
 * {@code endpointIdentificationAlgorithm=HTTPS}: Paho для ssl:// её
 * не гарантирует, а без неё сертификат любого хоста той же CA проходит.
 *
 * <p>{@code insecureSkipVerify=true} — только стенд: отключает и проверку
 * цепочки, и проверку имени. Логируется WARN при каждом коннекте.
 */
@Slf4j
public final class MqttTlsSupport {

    private MqttTlsSupport() {}

    /** TLS-схема адреса (после нормализации достаточно проверять ssl://). */
    public static boolean isTls(String brokerUrl) {
        if (brokerUrl == null) return false;
        String s = brokerUrl.trim().toLowerCase(Locale.ROOT);
        return s.startsWith("ssl://") || s.startsWith("mqtts://") || s.startsWith("wss://");
    }

    /** mqtts:// → ssl:// (Paho не знает схему mqtts). */
    public static String normalizeUrl(String brokerUrl) {
        if (brokerUrl == null) return null;
        String s = brokerUrl.trim();
        if (s.toLowerCase(Locale.ROOT).startsWith("mqtts://")) {
            return "ssl://" + s.substring("mqtts://".length());
        }
        return s;
    }

    /**
     * SSLSocketFactory для Paho. Бросает исключение при неверном хранилище —
     * вызывающий ОБЯЗАН отказаться от коннекта, а не падать на plaintext.
     */
    public static SSLSocketFactory socketFactory(MqttProperties.Tls tls) throws Exception {
        MqttProperties.Tls cfg = tls != null ? tls : new MqttProperties.Tls();

        TrustManager[] trust;
        if (cfg.isInsecureSkipVerify()) {
            log.warn("MQTT TLS: insecureSkipVerify=true — цепочка и имя хоста НЕ проверяются "
                    + "(режим стенда). Для прода выключите app.mqtt.tls.insecure-skip-verify.");
            trust = new TrustManager[]{new AcceptAllTrustManager()};
        } else {
            trust = trustManagers(cfg);
        }

        KeyManager[] keys = keyManagers(cfg);

        String protocol = cfg.getProtocol() == null || cfg.getProtocol().isBlank()
                ? "TLS" : cfg.getProtocol().trim();
        SSLContext ctx = SSLContext.getInstance(protocol);
        ctx.init(keys, trust, null);

        SSLSocketFactory base = ctx.getSocketFactory();
        boolean verify = cfg.isVerifyHostname() && !cfg.isInsecureSkipVerify();
        log.info("MQTT TLS: protocol={}, truststore={}, clientCert={}, hostnameVerification={}",
                protocol,
                blank(cfg.getTrustStore()) ? "системный cacerts" : cfg.getTrustStore(),
                blank(cfg.getKeyStore()) ? "нет" : cfg.getKeyStore(),
                verify ? "включена" : "ВЫКЛЮЧЕНА");
        return verify ? new VerifyingSocketFactory(base) : base;
    }

    private static TrustManager[] trustManagers(MqttProperties.Tls cfg) throws Exception {
        if (blank(cfg.getTrustStore())) return null;   // системные доверенные CA
        KeyStore ks = load(cfg.getTrustStore(), cfg.getTrustStorePassword(), cfg.getTrustStoreType());
        TrustManagerFactory tmf =
                TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ks);
        return tmf.getTrustManagers();
    }

    private static KeyManager[] keyManagers(MqttProperties.Tls cfg) throws Exception {
        if (blank(cfg.getKeyStore())) return null;
        char[] pwd = cfg.getKeyStorePassword() == null
                ? new char[0] : cfg.getKeyStorePassword().toCharArray();
        KeyStore ks = load(cfg.getKeyStore(), cfg.getKeyStorePassword(), cfg.getKeyStoreType());
        KeyManagerFactory kmf =
                KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, pwd);
        return kmf.getKeyManagers();
    }

    private static KeyStore load(String path, String password, String type) throws Exception {
        Path p = Path.of(path.trim());
        if (!Files.isRegularFile(p)) {
            throw new IllegalStateException("Хранилище не найдено: " + p.toAbsolutePath());
        }
        String t = blank(type) ? "PKCS12" : type.trim();
        KeyStore ks = KeyStore.getInstance(t);
        try (InputStream in = Files.newInputStream(p)) {
            ks.load(in, password == null ? null : password.toCharArray());
        }
        return ks;
    }

    private static boolean blank(String s) { return s == null || s.isBlank(); }

    /** Стендовый trust-all: явный флаг, никогда не включается по умолчанию. */
    private static final class AcceptAllTrustManager implements X509TrustManager {
        @Override public void checkClientTrusted(X509Certificate[] chain, String authType) { }
        @Override public void checkServerTrusted(X509Certificate[] chain, String authType) { }
        @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
    }

    /**
     * Обёртка SSLSocketFactory: включает JSSE-проверку имени хоста
     * (endpointIdentificationAlgorithm=HTTPS) на каждом созданном сокете.
     */
    private static final class VerifyingSocketFactory extends SSLSocketFactory {

        private final SSLSocketFactory delegate;

        VerifyingSocketFactory(SSLSocketFactory delegate) { this.delegate = delegate; }

        private Socket tune(Socket s) {
            if (s instanceof SSLSocket ss) {
                SSLParameters p = ss.getSSLParameters();
                p.setEndpointIdentificationAlgorithm("HTTPS");
                ss.setSSLParameters(p);
            }
            return s;
        }

        @Override public String[] getDefaultCipherSuites() { return delegate.getDefaultCipherSuites(); }
        @Override public String[] getSupportedCipherSuites() { return delegate.getSupportedCipherSuites(); }

        @Override public Socket createSocket() throws java.io.IOException {
            return tune(delegate.createSocket());
        }
        @Override public Socket createSocket(String host, int port) throws java.io.IOException {
            return tune(delegate.createSocket(host, port));
        }
        @Override public Socket createSocket(String host, int port, InetAddress localHost, int localPort)
                throws java.io.IOException {
            return tune(delegate.createSocket(host, port, localHost, localPort));
        }
        @Override public Socket createSocket(InetAddress host, int port) throws java.io.IOException {
            return tune(delegate.createSocket(host, port));
        }
        @Override public Socket createSocket(InetAddress address, int port,
                                             InetAddress localAddress, int localPort)
                throws java.io.IOException {
            return tune(delegate.createSocket(address, port, localAddress, localPort));
        }
        @Override public Socket createSocket(Socket s, String host, int port, boolean autoClose)
                throws java.io.IOException {
            return tune(delegate.createSocket(s, host, port, autoClose));
        }
    }
}