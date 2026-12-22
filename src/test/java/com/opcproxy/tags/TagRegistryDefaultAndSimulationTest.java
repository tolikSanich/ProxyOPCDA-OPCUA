package com.opcproxy.tags;

import com.opcproxy.core.SubscriptionState;
import com.opcproxy.opcda.async.TagConfigChangedEvent;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.enums.DataType;
import com.opcproxy.persistence.enums.DefaultQualityMode;
import com.opcproxy.persistence.enums.SourceType;
import com.opcproxy.persistence.repository.TagRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * TG-02/TG-03: default value и его блокировки.
 * 6.1: снятие имитации возвращает реальное значение, а не оставляет Uncertain.
 */
class TagRegistryDefaultAndSimulationTest {

    private ApplicationEventPublisher publisher;
    private TagRepository repo;
    private TagRegistry registry;
    private Tag tag;

    @BeforeEach
    void setUp() {
        publisher = mock(ApplicationEventPublisher.class);
        repo = mock(TagRepository.class);
        registry = new TagRegistry(publisher, repo);

        tag = new Tag();
        tag.setId(1L);
        tag.setName("T1");
        tag.setSourceType(SourceType.DA);
        tag.setDataType(DataType.INT32);
        tag.setEnabled(true);
        tag.setSimulated(false);
        when(repo.findById(1L)).thenReturn(Optional.of(tag));
    }

    private TagRegistry.TagValue value() {
        return registry.getTagValue(1L).orElseThrow();
    }

    private void withDefault(String raw, DefaultQualityMode mode) {
        tag.setUseDefaultValue(true);
        tag.setDefaultValue(raw);
        tag.setDefaultQualityMode(mode);
        registry.registerTag(tag);
    }

    // ---------- default value ----------

    @Test
    void default_applied_on_device_failure_with_force_good() {
        withDefault("42", DefaultQualityMode.FORCE_GOOD);

        registry.updateTagValue(1L, 0, "Bad_DeviceFailure", Instant.now(), TagUpdateSource.DA);

        assertEquals(42, value().getValue());
        assertEquals("Good", value().getQuality());
    }

    @Test
    void force_good_does_not_mask_subscription_state() {
        withDefault("42", DefaultQualityMode.FORCE_GOOD);

        registry.updateTagValue(1L, 0, "Bad_DeviceFailure", Instant.now(), TagUpdateSource.DA);

        assertNotEquals(SubscriptionState.CONNECTED, value().snapshot().subscriptionState(),
                "TG-02: FORCE_GOOD красит качество, но не подменяет состояние подписки");
    }

    @Test
    void default_not_applied_on_connection_loss() {
        withDefault("42", DefaultQualityMode.FORCE_GOOD);

        registry.updateTagValue(1L, null, "Bad_NotConnected", Instant.now(), TagUpdateSource.DA);

        assertEquals("Bad_NotConnected", value().getQuality());
        assertNull(value().getValue());
    }

    @Test
    void default_not_applied_on_disabled_and_user_disconnect() {
        withDefault("42", DefaultQualityMode.FORCE_GOOD);

        registry.updateTagValue(1L, null, "Bad_Disabled", Instant.now(), TagUpdateSource.SYSTEM);
        assertEquals("Bad_Disabled", value().getQuality());

        registry.updateTagValue(1L, null, "Bad_DisconnectedByUser", Instant.now(), TagUpdateSource.SYSTEM);
        assertEquals("Bad_DisconnectedByUser", value().getQuality());
    }

    @Test
    void default_applied_on_registration_for_filtered_items() {
        withDefault("42", DefaultQualityMode.KEEP_ORIGINAL);

        assertEquals(42, value().getValue(),
                "TG-03: отфильтрованный из подписки item получает default сразу при регистрации");
    }

    @Test
    void status_tag_created_only_with_default_value() {
        withDefault("42", DefaultQualityMode.FORCE_GOOD);
        assertTrue(registry.getTagValueByName("T1_status").isPresent());

        tag.setUseDefaultValue(false);
        registry.onTagConfigChanged(new TagConfigChangedEvent(1L, null));
        assertTrue(registry.getTagValueByName("T1_status").isEmpty());
    }

    // ---------- 6.1: снятие имитации ----------

    @Test
    void disabling_simulation_restores_real_value() {
        tag.setSimulated(true);
        registry.registerTag(tag);

        // симулятор пишет видимое, DA уходит в underlying
        registry.updateTagValue(1L, 777, "Uncertain_Substituted", Instant.now(), TagUpdateSource.SIMULATION);
        registry.updateTagValue(1L, 12, "Good", Instant.now(), TagUpdateSource.DA);
        assertEquals(777, value().getValue());

        tag.setSimulated(false);
        registry.onTagConfigChanged(new TagConfigChangedEvent(1L, null));

        assertEquals(12, value().getValue(), "видимое значение должно вернуться к реальному DA");
        assertEquals("Good", value().getQuality());
        assertFalse(value().snapshot().simulated());
    }

    @Test
    void disabling_simulation_without_real_data_goes_bad_no_data() {
        tag.setSimulated(true);
        registry.registerTag(tag);
        registry.updateTagValue(1L, 777, "Uncertain_Substituted", Instant.now(), TagUpdateSource.SIMULATION);

        tag.setSimulated(false);
        registry.onTagConfigChanged(new TagConfigChangedEvent(1L, null));

        assertEquals("Bad_NoData", value().getQuality());
        assertNull(value().getValue());
    }

    @Test
    void late_simulation_tick_is_ignored_after_disable() {
        tag.setSimulated(true);
        registry.registerTag(tag);
        registry.updateTagValue(1L, 12, "Good", Instant.now(), TagUpdateSource.DA);

        tag.setSimulated(false);
        registry.onTagConfigChanged(new TagConfigChangedEvent(1L, null));

        // tick, уже бывший в полёте на момент cancel(false)
        registry.updateTagValue(1L, 777, "Uncertain_Substituted", Instant.now(), TagUpdateSource.SIMULATION);

        assertEquals(12, value().getValue());
        assertEquals("Good", value().getQuality());
    }

    @Test
    void restore_publishes_event_for_subscribers() {
        tag.setSimulated(true);
        registry.registerTag(tag);
        registry.updateTagValue(1L, 777, "Uncertain_Substituted", Instant.now(), TagUpdateSource.SIMULATION);
        registry.updateTagValue(1L, 12, "Good", Instant.now(), TagUpdateSource.DA);
        clearInvocations(publisher);

        tag.setSimulated(false);
        registry.onTagConfigChanged(new TagConfigChangedEvent(1L, null));

        verify(publisher, atLeastOnce()).publishEvent(any(TagValueUpdatedEvent.class));
    }
}