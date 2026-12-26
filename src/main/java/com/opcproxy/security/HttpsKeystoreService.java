package com.opcproxy.security;

import com.opcproxy.persistence.audit.AuditEvent;
import com.opcproxy.persistence.audit.AuditService;
import lombok.extern.slf4j.Slf4j;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Security;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Date;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Хранилище TLS-сертификата веб-интерфейса (HTTPS), ТЗ §5.10.
 *
 * <p>Отдельно от OPC UA: у UA-сертификата SAN URI=ApplicationUri и расширение
 * opcua:ApplicationType, а браузеру нужны SAN DNS/IP имени хоста и EKU
 * serverAuth. Переиспользование pki/own/server.pfx даёт ошибку имени в браузере.
 *
 * <p>Файл: {@code pki/https/keystore.pfx} (PKCS12, алиас https).
 * Пароль — из env {@code HTTPS_KEYSTORE_PASSWORD} (в БД не хранится:
 * Tomcat читает его до старта контекста, расшифровка ENC там недоступна).
 *
 * <p>Статический генератор вызывается из {@link HttpsBootstrap} до создания
 * веб-сервера — поэтому без Spring-зависимостей и без обращения к БД.
 */
@Slf4j
@Service
public class HttpsKeystoreService {

    private final AuditService auditService;

    @Value("${app.https.keystore:pki/https/keystore.pfx}")
    private String keystorePath;

    @Value("${app.https.keystore-password:changeit}")
    private String keystorePassword;

    @Value("${app.https.key-alias:https}")
    private String keyAlias;

    @Value("${app.https.validity-days:825}")
    private int validityDays;

    @Value("${app.https.key-size:2048}")
    private int keySize;

    public HttpsKeystoreService(AuditService auditService) {
        this.auditService = auditService;
    }

    /** Сведения о TLS-сертификате для UI. */
    public record HttpsCertInfo(
            String subject, String issuer, String commonName,
            LocalDate validFrom, LocalDate validTo,
            List<String> sans, String keyAlgorithm, int keySize,
            boolean selfSigned, boolean expired, boolean expiresSoon, boolean weakKey) {

        public String displayName() {
            return commonName + " (до " + validTo + ")"
                    + (expired ? " ❌" : expiresSoon ? " ⚠️" : "");
        }
    }

    public Path path() {
        return Path.of(keystorePath);
    }

    public String alias() {
        return keyAlias;
    }

    public boolean exists() {
        return Files.isRegularFile(path());
    }

    // ------------------------------------------------------------------
    // Чтение
    // ------------------------------------------------------------------

    /** Сведения о сертификате из хранилища; пусто — файла/алиаса нет. */
    public Optional<HttpsCertInfo> info() {
        if (!exists()) return Optional.empty();
        try {
            KeyStore ks = KeyStore.getInstance("PKCS12");
            try (InputStream in = Files.newInputStream(path())) {
                ks.load(in, keystorePassword.toCharArray());
            }
            String alias = ks.containsAlias(keyAlias) ? keyAlias : firstKeyAlias(ks);
            if (alias == null) return Optional.empty();
            Certificate c = ks.getCertificate(alias);
            if (!(c instanceof X509Certificate x)) return Optional.empty();
            return Optional.of(describe(x));
        } catch (Exception e) {
            log.warn("HTTPS: не удалось прочитать {}: {}", keystorePath, e.getMessage());
            return Optional.empty();
        }
    }

    private static String firstKeyAlias(KeyStore ks) throws Exception {
        Enumeration<String> en = ks.aliases();
        while (en.hasMoreElements()) {
            String a = en.nextElement();
            if (ks.isKeyEntry(a)) return a;
        }
        return null;
    }

    private static HttpsCertInfo describe(X509Certificate x) {
        String subject = x.getSubjectX500Principal().getName();
        String issuer = x.getIssuerX500Principal().getName();
        LocalDate from = x.getNotBefore().toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
        LocalDate to = x.getNotAfter().toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
        boolean expired = to.isBefore(LocalDate.now());
        boolean soon = !expired && ChronoUnit.DAYS.between(LocalDate.now(), to) < 30;
        int bits = x.getPublicKey() instanceof RSAPublicKey rsa ? rsa.getModulus().bitLength() : 0;
        List<String> sans = new ArrayList<>();
        try {
            var raw = x.getSubjectAlternativeNames();
            if (raw != null) {
                for (var entry : raw) {
                    Integer type = (Integer) entry.get(0);
                    Object v = entry.get(1);
                    if (type == 2) sans.add("DNS:" + v);
                    else if (type == 7) sans.add("IP:" + v);
                    else if (type == 6) sans.add("URI:" + v);
                }
            }
        } catch (Exception ignore) {
            // SAN может отсутствовать — не ошибка чтения
        }
        return new HttpsCertInfo(subject, issuer, commonName(subject), from, to, sans,
                x.getPublicKey().getAlgorithm(), bits,
                subject.equals(issuer), expired, soon,
                "RSA".equals(x.getPublicKey().getAlgorithm()) && bits < 2048);
    }

