package com.opcproxy.opcua;

import com.opcproxy.config.OpcUaConfig;
import com.opcproxy.config.UaCertificateManager;
import com.opcproxy.opcua.history.UaHistoryProvider;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bouncycastle.asn1.x500.X500Name;
import org.eclipse.milo.opcua.sdk.server.EndpointConfig;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfig;
import org.eclipse.milo.opcua.sdk.server.identity.AnonymousIdentityValidator;
import org.eclipse.milo.opcua.sdk.server.identity.CompositeValidator;
import org.eclipse.milo.opcua.sdk.server.identity.UsernameIdentityValidator;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.security.*;
import org.eclipse.milo.opcua.stack.core.transport.TransportProfile;
import org.eclipse.milo.opcua.stack.core.types.builtin.ByteString;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.transport.server.OpcServerTransportFactory;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransport;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransportConfig;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyPair;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Component
@RequiredArgsConstructor
    public class OpcUaServerManager implements DisposableBean {
    private final UaSettingsApplier uaSettingsApplier;
    private final OpcUaConfig config;
    private final AddressSpaceBuilder addressSpaceBuilder;
    private final UaCertificateManager uaCertificateManager;  // Lombok подхватит
    private final UaHistoryProvider uaHistoryProvider;
    @Getter
    private volatile OpcUaServer server;
    private final Set<X509Certificate> trustedCertificates =
            ConcurrentHashMap.newKeySet();
    private volatile boolean started = false;

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (started) return;
        log.warn("OpcUaServerManager.start() entered on thread {}", Thread.currentThread().getName());
        started = true;
        try {
            doStart();
        } catch (Exception e) {
            // D6-фикс + расширение: любая ошибка UA (Exception или Error —
            // NoClassDefFoundError, LinkageError из BC/Milo) видна в логе
            // и НЕ валит приложение (DA/Web/REST продолжают работать)
            log.error("❌ OPC UA server start FAILED — приложение работает БЕЗ OPC UA. "
                    + "Причина: {}", e.getMessage(), e);
        }
    }
    public String getHostname() {
        return hostname();
    }

    private void doStart() throws Exception {
        if (server != null) {
            log.warn("OPC UA server already started");
            return;
        }

        // B.1: точка входа — единственная строка, доказывающая, что listener дошёл до doStart
        log.info("Starting OPC UA server (hostname={}, port={}, config from yml)…",
                hostname(), config.getPort());

        try {
            // P0-1 (вариант 1): БД поверх yml ДО построения конфига
            uaSettingsApplier.applyFromDb(config);
            log.info("OPC UA settings applied: port={}, policies={}, anonymous={}",
                    config.getPort(), config.getEnabledPolicies(), config.isAllowAnonymous());

            // ТЗ §5.5.2: сертификат
            uaCertificateManager.ensureCertificate();
            log.info("UA certificate ready: source={}, subject={}",
                    uaCertificateManager.getActiveSource(),
                    uaCertificateManager.getCertificate().getSubjectX500Principal().getName());

            // --- Сертификат сервера ---
            var certificateStore = new MemoryCertificateStore();
            var entry = new CertificateStore.Entry(
                    uaCertificateManager.getKeyPair().getPrivate(),
                    new X509Certificate[]{ uaCertificateManager.getCertificate() });
            certificateStore.set(NodeIds.RsaSha256ApplicationCertificateType, entry);

            var trustListManager = new MemoryTrustListManager();
            loadTrustedCertificates(trustListManager);

            var certificateValidator = config.isTrustAllClients()
                    ? new CertificateValidator.InsecureCertificateValidator()
                    : new TrustListCertificateValidator(trustedCertificates);


            if (config.isTrustAllClients()) {
                log.warn("OPC UA: trustAllClients=true — сертификаты клиентов НЕ проверяются "
                        + "(режим стенда). Для прода выключите в Settings → OPC UA.");
            }
            if (!config.isTrustAllClients() && trustedCertificates.isEmpty()) {
                log.warn("OPC UA: trustAllClients=false, но pki/trusted ПУСТ — все клиенты "
                        + "будут отклонены. Доверьте сертификаты клиентов "
                        + "(Settings → Сертификаты → Trusted) и перезапустите приложение.");
            }

            CertificateFactory certificateFactory = new CertificateFactory() {
                @Override public java.security.KeyPair createKeyPair(NodeId certificateTypeId) {
                    throw new UnsupportedOperationException("Certificate is pre-provisioned");
                }
                @Override public java.security.cert.X509Certificate[] createCertificateChain(
                        NodeId certificateTypeId, KeyPair keyPair) {
                    throw new UnsupportedOperationException("Certificate is pre-provisioned");
                }
                @Override public ByteString createSigningRequest(NodeId certificateTypeId,
                                                                 KeyPair keyPair, X500Name subjectName, String sanUri,
                                                                 List<String> dnsNames, List<String> ipAddresses) {
                    throw new UnsupportedOperationException("CSR not supported");
                }
            };

            var quarantine = new MemoryCertificateQuarantine();
            var group = new DefaultCertificateGroup(trustListManager,
                    certificateStore, quarantine, certificateValidator);

            certificateFactory.createMissingCertificates(group);

            // === ИСПРАВЛЕНИЕ: Конструктор DefaultCertificateManager теперь принимает только group ===
            var certificateManager = new DefaultCertificateManager(group);

            java.util.List<org.eclipse.milo.opcua.sdk.server.identity.IdentityValidator> validators =
                    new java.util.ArrayList<>();
            if (config.isAllowAnonymous()) {
                validators.add(new AnonymousIdentityValidator());
            }
            final String cfgUser = config.getUsername();
            final String cfgPass = config.getPassword();
            if (cfgUser != null && !cfgUser.isBlank() && cfgPass != null && !cfgPass.isBlank()) {
                validators.add(new UsernameIdentityValidator(auth ->
                        cfgUser.equals(auth.getUsername()) && cfgPass.equals(auth.getPassword())));
            }
            if (validators.isEmpty()) {
                log.warn("OPC UA: allowAnonymous=false и логин/пароль не заданы — "
                        + "сервер ОТКЛОНИТ всех клиентов (настройте Settings → OPC UA)");
            }
            var identityValidator = validators.size() == 1
                    ? validators.get(0)
                    : new CompositeValidator(validators.toArray(
                    new org.eclipse.milo.opcua.sdk.server.identity.IdentityValidator[0]));

            OpcUaServerConfig serverConfig = OpcUaServerConfig.builder()
                    .setApplicationName(LocalizedText.english(config.getApplicationName()))
                    .setApplicationUri(config.getApplicationUri())
                    .setProductUri(config.getApplicationUri())
                    .setIdentityValidator(identityValidator)
                    .setCertificateManager(certificateManager)
                    .setEndpoints(createEndpointConfigs(certificateManager))
                    .build();

            OpcServerTransportFactory transportFactory = transportProfile -> {
                if (transportProfile == TransportProfile.TCP_UASC_UABINARY) {
                    return new OpcTcpServerTransport(OpcTcpServerTransportConfig.newBuilder().build());
                }
                throw new IllegalArgumentException("Unsupported transport: " + transportProfile);
            };

            server = new OpcUaServer(serverConfig, transportFactory);
            log.info("Milo OpcUaServer instance created — building AddressSpace…");

            addressSpaceBuilder.build(server);
            log.info("AddressSpace built — starting server (bind :{})…", config.getPort());

// P0-Historian: провайдер привязывается только к серверу.
// CustomNamespace получит его сам через UaHistoryProvider.getInstance().
            uaHistoryProvider.bind(server);
            var historyServiceSet =
                    new com.opcproxy.opcua.history.HistoryAttributeServiceSet(server, uaHistoryProvider);
            server.getConfig().getEndpoints().stream()
                    .map(e -> org.eclipse.milo.opcua.stack.core.util.EndpointUtil.getPath(e.getEndpointUrl()))
                    .filter(p -> !p.endsWith("/discovery"))
                    .distinct()
                    .forEach(p -> server.addServiceSet(p, historyServiceSet));

            try {
                server.startup().get();
                log.info("✅ OPC UA server started at opc.tcp://{}:{}",
                        hostname(), config.getPort());
            } catch (Exception e) {
                // B.2: полный stacktrace — диагноз «Address already in use»
                // и другие bind-fail больше не теряются
                OpcUaServer failed = server;
                server = null;
                try { if (failed != null) failed.shutdown().get(); } catch (Exception ignore) {}
                log.error("❌ OPC UA server FAILED to start (bind :{}): {}",
                        config.getPort(), e.getMessage(), e);
                throw e;
            }
        } catch (Exception e) {
            // B.3: если что-то отвалилось до внутреннего try (например, Milo не смог
            // создать CertificateStore.Entry или loadTrustedCertificates)
            log.error("❌ OPC UA doStart() aborted at pre-startup stage: {}", e.getMessage(), e);
            throw e;
        }
    }
    /**
     * Загрузка доверенных сертификатов из pki/trusted/.
     */
    private void loadTrustedCertificates(MemoryTrustListManager trustListManager) {
        Path trustedDir = Paths.get(config.getTrustStoreDir());
        if (!Files.exists(trustedDir)) return;
        try {
            Files.list(trustedDir)
                    .filter(p -> p.toString().endsWith(".der") || p.toString().endsWith(".cer"))
                    .forEach(p -> {
                        try {
                            java.security.cert.CertificateFactory cf =
                                    java.security.cert.CertificateFactory.getInstance("X.509");
                            try (InputStream is = Files.newInputStream(p)) {
                                X509Certificate cert = (X509Certificate) cf.generateCertificate(is);
                                trustListManager.addTrustedCertificate(cert);
                                trustedCertificates.add(cert);          // FIX §2.4
                                log.info("Loaded trusted certificate: {}", p.getFileName());
                            }
                        } catch (Exception e) {
                            log.warn("Failed to load certificate {}: {}", p.getFileName(), e.getMessage());
                        }
                    });
        } catch (IOException e) {
            log.error("Failed to list trusted certificates", e);
        }
    }

    public synchronized void stop() {
        OpcUaServer s = server;
        server = null;
        if (s != null) {
            try {
                s.shutdown().get();
                log.info("OPC UA server stopped");
            } catch (Exception e) {
                log.warn("Error during OPC UA server shutdown (server may not have been started): {}", e.getMessage());
            }
        }
    }

    public boolean isRunning() { return server != null; }
    public int getBindPort() { return config.getPort(); }

    @Override
    public void destroy() {
        stop();
    }

    // + импорты: java.util.ArrayList, java.util.HashMap, java.util.Locale, java.util.Map

    /**
     * P0-фикс старта (лог 29.09 23:57:12): имена политик из БД/yml больше НЕ
     * проходят через SecurityPolicy.valueOf() — неизвестное имя валило приложение.
     * Теперь единственный источник истины — сам enum (SecurityPolicy.values()).
     * Нормализация (lowercase, без '_') переживает переименования констант Milo
     * к URI-виду и легаси-значения в БД (Aes256Sha256RsaPss <-> Aes256_Sha256_RsaPss).
     */
    private Set<EndpointConfig> createEndpointConfigs(CertificateManager certificateManager) {
        Map<String, SecurityPolicy> byName = new HashMap<>();
        for (SecurityPolicy p : SecurityPolicy.values()) {
            byName.put(normalizePolicy(p.name()), p);
        }

        Set<EndpointConfig> endpoints = new LinkedHashSet<>();
        String endpointHostname = config.getHostname();
        if (endpointHostname == null || endpointHostname.isBlank()) {
            endpointHostname = hostname(); // fallback
        }
        // None — всегда (базовый endpoint стенда, ТЗ §7)
        endpoints.add(EndpointConfig.newBuilder()
                .setHostname(endpointHostname)
                .setBindAddress("0.0.0.0")
                .setBindPort(config.getPort())
                .setTransportProfile(TransportProfile.TCP_UASC_UABINARY)
                .setSecurityPolicy(SecurityPolicy.None)
                .setSecurityMode(MessageSecurityMode.None)
                .build());

        if (uaCertificateManager.getCertificate() != null) {
            List<MessageSecurityMode> modes = resolveSecurityModes(config.getSecurityModes());
            List<String> applied = new ArrayList<>();
            for (String raw : config.getEnabledPolicies()) {
                SecurityPolicy policy = byName.get(normalizePolicy(raw));
                if (policy == null) {
                    // отравленное имя из БД: WARN + пропуск, старт НЕ срывается
                    log.warn("OPC UA: политика '{}' не поддерживается Milo — endpoint не создан", raw);
                    continue;
                }
                if (policy == SecurityPolicy.None) continue;   // уже добавлен выше
                // Sign и SignAndEncrypt — отдельные endpoint'ы одной политики:
                // клиенты, умеющие только подпись (без шифрования), тоже подключатся
                for (MessageSecurityMode mode : modes) {
                    endpoints.add(EndpointConfig.newBuilder()
                            .setHostname(endpointHostname)
                            .setBindAddress("0.0.0.0")
                            .setBindPort(config.getPort())
                            .setTransportProfile(TransportProfile.TCP_UASC_UABINARY)
                            .setSecurityPolicy(policy)
                            .setSecurityMode(mode)
                            .setCertificate(uaCertificateManager.getCertificate())
                            .build());
                    applied.add(policy.name() + "/" + mode);
                }
            }
            log.info("UA secure endpoints enabled: {}", applied);
        }
        return endpoints;
    }

    /**
     * Парсинг режимов сообщений из конфига/БД. Поддерживаются только Sign и
     * SignAndEncrypt (None живёт на отдельном endpoint'е). Пустой/мусорный
     * список → дефолт [Sign, SignAndEncrypt], чтобы защищённые политики
     * не остались без endpoint'ов.
     */
    static List<MessageSecurityMode> resolveSecurityModes(List<String> raw) {
        List<MessageSecurityMode> modes = new ArrayList<>();
        if (raw != null) {
            for (String s : raw) {
                String n = s == null ? "" : s.replace("_", "").trim().toLowerCase(Locale.ROOT);
                MessageSecurityMode mode = switch (n) {
                    case "sign" -> MessageSecurityMode.Sign;
                    case "signandencrypt" -> MessageSecurityMode.SignAndEncrypt;
                    default -> null;
                };
                if (mode == null) {
                    if (!n.isEmpty()) {
                        log.warn("OPC UA: режим безопасности '{}' не поддерживается — пропущен", s);
                    }
                } else if (!modes.contains(mode)) {
                    modes.add(mode);
                }
            }
        }
        if (modes.isEmpty()) {
            modes.add(MessageSecurityMode.Sign);
            modes.add(MessageSecurityMode.SignAndEncrypt);
        }
        return modes;
    }

    /** lowercase без '_' и пробелов — устойчивое сравнение имён политик. */
    private static String normalizePolicy(String s) {
        return s == null ? "" : s.replace("_", "").trim().toLowerCase(Locale.ROOT);
    }

    private static String hostname() {
        try { return InetAddress.getLocalHost().getHostName(); }
        catch (Exception e) { return "localhost"; }
    }
