package com.opcproxy.security;

import com.opcproxy.config.UaCertificateManager;
import com.opcproxy.persistence.audit.AuditEvent;
import com.opcproxy.persistence.audit.AuditService;
import com.opcproxy.persistence.entity.SystemSetting;
import com.opcproxy.persistence.repository.SystemSettingRepository;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * Сервис управления сертификатами OPC UA (ТЗ §5.5.2, §5.10.5).
 *
 * Структура папок (стандарт OPC UA SDK Milo):
 * - pki/own/        — собственные сертификаты сервера
 * - pki/trusted/    — доверенные сертификаты клиентов
 * - pki/rejected/   — отклонённые сертификаты
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CertificateService {
    private static final java.util.Set<String> ALLOWED_FOLDERS =
            java.util.Set.of("own", "trusted", "rejected");
    private static final java.util.regex.Pattern SAFE_NAME =
            java.util.regex.Pattern.compile("[A-Za-z0-9._\\-]+\\.(der|cer)");

    private final SystemSettingRepository settingRepository;
    private final AuditService auditService;
    private final UaCertificateManager uaCertificateManager;
    /** Дефолт: сертификат в корне pki/. Кастомные — с префиксом "own/". */
    public static final String DEFAULT_ACTIVE = "server.der";
    @Getter
    @Value("${app.opcua.pki-dir:pki}")
    private String pkiDir;

    @Value("${app.opcua.application-uri:urn:opcproxy:ua:application}")
    private String applicationUri;

    @Value("${app.opcua.hostname:localhost}")
    private String hostname;

    @Value("${app.opcua.keystore-password:changeit}")
    private String keystorePassword;

    /**
     * DTO для отображения информации о сертификате.
     */
    public record CertificateInfo(
            String fileName,
            String cn,
            String subject,
            String issuer,
            LocalDate validFrom,
            LocalDate validTo,
            String keyAlgorithm,
            int keySize,
            List<String> sans,
            boolean isExpired,
            boolean expiresSoon,
            boolean weakKey
    ) {
        public String displayName() {
            String expStr = expiresSoon ? " ⚠️" : (isExpired ? " ❌" : "");
            return cn + " (expires " + validTo + ")" + expStr;
        }
    }
    /**
     * Безопасный резолв пути сертификата: только own|trusted|rejected, только
     * имя файла без слэшей/точек-обхода, только .der/.cer.
     */
    private java.nio.file.Path safeCertPath(String folder, String fileName) {
        if (folder == null || !ALLOWED_FOLDERS.contains(folder)) {
            throw new IllegalArgumentException("Недопустимая папка: " + folder);
        }
        if (fileName == null || !SAFE_NAME.matcher(fileName).matches()) {
            throw new IllegalArgumentException("Недопустимое имя файла: " + fileName);
        }
        // На всякий случай — отрезаем любой путь, оставляя только имя
        String clean = java.nio.file.Path.of(fileName).getFileName().toString();
        if (!SAFE_NAME.matcher(clean).matches()) {
            throw new IllegalArgumentException("Недопустимое имя файла: " + fileName);
        }
        return java.nio.file.Paths.get(pkiDir, folder, clean);
    }
    /**
     * Получить список сертификатов из указанной папки.
     */
    public List<CertificateInfo> getCertificates(String folder) {
        Path dir = Paths.get(pkiDir, folder);
        if (!Files.exists(dir)) {
            return List.of();
        }

        try {
            return Files.list(dir)
                    .filter(p -> p.toString().endsWith(".der") || p.toString().endsWith(".cer"))
                    .map(this::parseCertificate)
                    .filter(Objects::nonNull)
                    .sorted(Comparator.comparing(CertificateInfo::validTo).reversed())
                    .collect(Collectors.toList());
        } catch (Exception e) {
            log.error("Failed to list certificates in {}", folder, e);
            return List.of();
        }
    }

    /**
     * Получить список сертификатов из pki/own/ (собственные).
     */
    public List<CertificateInfo> getOwnCertificates() {
        return getCertificates("own");
    }

    /**
     * Получить список доверенных сертификатов.
     */
    public List<CertificateInfo> getTrustedCertificates() {
        return getCertificates("trusted");
    }

    /**
     * Получить список отклонённых сертификатов.
     */
    public List<CertificateInfo> getRejectedCertificates() {
        return getCertificates("rejected");
    }

    /**
     * Парсинг файла сертификата в CertificateInfo.
     */
    private CertificateInfo parseCertificate(Path file) {
        try {
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            try (InputStream is = Files.newInputStream(file)) {
                X509Certificate cert = (X509Certificate) cf.generateCertificate(is);

                String subject = cert.getSubjectX500Principal().getName();
                String cn = extractCN(subject);
                String issuer = cert.getIssuerX500Principal().getName();
                LocalDate validFrom = cert.getNotBefore().toInstant()
                        .atZone(ZoneId.systemDefault()).toLocalDate();
                LocalDate validTo = cert.getNotAfter().toInstant()
                        .atZone(ZoneId.systemDefault()).toLocalDate();

                boolean isExpired = validTo.isBefore(LocalDate.now());
                boolean expiresSoon = !isExpired && ChronoUnit.DAYS.between(LocalDate.now(), validTo) < 30;

                String keyAlg = cert.getPublicKey().getAlgorithm();
                int keySize = cert.getPublicKey() instanceof java.security.interfaces.RSAPublicKey rsaKey
                        ? rsaKey.getModulus().bitLength() : 0;
                boolean weakKey = "RSA".equals(keyAlg) && keySize < 2048;

                List<String> sans = extractSANs(cert);

                return new CertificateInfo(
                        file.getFileName().toString(),
                        cn,
                        subject,
                        issuer,
                        validFrom,
                        validTo,
                        keyAlg,
                        keySize,
                        sans,
                        isExpired,
                        expiresSoon,
                        weakKey
                );
            }
        } catch (Exception e) {
            log.warn("Failed to parse certificate {}: {}", file.getFileName(), e.getMessage());
            return null;
        }
    }

    /**
     * Извлечение CN из Subject.
     */
    private String extractCN(String subject) {
        for (String part : subject.split(",")) {
            String trimmed = part.trim();
            if (trimmed.startsWith("CN=")) {
                return trimmed.substring(3);
            }
        }
        return subject;
    }

    /**
     * Извлечение SAN (Subject Alternative Names).
     */
    private List<String> extractSANs(X509Certificate cert) {
        List<String> sans = new ArrayList<>();
        try {
            var sanList = cert.getSubjectAlternativeNames();
            if (sanList != null) {
                for (var san : sanList) {
                    Integer type = (Integer) san.get(0);
                    Object value = san.get(1);
                    if (type == 2) { // DNS
                        sans.add("DNS:" + value);
                    } else if (type == 7) { // IP
                        sans.add("IP:" + value);
                    } else if (type == 6) { // URI
                        sans.add("URI:" + value);
                    }
                }
            }
        } catch (Exception e) {
            log.debug("Failed to extract SANs: {}", e.getMessage());
        }
        return sans;
    }

    /**
     * Загрузка сертификата из файла (Upload).
     * @param fileName имя файла
     * @param content содержимое файла
     * @param folder целевая папка (trusted/rejected)
     * @return CertificateInfo загруженного сертификата
     */
    @Transactional
    public CertificateInfo uploadCertificate(String fileName, byte[] content, String folder) throws Exception {
        // Валидация размера (макс 1 MB)
        if (content.length > 1_048_576) {
            throw new IllegalArgumentException("Файл слишком большой (макс 1 MB)");
        }

        // Валидация расширения
        if (!fileName.endsWith(".der") && !fileName.endsWith(".cer")) {
            throw new IllegalArgumentException("Неподдерживаемый формат. Используйте .der или .cer");
        }

        // Парсинг для валидации
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        X509Certificate cert;
        try (InputStream is = new ByteArrayInputStream(content)) {
            cert = (X509Certificate) cf.generateCertificate(is);
        }

        // Проверка срока действия
        LocalDate validTo = cert.getNotAfter().toInstant()
                .atZone(ZoneId.systemDefault()).toLocalDate();
        if (validTo.isBefore(LocalDate.now())) {
            throw new IllegalArgumentException("Сертификат истёк " + validTo);
        }

        // Проверка ключа
        int keySize = cert.getPublicKey() instanceof java.security.interfaces.RSAPublicKey rsaKey
                ? rsaKey.getModulus().bitLength() : 0;
        if ("RSA".equals(cert.getPublicKey().getAlgorithm()) && keySize < 2048) {
            log.warn("Weak key detected: {} bits (recommended 2048+)", keySize);
            // Предупреждение, но не блокировка
        }

        // Сохранение файла
//        Path dir = Paths.get(pkiDir, folder);
//        Files.createDirectories(dir);
//        Path target = dir.resolve(fileName);
//        Files.write(target, content);
        Path target = safeCertPath(folder, fileName);

        CertificateInfo info = parseCertificate(target);
        // FIX §2.6: раньше actor=null, а currentActor() уходил в поле `entity` —
        // журнал фиксировал "system" вместо реального пользователя.
        auditService.handleAuditEvent(new AuditEvent(
                null,
                "Certificate",
                "UPLOAD",
                null,
                folder + ":" + fileName + " (CN: " + info.cn() + ")",
                currentActor(),   // ← actor
                null));
        log.info("Certificate uploaded: {} -> {}/{}", fileName, folder, info.cn());

        return info;
    }
    // AuditInterceptor — во все три publishEvent добавить пятым аргументом currentActor():
    private String currentActor() {
        var auth = org.springframework.security.core.context.SecurityContextHolder
                .getContext().getAuthentication();
        return (auth != null && auth.isAuthenticated()
                && !"anonymousUser".equals(auth.getName())) ? auth.getName() : "system";
    }

    /**
     * Удаление сертификата.
     */
    @Transactional
    public void deleteCertificate(String folder, String fileName) throws Exception {
        Path file = safeCertPath(folder, fileName);
        if (!Files.exists(file)) {
            throw new IllegalArgumentException("Сертификат не найден: " + fileName);
        }

        // Нельзя удалить активный сертификат сервера
        String activeCert = getActiveCertificateFileName();
        if ("own".equals(folder) && fileName.equals(getActiveOwnFileName().orElse(""))) {
            throw new IllegalArgumentException(
                    "Нельзя удалить активный сертификат сервера (сначала сбросьте активный)");
        }

        Files.delete(file);
        auditService.handleAuditEvent(new AuditEvent(
                null, "Certificate", "DELETE", null, folder + ":" + fileName
        ,currentActor(), null));
        log.info("Certificate deleted: {}/{}", folder, fileName);
    }
    /**
     * P1-4: активный сертификат (относительный путь от pki/): "" -> дефолт,
     * "own/<file>" -> из хранилища вкладки «Сертификаты». Читает UaCertificateManager.
     */
    public String getActiveCertificateFileName() {
        return settingRepository.findById(UaCertificateManager.ACTIVE_CERT_SETTING)
                .map(SystemSetting::getValue)
                .filter(v -> v != null && !v.isBlank())
                .orElse(DEFAULT_ACTIVE);
    }

    /** Имя файла в pki/own/, если активный именно оттуда (подсветка в комбобоксе UI). */
    public java.util.Optional<String> getActiveOwnFileName() {
        String active = getActiveCertificateFileName();
        return active.startsWith("own/")
                ? java.util.Optional.of(active.substring("own/".length()))
                : java.util.Optional.empty();
    }

    /** Сделать активным сертификат из pki/own/ (применяется при перезапуске приложения). */
    @Transactional
    public void setActiveOwnCertificate(String fileNameInOwn) {
        saveActivePath("own/" + fileNameInOwn,
                "own/" + fileNameInOwn + " (после рестарта)");
    }

    /** Сбросить активный на дефолт pki/server.der. */
    @Transactional
    public void resetActiveToDefault() {
        saveActivePath("", DEFAULT_ACTIVE + " (по умолчанию)");
    }

    private void saveActivePath(String relPath, String humanReadable) {
        SystemSetting setting = settingRepository
                .findById(UaCertificateManager.ACTIVE_CERT_SETTING)
                .orElseGet(() -> {
                    SystemSetting s = new SystemSetting();
                    s.setKey(UaCertificateManager.ACTIVE_CERT_SETTING);
                    return s;
                });
        setting.setValue(relPath);
        settingRepository.save(setting);

        auditService.handleAuditEvent(new AuditEvent(
                null, "Certificate", "UPDATE", null,
                "Активный сертификат: " + humanReadable,currentActor(), null));
        log.info("Активный сертификат -> {} (применится при перезапуске приложения)", humanReadable);
    }
    /**
     * Переместить сертификат из rejected в trusted (принять).
     */
    @Transactional
    public void acceptCertificate(String fileName) throws Exception {
        Path rejected = safeCertPath("rejected", fileName);
        Path trusted = safeCertPath("trusted", fileName);
        if (!Files.exists(rejected)) {
            throw new IllegalArgumentException("Сертификат не найден в rejected: " + fileName);
        }

        Files.createDirectories(trusted.getParent());
        Files.move(rejected, trusted, StandardCopyOption.REPLACE_EXISTING);

        auditService.handleAuditEvent(new AuditEvent(
                null, "Certificate", "ACCEPT", "rejected", "trusted:" + fileName
        ,currentActor(), null));
        log.info("Certificate accepted: {} -> trusted", fileName);
    }

    /**
     * Создать self-signed сертификат для OPC UA-сервера через Bouncy Castle.
     * Сохраняется в pki/own/ в форматах .pfx и .der.
     */
    @Transactional
    public CertificateInfo createSelfSignedCertificate() throws Exception {
        Path ownDir = Paths.get(pkiDir, "own");
        Files.createDirectories(ownDir);

        // Удаляем старые файлы, чтобы избежать конфликтов
        Files.deleteIfExists(ownDir.resolve("server.pfx"));
        Files.deleteIfExists(ownDir.resolve("server.der"));

        log.info("Generating self-signed UA server certificate via Bouncy Castle PKIX/CMS...");

        // Генерация через Bouncy Castle (CertificateGenerator)
        CertificateGenerator.KeyPairAndCertificate result = CertificateGenerator.generate(
                "OPC DA-UA Proxy",
                "OPCProxy",
                applicationUri,
                hostname,
                "127.0.0.1",
                3650,   // 10 лет
                2048    // RSA 2048
        );

        // Сохранение в DER (для Milo CertificateStore)
            CertificateGenerator.saveCertificateDer(result.certificate(), ownDir.resolve("server.der").toFile());

        // Сохранение в PKCS12 (для CertificateStore.Entry)
        CertificateGenerator.saveKeyStorePfx(
                result.keyPair(),
                result.certificate(),
                ownDir.resolve("server.pfx").toFile(),
                keystorePassword);
        // P1-4: новый сертификат СРАЗУ становится активным в конфигурации —
        // UaCertificateManager подхватит его при следующем (ре)старте приложения
        // (Settings -> Restart, режим inproc). Раньше ключ никто не читал.
        setActiveOwnCertificate("server.der");

        // Перезагрузить сертификат в UaCertificateManager
        CertificateInfo info = parseCertificate(ownDir.resolve("server.der"));
        auditService.handleAuditEvent(new AuditEvent(
                null, "Certificate",
                "CREATE",
                null,
                "self-signed:" +
                info.cn(),currentActor(), null));

        log.info("Self-signed certificate created and ACTIVATED (pending restart): {}", info.cn());
        return info;
    }



}