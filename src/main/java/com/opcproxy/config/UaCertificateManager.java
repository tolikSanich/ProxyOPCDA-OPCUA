package com.opcproxy.config;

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
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.Security;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;

@Slf4j
@Component
public class UaCertificateManager {

    @Value("${app.opcua.pki-dir:pki}")
    private String pkiDir;

    @Value("${app.opcua.application-uri:urn:opcproxy:ua:application}")
    private String applicationUri;

    @Value("${app.opcua.hostname:localhost}")
    private String hostname;

    @Value("${app.opcua.keystore-password:changeit}")
    private String password;

    @Getter
    private KeyPair keyPair;

    @Getter
    private X509Certificate certificate;

    public synchronized void ensureCertificate() throws Exception {
        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
            Security.addProvider(new BouncyCastleProvider());
        }

        File derFile = new File(pkiDir, "server.der");
        File pfxFile = new File(pkiDir, "server.pfx");
        Files.createDirectories(derFile.getParentFile().toPath());

        if (derFile.exists() && pfxFile.exists()) {
            loadExisting(derFile, pfxFile);
        } else {
            generateNew(derFile, pfxFile);
        }

        log.info("UA certificate loaded: subject={}, SAN URI={}, algo=SHA256withRSA",
                certificate.getSubjectX500Principal().getName(),
                applicationUri);
    }

    private void loadExisting(File derFile, File pfxFile) throws Exception {
        try (var in = Files.newInputStream(derFile.toPath())) {
            certificate = (X509Certificate)
                    java.security.cert.CertificateFactory.getInstance("X.509")
                            .generateCertificate(in);
        }

        var store = java.security.KeyStore.getInstance("PKCS12");
        try (var in = Files.newInputStream(pfxFile.toPath())) {
            store.load(in, password.toCharArray());
        }
        PrivateKey key = (PrivateKey) store.getKey("server", password.toCharArray());
        keyPair = new KeyPair(certificate.getPublicKey(), key);
    }

    private void generateNew(File derFile, File pfxFile) throws Exception {
        log.info("Generating self-signed UA server certificate via Bouncy Castle PKIX/CMS...");

        String cn = "OPC DA-UA Proxy";
        String org = "OPCProxy";

        // Собираем все IP и DNS хоста
        List<String> dnsNames = new ArrayList<>();
        List<String> ipAddresses = new ArrayList<>();

        // Основной hostname из конфига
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
                cn,
                org,
                applicationUri,
                primaryDns,
                primaryIp,
                3650,
                2048
        );

        this.keyPair = result.keyPair();
        this.certificate = result.certificate();

        CertificateGenerator.saveCertificateDer(certificate, derFile);
        CertificateGenerator.saveKeyStorePfx(keyPair, certificate, pfxFile, password);

        log.info("UA certificate generated and saved: {}", derFile.getAbsolutePath());
    }
}