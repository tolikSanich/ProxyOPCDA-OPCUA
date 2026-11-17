package com.opcproxy.tags;

import com.opcproxy.core.SubscriptionState;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.enums.DataType;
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

class TagRegistrySubscriptionTest {

    private TagRepository repo;
    private ApplicationEventPublisher publisher;
    private TagRegistry registry;

    @BeforeEach
    void setUp() {
        repo = mock(TagRepository.class);
        publisher = mock(ApplicationEventPublisher.class);
        registry = new TagRegistry(publisher, repo);
        setField(registry, "ignoreTimestampOnlyChange", true);
    }

    private static void setField(Object target, String name, Object value) {
        try {
            var f = target.getClass().getDeclaredField(name);
            f.setAccessible(true);
            f.set(target, value);
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    private Tag daTag(long id, String name) {
        Tag t = new Tag();
        t.setId(id);
        t.setName(name);
        t.setSourceType(SourceType.DA);
        t.setDataType(DataType.DOUBLE);
        t.setUseDefaultValue(false);
        return t;
    }

    @Test
    void registered_tag_has_not_registered() {
        registry.registerTag(daTag(1L, "T1"));
        assertEquals(SubscriptionState.NOT_REGISTERED,
                registry.getTagValue(1L).orElseThrow().snapshot().subscriptionState());
    }

    @Test
    void good_becomes_connected() {
        registry.registerTag(daTag(1L, "T1"));
        registry.updateTagValue(1L, 42.0, "Good", Instant.now());
        assertEquals(SubscriptionState.CONNECTED,
                registry.getTagValue(1L).orElseThrow().snapshot().subscriptionState());
    }

    @Test
    void bad_not_connected_becomes_disconnected() {
        registry.registerTag(daTag(1L, "T1"));
        registry.updateTagValue(1L, null, "Bad_NotConnected", Instant.now());
        assertEquals(SubscriptionState.DISCONNECTED,
                registry.getTagValue(1L).orElseThrow().snapshot().subscriptionState());
    }

    @Test
    void bad_disabled_stays_connected() {
        registry.registerTag(daTag(1L, "T1"));
        registry.updateTagValue(1L, null, "Bad_Disabled", Instant.now());
        assertEquals(SubscriptionState.CONNECTED,
                registry.getTagValue(1L).orElseThrow().snapshot().subscriptionState());
    }

    @Test
    void bad_not_found_becomes_error() {
        registry.registerTag(daTag(1L, "T1"));
        registry.updateTagValue(1L, null, "Bad_NotFound", Instant.now());
        assertEquals(SubscriptionState.ERROR,
                registry.getTagValue(1L).orElseThrow().snapshot().subscriptionState());
    }

    @Test
    void event_carries_subscription_state() {
        registry.registerTag(daTag(1L, "T1"));
        registry.updateTagValue(1L, 42.0, "Good", Instant.now());
        verify(publisher).publishEvent(argThat(ev ->
                ev instanceof TagValueUpdatedEvent e
                        && e.getSubscriptionState() == SubscriptionState.CONNECTED));
    }

    @Test
    void sub_change_alone_triggers_event() {
        registry.registerTag(daTag(1L, "T1"));
        Instant t0 = Instant.now();
        registry.updateTagValue(1L, 42.0, "Good", t0);   // NOT_REGISTERED → CONNECTED
        clearInvocations(publisher);
        // значение и качество не меняются, sub тоже не меняется (CONNECTED→CONNECTED)
        registry.updateTagValue(1L, 42.0, "Good", t0.plusSeconds(1));
        verify(publisher, never()).publishEvent(any());
    }

    @Test
    void status_tag_always_connected() {
        Tag t = daTag(1L, "T1");
        t.setUseDefaultValue(true);
        registry.registerTag(t);
        when(repo.findById(1L)).thenReturn(Optional.of(t));

        registry.updateTagValue(1L, 42.0, "Good", Instant.now());
        var statusSnap = registry.getTagValueByName("T1_status").orElseThrow().snapshot();
        assertEquals(SubscriptionState.CONNECTED, statusSnap.subscriptionState());
    }
}