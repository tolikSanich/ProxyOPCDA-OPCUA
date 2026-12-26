package com.opcproxy.tags;

import com.opcproxy.core.SubscriptionState;
import com.opcproxy.core.Variant;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

/** Единый предикат статистики: транспорт + качество (TG-02). */
class TagValueSnapshotStatsGoodTest {

    private static TagValueSnapshot snap(String quality, SubscriptionState sub) {
        return new TagValueSnapshot("T", Variant.valueOf(1), quality, Instant.now(), sub);
    }

    @Test
    void good_and_connected_counts_as_good() {
        assertTrue(snap("Good", SubscriptionState.CONNECTED).statsGood());
        assertTrue(snap("Good_LocalOverride", SubscriptionState.CONNECTED).statsGood());
    }

    @Test
    void force_good_does_not_mask_broken_transport() {
        // Bad_DeviceFailure + FORCE_GOOD → качество Good, транспорт ERROR
        assertFalse(snap("Good", SubscriptionState.ERROR).statsGood());
        assertFalse(snap("Good", SubscriptionState.DISCONNECTED).statsGood());
        assertFalse(snap("Good", SubscriptionState.NOT_REGISTERED).statsGood());
    }

    @Test
    void uncertain_is_not_good_in_stats() {
        assertFalse(snap("Uncertain", SubscriptionState.CONNECTED).statsGood());
        assertFalse(snap("Uncertain_Substituted", SubscriptionState.CONNECTED).statsGood());
    }

    @Test
    void bad_is_not_good() {
        assertFalse(snap("Bad_NotConnected", SubscriptionState.DISCONNECTED).statsGood());
        assertFalse(snap("Bad_Disabled", SubscriptionState.CONNECTED).statsGood());
    }

    @Test
    void unknown_quality_is_not_good() {
        assertFalse(snap("SomethingOdd", SubscriptionState.CONNECTED).statsGood());
        // Снимок не принимает null-quality (requireNonNull в каноническом
        // конструкторе), поэтому null-tolerance проверяем на статическом
        // предикате — его вызывают с сырыми полями события, где null возможен.
        assertFalse(TagValueSnapshot.statsGood(SubscriptionState.CONNECTED, null));
        assertFalse(TagValueSnapshot.statsGood(null, "Good"));
    }

    @Test
    void static_and_instance_agree() {
        var s = snap("Good", SubscriptionState.ERROR);
        assertEquals(TagValueSnapshot.statsGood(s.subscriptionState(), s.quality()), s.statsGood());
    }
}