    private static String commonName(String subject) {
        for (String part : subject.split(",")) {
            String t = part.trim();
            if (t.startsWith("CN=")) return t.substring(3);
        }
        return subject;
    }

    // ------------------------------------------------------------------
    // Генерация / импорт (вызываются из UI)
    // ------------------------------------------------------------------

    /** Self-signed для веб-интерфейса; DNS/IP определяются автоматически. */
    public HttpsCertInfo generateSelfSigned(String commonName) throws Exception {
        List<String> dns = localDnsNames();
        List<String> ips = localIpAddresses();
        String cn = commonName == null || commonName.isBlank() ? dns.get(0) : commonName.trim();
        generateSelfSignedKeystore(path(), keystorePassword, keyAlias, cn, dns, ips,
                validityDays, keySize);
        audit("GENERATE", "self-signed CN=" + cn + ", SAN=" + dns + "/" + ips);
        log.info("HTTPS: создан self-signed keystore {} (CN={}, SAN DNS={}, IP={})",
                path().toAbsolutePath(), cn, dns, ips);
        return info().orElseThrow(() -> new IllegalStateException("Сертификат не читается после генерации"));
    }

    /**
     * Импорт внешнего PKCS12 (корпоративный CA). Ключ переупаковывается
     * под настроенный алиас/пароль — Tomcat читает их из yml/env.
     */
    public HttpsCertInfo importPkcs12(byte[] bytes, String importPassword) throws Exception {
        if (bytes == null || bytes.length == 0) throw new IllegalArgumentException("Файл пуст");
        if (bytes.length > 1_048_576) throw new IllegalArgumentException("Файл больше 1 МБ");
        KeyStore src = KeyStore.getInstance("PKCS12");
        try (InputStream in = new java.io.ByteArrayInputStream(bytes)) {
            src.load(in, importPassword == null ? new char[0] : importPassword.toCharArray());
        }
        String alias = firstKeyAlias(src);
        if (alias == null) {
            throw new IllegalArgumentException("В файле нет приватного ключа (ожидается PKCS12 с key entry)");
        }
        PrivateKey key = (PrivateKey) src.getKey(alias,
                importPassword == null ? new char[0] : importPassword.toCharArray());
        Certificate[] chain = src.getCertificateChain(alias);
        if (key == null || chain == null || chain.length == 0) {
            throw new IllegalArgumentException("Не удалось извлечь ключ/цепочку из PKCS12");
        }
        KeyStore dst = KeyStore.getInstance("PKCS12");
        dst.load(null, null);
        dst.setKeyEntry(keyAlias, key, keystorePassword.toCharArray(), chain);
        Path target = path();
        Files.createDirectories(target.toAbsolutePath().getParent());
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        try (OutputStream out = Files.newOutputStream(tmp)) {
            dst.store(out, keystorePassword.toCharArray());
        }
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        audit("IMPORT", "PKCS12 alias=" + alias + " → " + keyAlias);
        log.info("HTTPS: импортирован keystore {} (исходный алиас '{}')", target.toAbsolutePath(), alias);
        return info().orElseThrow(() -> new IllegalStateException("Сертификат не читается после импорта"));
    }

    private void audit(String action, String details) {
        try {
            auditService.handleAuditEvent(new AuditEvent(
                    null, "HttpsKeystore", action, null, details, currentActor(), null));
        } catch (Exception e) {
            log.debug("HTTPS audit {}: {}", action, e.getMessage());
        }
    }

    private static String currentActor() {
        var auth = org.springframework.security.core.context.SecurityContextHolder
                .getContext().getAuthentication();
        return auth != null && auth.isAuthenticated() && !"anonymousUser".equals(auth.getName())
                ? auth.getName() : "system";
    }