// ==================================================================
    // FIX §2.4 (FR-UA-02/FR-UA-03): валидация клиентских сертификатов
    // по pki/trusted. Контракт сверен с Milo 1.1.6 (исходник интерфейса):
    //   void validateCertificateChain(List<X509Certificate>,
    //           @Nullable String applicationUri,
    //           @Nullable String[] validHostnames) throws UaException
    // Сравнение — по SHA-1 thumbprint (стандартный идентификатор
    // сертификата в OPC UA): сертификат с диска и сертификат из
    // SecureChannel — разные реализации X509Certificate, equals() между
    // ними ненадёжен.
    // ==================================================================
    static final class TrustListCertificateValidator implements CertificateValidator {

        private final Set<String> trustedThumbprints = new HashSet<>();

        TrustListCertificateValidator(Set<X509Certificate> trusted) {
            for (X509Certificate c : trusted) {
                String tp = thumbprint(c);
                if (tp != null) trustedThumbprints.add(tp);
            }
        }

        @Override
        public void validateCertificateChain(
                List<X509Certificate> certificateChain,
                String applicationUri,
                String[] validHostnames) throws UaException {

            // Контракт (javadoc интерфейса): end-entity — индекс 0
            X509Certificate certificate = certificateChain.get(0);

            try {
                certificate.checkValidity();   // просроченный/недействующий — отказ
            } catch (CertificateException e) {
                throw new UaException(StatusCodes.Bad_CertificateInvalid,
                        "Сертификат клиента недействителен по времени: "
                                + certificate.getSubjectX500Principal().getName()
                                + " (" + e.getMessage() + ")");
            }

            String tp = thumbprint(certificate);
            if (tp == null || !trustedThumbprints.contains(tp)) {
                throw new UaException(StatusCodes.Bad_CertificateUntrusted,
                        "Сертификат клиента НЕ доверенный: "
                                + certificate.getSubjectX500Principal().getName()
                                + ". Добавьте его в pki/trusted "
                                + "(Settings → Сертификаты) и перезапустите приложение.");
            }
        }

        /** SHA-1 thumbprint DER-представления, hex. */
        private static String thumbprint(X509Certificate cert) {
            try {
                return HexFormat.of().formatHex(
                        MessageDigest.getInstance("SHA-1").digest(cert.getEncoded()));
            } catch (Exception e) {
                log.warn("Thumbprint computation failed: {}", e.getMessage());
                return null;
            }
        }
    }
}

