package com.opcproxy.config;

import com.opcproxy.persistence.entity.SystemSetting;
import com.opcproxy.persistence.repository.SystemSettingRepository;
import com.opcproxy.security.CertificateGenerator;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.File;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.Security;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;

/**
 * Единственный владелец АКТИВНОГО сертификата OPC UA-сервера (ТЗ §5.5.2).
 *
 * P1-4: выбор активного сертификата хранится в system_setting, ключ
 * {@link #ACTIVE_CERT_SETTING} — относительный путь от pki/:
 *   "" | отсутствует -> pki/server.der + pki/server.pfx (дефолт, 1-й запуск);
 *   "own/server.der" -> кастомный из pki/own/ (создан кнопкой в Settings).
 * Пишут ключ CertificateService (вкладка «Сертификаты»); Settings→OPC UA
 * его больше НЕ трогает (фикс конфликта двух UI — причина C).
 *
 * Пароль pfx (@Value keystore-password) один и тот же у генератора и здесь.
 * ОГРАНИЧЕНИЕ (унаследовано с P0-1): SAN не следует за сменой hostname из БД —
 * перегенерация вручную (hostname для SAN берётся из yml app.opcua.hostname).
 */
@Slf4j
@Component
public class UaCertificateManager {

    /** Ключ БД: относительный путь активного сертификата от pki/ (пусто = дефолт). */
    public static final String ACTIVE_CERT_SETTING = "opcua.certificatePath";
    private static final String DEFAULT_DER = "server.der";

    @Value("${app.opcua.pki-dir:pki}")
    private String pkiDir;

    @Value("${app.opcua.application-uri:urn:opcproxy:ua:application}")
    private String applicationUri;

    @Value("${app.opcua.hostname:localhost}")
    private String hostname;

    @Value("${app.opcua.keystore-password:changeit}")
    private String password;

    private final SystemSettingRepository settingRepository;

    @Getter
    private KeyPair keyPair;

    @Getter
    private X509Certificate certificate;

    /** Человекочитаемый источник активного сертификата (для лога старта). */
    @Getter
    private String activeSource = DEFAULT_DER;

    public UaCertificateManager(SystemSettingRepository settingRepository) {
        this.settingRepository = settingRepository;
    }

    public synchronized void ensureCertificate() throws Exception {
        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
            Security.addProvider(new BouncyCastleProvider());
        }

        // P1-4: разрешение активного сертификата — БД (ключ вкладки «Сертификаты»)
        String custom = readActivePath();
        File derFile;
        File pfxFile;
        if (custom != null && !custom.isBlank()) {
            File cDer =  new File(pkiDir, custom);
            File cPfx = pfxFor(cDer);
            if (cDer.exists() && cPfx.exists()) {
                derFile = cDer;
                pfxFile = cPfx;
                activeSource = custom;
            } else {
                // отравленное/устаревшее значение в БД: WARN + дефолт, старт НЕ срывается
                log.warn("Активный сертификат '{}' не найден (нужны {} и {}) — fallback на {}",
                        custom, cDer.getPath(), cPfx.getPath(), DEFAULT_DER);
                derFile = new File(pkiDir, DEFAULT_DER);
                pfxFile = pfxFor(derFile);
                activeSource = DEFAULT_DER;
            }
        } else {
            derFile = new File(pkiDir, DEFAULT_DER);
            pfxFile = pfxFor(derFile);
            activeSource = DEFAULT_DER;
        }

        if (derFile.exists() && pfxFile.exists()) {
            loadExisting(derFile, pfxFile);
        } else {
            generateNew(derFile, pfxFile);
        }