    // ------------------------------------------------------------------
    // Статическое ядро: вызывается из HttpsBootstrap до старта Tomcat
    // ------------------------------------------------------------------

    /**
     * Генерация PKCS12 с SAN DNS/IP и EKU serverAuth.
     * Без Spring и БД — работает на этапе BeanFactoryPostProcessor.
     */
    public static void generateSelfSignedKeystore(Path target, String password, String alias,
                                                  String cn, List<String> dnsNames,
                                                  List<String> ipAddresses,
                                                  int validityDays, int keySize) throws Exception {
        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
            Security.addProvider(new BouncyCastleProvider());
        }
        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA", BouncyCastleProvider.PROVIDER_NAME);
        gen.initialize(Math.max(2048, keySize), new SecureRandom());
        KeyPair pair = gen.generateKeyPair();

        X500Name subject = new X500Name("CN=" + cn + ", O=OPCProxy");
        Date notBefore = new Date();
        Date notAfter = new Date(notBefore.getTime()
                + Math.max(1, validityDays) * 24L * 60L * 60L * 1000L);

        var builder = new JcaX509v3CertificateBuilder(
                subject, new BigInteger(128, new SecureRandom()),
                notBefore, notAfter, subject, pair.getPublic());

        builder.addExtension(Extension.basicConstraints, false, new BasicConstraints(false));
        builder.addExtension(Extension.keyUsage, true,
                new KeyUsage(KeyUsage.digitalSignature | KeyUsage.keyEncipherment));
        // Только serverAuth: браузер проверяет назначение сертификата.
        builder.addExtension(Extension.extendedKeyUsage, false,
                new ExtendedKeyUsage(new KeyPurposeId[]{KeyPurposeId.id_kp_serverAuth}));

        Set<GeneralName> names = new LinkedHashSet<>();
        for (String d : dnsNames) {
            if (d != null && !d.isBlank()) names.add(new GeneralName(GeneralName.dNSName, d.trim()));
        }
        for (String ip : ipAddresses) {
            if (ip != null && !ip.isBlank()) names.add(new GeneralName(GeneralName.iPAddress, ip.trim()));
        }
        if (names.isEmpty()) names.add(new GeneralName(GeneralName.dNSName, "localhost"));
        builder.addExtension(Extension.subjectAlternativeName, false,
                new GeneralNames(names.toArray(new GeneralName[0])));

        JcaX509ExtensionUtils utils = new JcaX509ExtensionUtils();
        builder.addExtension(Extension.subjectKeyIdentifier, false,
                utils.createSubjectKeyIdentifier(
                        org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
                                .getInstance(pair.getPublic().getEncoded())));

        var signer = new JcaContentSignerBuilder("SHA256withRSA")
                .setProvider(BouncyCastleProvider.PROVIDER_NAME)
                .build(pair.getPrivate());
        X509CertificateHolder holder = builder.build(signer);
        X509Certificate cert = new JcaX509CertificateConverter()
                .setProvider(BouncyCastleProvider.PROVIDER_NAME)
                .getCertificate(holder);

        KeyStore ks = KeyStore.getInstance("PKCS12", BouncyCastleProvider.PROVIDER_NAME);
        ks.load(null, null);
        ks.setKeyEntry(alias, pair.getPrivate(), password.toCharArray(), new Certificate[]{cert});

        Files.createDirectories(target.toAbsolutePath().getParent());
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        try (OutputStream out = Files.newOutputStream(tmp)) {
            ks.store(out, password.toCharArray());
        }
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
    }

    /** DNS-имена машины: hostname + localhost. */
    public static List<String> localDnsNames() {
        Set<String> out = new LinkedHashSet<>();
        try {
            String host = InetAddress.getLocalHost().getHostName();
            if (host != null && !host.isBlank()) out.add(host);
        } catch (Exception ignore) {
            // hostname может не резолвиться — localhost достаточно
        }
        out.add("localhost");
        return new ArrayList<>(out);
    }

    /** Все не-петлевые IPv4 + 127.0.0.1 (host-only адаптер VirtualBox в т.ч.). */
    public static List<String> localIpAddresses() {
        Set<String> out = new LinkedHashSet<>();
        out.add("127.0.0.1");
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs.hasMoreElements()) {
                NetworkInterface ni = ifs.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) out.add(a.getHostAddress());
                }
            }
        } catch (Exception ignore) {
            // перечисление интерфейсов недоступно — останется 127.0.0.1
        }
        return new ArrayList<>(out);
    }
}