package com.opcproxy.security;

import lombok.extern.slf4j.Slf4j;
import org.bouncycastle.asn1.ASN1Integer;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.*;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

import java.io.File;
import java.io.FileOutputStream;
import java.math.BigInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.Date;

/**
 * Генератор самоподписанных сертификатов для OPC UA-сервера (ТЗ §5.5.2).
 *
 * Использует Bouncy Castle PKIX/CMS вместо keytool для полного контроля над:
 * - алгоритмом подписи (SHA-256 с RSA, требуется OPC UA)
 * - Subject Alternative Name (URI:ApplicationUri — обязательно для OPC UA)
 * - Key Usage / Extended Key Usage
 * - Certificate Application Type (opcua:ApplicationType)
 *
 * Совместимость: UaExpert, arOPC, OPC UA .NET Stack, Milo.
 */
@Slf4j
public final class CertificateGenerator {

    /** OID для OPC UA Application Type (1.3.6.1.4.1.18060.0.1.1). */
    private static final ASN1ObjectIdentifier OPCUA_APPLICATION_TYPE_OID =
            new ASN1ObjectIdentifier("1.3.6.1.4.1.18060.0.1.1");

    /** ApplicationType::Server = 0 (ASN1 INTEGER). */
    private static final int APPLICATION_TYPE_SERVER = 0;

    private CertificateGenerator() {}

    /**
     * Генерирует самоподписанный сертификат OPC UA-сервера.
     *
     * @param cn             Common Name (например, "OPC DA-UA Proxy")
     * @param organization   Organization (например, "OPCProxy")
     * @param applicationUri URI приложения (например, "urn:opcproxy:ua:application")
     * @param hostname       DNS-имя хоста (например, "Home-PC")
     * @param ipAddress      IP-адрес (например, "127.0.0.1")
     * @param validityDays   Срок действия в днях (например, 3650)
     * @param keySize        Размер ключа RSA (например, 2048)
     * @return пара (KeyPair, X509Certificate)
     */
    public static KeyPairAndCertificate generate(
            String cn,
            String organization,
            String applicationUri,
            String hostname,
            String ipAddress,
            int validityDays,
            int keySize
    ) throws Exception {
        // 1. Генерация RSA-ключевой пары
        KeyPairGenerator keyPairGenerator = KeyPairGenerator.getInstance("RSA", BouncyCastleProvider.PROVIDER_NAME);
        keyPairGenerator.initialize(keySize, new SecureRandom());
        KeyPair keyPair = keyPairGenerator.generateKeyPair();

        // 2. Subject / Issuer (X500Name)
        X500Name subject = new X500Name("CN=" + cn + ", O=" + organization);
        X500Name issuer = subject; // самоподписанный

        // 3. Серийный номер (случайный, положительный)
        BigInteger serialNumber = new BigInteger(128, new SecureRandom());

        // 4. Временные рамки
        Date notBefore = new Date();
        Date notAfter = new Date(notBefore.getTime() + (long) validityDays * 24L * 60L * 60L * 1000L);

        // 5. Строитель сертификата (используем JcaX509v3CertificateBuilder)
        JcaX509v3CertificateBuilder certBuilder = new JcaX509v3CertificateBuilder(
                issuer,
                serialNumber,
                notBefore,
                notAfter,
                subject,
                keyPair.getPublic()
        );

        // 6. Добавляем расширения ЧЕРЕЗ certBuilder.addExtension() (не addExtensions!)

        // 6.1. Basic Constraints: CA=false
        certBuilder.addExtension(
                Extension.basicConstraints,
                false,
                new BasicConstraints(false)
        );

        // 6.2. Key Usage: digitalSignature, nonRepudiation, keyEncipherment, dataEncipherment
        certBuilder.addExtension(
                Extension.keyUsage,
                true,
                new KeyUsage(
                        KeyUsage.digitalSignature |
                                KeyUsage.nonRepudiation |
                                KeyUsage.keyEncipherment |
                                KeyUsage.dataEncipherment
                )
        );

        // 6.3. Extended Key Usage: serverAuth + clientAuth
        certBuilder.addExtension(
                Extension.extendedKeyUsage,
                false,
                new ExtendedKeyUsage(new KeyPurposeId[]{
                        KeyPurposeId.id_kp_serverAuth,
                        KeyPurposeId.id_kp_clientAuth
                })
        );

        // 6.4. Subject Alternative Name: URI + DNS + IP
        GeneralName uriName = new GeneralName(GeneralName.uniformResourceIdentifier, applicationUri);
        GeneralName dnsName = new GeneralName(GeneralName.dNSName, hostname);
        GeneralName dnsLocalhost = new GeneralName(GeneralName.dNSName, "localhost");
        GeneralName ipName = new GeneralName(GeneralName.iPAddress, ipAddress);

        GeneralNames subjectAltNames = new GeneralNames(new GeneralName[]{
                uriName, dnsName, dnsLocalhost, ipName
        });
        certBuilder.addExtension(
                Extension.subjectAlternativeName,
                false,
                subjectAltNames
        );

        // 6.5. Subject Key Identifier (используем JcaX509ExtensionUtils)
        // ✅ Правильно: JcaX509ExtensionUtils для SubjectKeyIdentifier
        JcaX509ExtensionUtils extUtils = new JcaX509ExtensionUtils();
        certBuilder.addExtension(
                Extension.subjectKeyIdentifier,
                false,
                extUtils.createSubjectKeyIdentifier(
                        SubjectPublicKeyInfo.getInstance(keyPair.getPublic().getEncoded())
                )
        );

        // 6.6. OPC UA Application Type (server = 0)
        // ИСПРАВЛЕНО: используем ASN1Integer вместо DERInteger
        certBuilder.addExtension(
                OPCUA_APPLICATION_TYPE_OID,
                false,
                new ASN1Integer(APPLICATION_TYPE_SERVER)
        );

        // 7. Подпись SHA-256 с RSA (ОБЯЗАТЕЛЬНО для OPC UA)
        ContentSigner signer = new JcaContentSignerBuilder("SHA256withRSA")
                .setProvider(BouncyCastleProvider.PROVIDER_NAME)
                .build(keyPair.getPrivate());

        X509CertificateHolder certHolder = certBuilder.build(signer);

        // 8. Конвертация в java.security.cert.X509Certificate
        X509Certificate certificate = new JcaX509CertificateConverter()
                .setProvider(BouncyCastleProvider.PROVIDER_NAME)
                .getCertificate(certHolder);

        log.info("Certificate generated: CN={}, URI={}, algo=SHA256withRSA, valid={} days",
                cn, applicationUri, validityDays);

        return new KeyPairAndCertificate(keyPair, certificate);
    }