        log.info("UA certificate loaded: source={}, subject={}, SAN URI={}, algo=SHA256withRSA",
                activeSource, certificate.getSubjectX500Principal().getName(), applicationUri);
    }
    /** P0-остаток 16:33: inproc-рестарт из другого cwd терял pki/own/server.der. */
    private File pkiFile(String... segments) {
        Path base = Paths.get(pkiDir).isAbsolute()
                ? Paths.get(pkiDir)
                : Paths.get(System.getProperty("user.dir"), pkiDir);
        return base.resolve(String.join("/", segments)).toFile();
    }

    /** .der -> соседний .pfx (то же базовое имя). */
    private File pfxFor(File der) {
        String n = der.getName();
        int dot = n.lastIndexOf('.');
        String base = dot > 0 ? n.substring(0, dot) : n;
        return new File(der.getParentFile(), base + ".pfx");
    }

    private String readActivePath() {
        try {
            return settingRepository.findById(ACTIVE_CERT_SETTING)
                    .map(SystemSetting::getValue)
                    .orElse(null);
        } catch (Exception e) {
            log.warn("Чтение '{}' не удалось ({}), используется дефолт сертификата",
                    ACTIVE_CERT_SETTING, e.getMessage());
            return null;
        }
    }

    private void loadExisting(File derFile, File pfxFile) throws Exception {
        try (var in = Files.newInputStream(derFile.toPath())) {
            certificate = (X509Certificate)
                    java.security.cert.CertificateFactory.getInstance("X.509")
                            .generateCertificate(in);
        }

        // Инцидент 30.09: pfx из own/ «загружался» (лог писался), но приватный
        // ключ молча извлекался как null -> NPE глубоко в Milo -> сервер не
        // поднимался БЕЗ единой строки в логе. Теперь: два провайдера + fail-fast.
        PrivateKey key = null;
        char[] pwd = password.toCharArray();
        for (String provider : new String[]{null, BouncyCastleProvider.PROVIDER_NAME}) {
            try {
                var store = (provider == null)
                        ? java.security.KeyStore.getInstance("PKCS12")
                        : java.security.KeyStore.getInstance("PKCS12", provider);
                try (var in = Files.newInputStream(pfxFile.toPath())) {
                    store.load(in, pwd);
                }
                boolean alias = store.containsAlias("server");
                if (alias) {
                    key = (PrivateKey) store.getKey("server", pwd);
                }
                if (key != null) break;
                log.error("PKCS12 {} (prov={}): алиас 'server' найден={}, приватный ключ=NULL — "
                                + "пароль app.opcua.keystore-password или формат хранилища",
                        pfxFile.getPath(),
                        provider == null ? "JCE-default" : provider, alias);
            } catch (Exception e) {
                log.error("PKCS12 {} не читается (prov={}): {}",
                        pfxFile.getPath(),
                        provider == null ? "JCE-default" : provider, e.getMessage());
            }
        }
        if (key == null) {
            // Явный отказ вместо «загружен с null-ключом»: doStart() увидит
            // понятную причину, а D6- catch (3.1) напечатает её в лог.
            throw new IllegalStateException(
                    "Приватный ключ не извлечён из " + pfxFile.getPath()
                            + " (алиас 'server', пароль app.opcua.keystore-password). "
                            + "Пересоздайте сертификат (Settings → Сертификаты → Создать) "
                            + "или сбросьте активный на pki/server.der.");
        }
        keyPair = new KeyPair(certificate.getPublicKey(), key);
    }

    private void generateNew(File derFile, File pfxFile) throws Exception {
        log.info("Generating self-signed UA server certificate via Bouncy Castle PKIX/CMS -> {}",
                derFile.getPath());

        String cn = "OPC DA-UA Proxy";
        String org = "OPCProxy";

        // Собираем все IP и DNS хоста
        List<String> dnsNames = new ArrayList<>();
        List<String> ipAddresses = new ArrayList<>();

        if (hostname != null && !hostname.isBlank() && !hostname.equals("localhost")) {
            if (hostname.matches("\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}")) {
                ipAddresses.add(hostname);
            } else {
                dnsNames.add(hostname);
            }
        }

        // Всегда добавляем localhost и 127.0.0.1
        dnsNames.add("localhost");
        ipAddresses.add("127.0.0.1");

        // Добавляем все сетевые интерфейсы
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces.hasMoreElements()) {
                NetworkInterface ni = interfaces.nextElement();
                if (ni.isLoopback() || !ni.isUp()) continue;

                Enumeration<InetAddress> addresses = ni.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    InetAddress addr = addresses.nextElement();
                    if (!addr.isLoopbackAddress()) {
                        String hostAddr = addr.getHostAddress();
                        if (!ipAddresses.contains(hostAddr)) {
                            ipAddresses.add(hostAddr);
                        }
                        String hostName = addr.getHostName();
                        if (hostName != null && !hostName.equals(hostAddr) && !dnsNames.contains(hostName)) {
                            dnsNames.add(hostName);
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.warn("Failed to enumerate network interfaces: {}", e.getMessage());
        }

        log.info("Certificate SAN - DNS: {}, IP: {}", dnsNames, ipAddresses);

        // Используем первый DNS и первый IP для генерации
        String primaryDns = dnsNames.isEmpty() ? "localhost" : dnsNames.get(0);
        String primaryIp = ipAddresses.isEmpty() ? "127.0.0.1" : ipAddresses.get(0);

        CertificateGenerator.KeyPairAndCertificate result = CertificateGenerator.generate(
                cn, org, applicationUri, primaryDns, primaryIp, 3650, 2048);

        this.keyPair = result.keyPair();
        this.certificate = result.certificate();

        CertificateGenerator.saveCertificateDer(certificate, derFile);
        CertificateGenerator.saveKeyStorePfx(keyPair, certificate, pfxFile, password);

        log.info("UA certificate generated and saved: {}", derFile.getAbsolutePath());
    }
}