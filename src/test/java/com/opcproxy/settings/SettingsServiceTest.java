package com.opcproxy.settings;

import com.opcproxy.persistence.entity.SystemSetting;
import com.opcproxy.persistence.repository.SystemSettingRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Поведение SettingsService после выноса в core + архитектурный guard. */
class SettingsServiceTest {

    private SystemSettingRepository repo;
    private SettingsService service;

    private static SystemSetting kv(String k, String v) {
        SystemSetting s = new SystemSetting();
        s.setKey(k);
        s.setValue(v);
        return s;
    }

    @BeforeEach
    void setUp() {
        repo = mock(SystemSettingRepository.class);
        service = new SettingsService(repo);
    }

    @Test
    void getSettings_strips_section_prefix() {
        when(repo.findAll()).thenReturn(List.of(
                kv("mqtt.enabled", "true"), kv("opcua.port", "4840")));
        Map<String, String> s = service.getSettings("mqtt");
        assertEquals("true", s.get("enabled"));
        assertFalse(s.containsKey("port"));
    }

    @Test
    void defaults_overridden_by_stored() {
        when(repo.findAll()).thenReturn(List.of(kv("opcua.port", "4841")));
        assertEquals("4841", service.getOpcUaSettings().get("port"));
        assertEquals("Basic256Sha256", service.getOpcUaSettings().get("enabledPolicies"));
    }

    @Test
    void saveSettings_builds_full_key() {
        when(repo.findById(any())).thenReturn(Optional.empty());
        service.saveSettings("mqtt", Map.of("qos", "2"));
        verify(repo).save(argThat(s -> "mqtt.qos".equals(s.getKey()) && "2".equals(s.getValue())));
    }

    @Test
    void deleteSetting_delegates() {
        service.deleteSetting("mqtt.qos");
        verify(repo).deleteById("mqtt.qos");
    }

    @Test
    void lives_in_core_not_ui() {
        assertEquals("com.opcproxy.settings", SettingsService.class.getPackageName());
    }
}