    /**
     * Сохраняет сертификат в формате DER (.der) — стандарт OPC UA.
     */
    public static void saveCertificateDer(X509Certificate certificate, File file) throws Exception {
        file.getParentFile().mkdirs();
        try (FileOutputStream fos = new FileOutputStream(file)) {
            fos.write(certificate.getEncoded());
        }
        log.info("Certificate saved (DER): {}", file.getAbsolutePath());
    }

    /**
     * Сохраняет ключевую пару в формате PKCS#12 (.pfx) — для Milo CertificateStore.
     */
    public static void saveKeyStorePfx(KeyPair keyPair, X509Certificate certificate,
                                       File file, String password) throws Exception {
        file.getParentFile().mkdirs();
        java.security.KeyStore ks = java.security.KeyStore.getInstance("PKCS12", BouncyCastleProvider.PROVIDER_NAME);
        ks.load(null, null);
        ks.setKeyEntry("server", keyPair.getPrivate(), password.toCharArray(),
                new java.security.cert.Certificate[]{certificate});
        try (FileOutputStream fos = new FileOutputStream(file)) {
            ks.store(fos, password.toCharArray());
        }
        log.info("KeyStore saved (PKCS12): {}", file.getAbsolutePath());
    }

    /**
     * DTO для возврата пары ключ+сертификат.
     */
    public record KeyPairAndCertificate(KeyPair keyPair, X509Certificate certificate) {}
}