package com.opcproxy.opcua;

import com.opcproxy.config.OpcUaConfig;
import com.opcproxy.config.UaCertificateManager;
import org.eclipse.milo.opcua.sdk.server.EndpointConfig;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Endpoint'ы OPC UA: для каждой защищённой политики должны создаваться
 * endpoint'ы обоих режимов — Sign и SignAndEncrypt (клиенты со старыми
 * стеками умеют только подпись). None-endpoint присутствует всегда.
 */
class OpcUaServerManagerEndpointsTest {

    private OpcUaServerManager manager;
    private OpcUaConfig config;
    private UaCertificateManager certificateManager;

    @BeforeEach
    void setUp() {
        config = new OpcUaConfig();
        config.setHostname("localhost");
        certificateManager = mock(UaCertificateManager.class);
        when(certificateManager.getCertificate()).thenReturn(mock(X509Certificate.class));

        manager = new OpcUaServerManager(
                mock(UaSettingsApplier.class), config,
                mock(AddressSpaceBuilder.class), certificateManager,
                mock(com.opcproxy.opcua.history.UaHistoryProvider.class));
    }

    @SuppressWarnings("unchecked")
    private Set<EndpointConfig> createEndpoints() {
        return (Set<EndpointConfig>) ReflectionTestUtils.invokeMethod(
                manager, "createEndpointConfigs",
                mock(org.eclipse.milo.opcua.stack.core.security.CertificateManager.class));
    }

    @Test
    void basic256Sha256GetsBothSignAndSignAndEncrypt() {
        config.setEnabledPolicies(List.of("None", "Basic256Sha256"));

        Set<EndpointConfig> endpoints = createEndpoints();

        // None + Basic256Sha256/Sign + Basic256Sha256/SignAndEncrypt
        assertEquals(3, endpoints.size());
        assertTrue(has(endpoints, SecurityPolicy.None, MessageSecurityMode.None));
        assertTrue(has(endpoints, SecurityPolicy.Basic256Sha256, MessageSecurityMode.Sign));
        assertTrue(has(endpoints, SecurityPolicy.Basic256Sha256, MessageSecurityMode.SignAndEncrypt));
    }

    @Test
    void modesCanBeRestrictedViaConfig() {
        config.setEnabledPolicies(List.of("Basic256Sha256"));
        config.setSecurityModes(List.of("Sign"));

        Set<EndpointConfig> endpoints = createEndpoints();

        assertEquals(2, endpoints.size());
        assertTrue(has(endpoints, SecurityPolicy.Basic256Sha256, MessageSecurityMode.Sign));
        assertFalse(has(endpoints, SecurityPolicy.Basic256Sha256, MessageSecurityMode.SignAndEncrypt));
    }

    @Test
    void unknownPolicyIsSkippedWithoutFailure() {
        config.setEnabledPolicies(List.of("BogusPolicy", "Basic256Sha256"));

        Set<EndpointConfig> endpoints = createEndpoints();

        assertEquals(3, endpoints.size());
        assertTrue(has(endpoints, SecurityPolicy.Basic256Sha256, MessageSecurityMode.Sign));
    }

    @Test
    void resolveSecurityModesParsesNormalizesAndFallsBack() {
        assertEquals(List.of(MessageSecurityMode.Sign, MessageSecurityMode.SignAndEncrypt),
                OpcUaServerManager.resolveSecurityModes(List.of("Sign", "SignAndEncrypt")));
        assertEquals(List.of(MessageSecurityMode.SignAndEncrypt),
                OpcUaServerManager.resolveSecurityModes(List.of(" sign_and_encrypt ")));
        // дубликаты и мусор
        assertEquals(List.of(MessageSecurityMode.Sign),
                OpcUaServerManager.resolveSecurityModes(List.of("Sign", "sign", "None", "junk")));
        // пустое/мусорное → оба режима
        assertEquals(List.of(MessageSecurityMode.Sign, MessageSecurityMode.SignAndEncrypt),
                OpcUaServerManager.resolveSecurityModes(List.of()));
        assertEquals(List.of(MessageSecurityMode.Sign, MessageSecurityMode.SignAndEncrypt),
                OpcUaServerManager.resolveSecurityModes(null));
    }

    private static boolean has(Set<EndpointConfig> endpoints,
                               SecurityPolicy policy, MessageSecurityMode mode) {
        return endpoints.stream().anyMatch(e ->
                e.getSecurityPolicy() == policy && e.getSecurityMode() == mode);
    }
}