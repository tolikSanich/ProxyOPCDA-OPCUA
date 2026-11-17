package com.opcproxy.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SubscriptionStateTest {

    @Test
    void values_count() {
        assertEquals(4, SubscriptionState.values().length);
    }

    @Test
    void from_quality_null_is_not_registered() {
        assertEquals(SubscriptionState.NOT_REGISTERED, SubscriptionState.fromQuality(null));
    }

    @Test
    void from_quality_good_and_uncertain_are_connected() {
        assertEquals(SubscriptionState.CONNECTED, SubscriptionState.fromQuality("Good"));
        assertEquals(SubscriptionState.CONNECTED, SubscriptionState.fromQuality("Good_LocalOverride"));
        assertEquals(SubscriptionState.CONNECTED, SubscriptionState.fromQuality("Uncertain_Substituted"));
        assertEquals(SubscriptionState.CONNECTED, SubscriptionState.fromQuality("Uncertain_DependencyUncertain"));
    }

    @Test
    void from_quality_bad_disabled_stays_connected() {
        // Конфигурационное состояние, не транспортное.
        assertEquals(SubscriptionState.CONNECTED, SubscriptionState.fromQuality("Bad_Disabled"));
    }

    @Test
    void from_quality_not_connected_and_dep_unavailable_are_disconnected() {
        assertEquals(SubscriptionState.DISCONNECTED, SubscriptionState.fromQuality("Bad_NotConnected"));
        assertEquals(SubscriptionState.DISCONNECTED, SubscriptionState.fromQuality("Bad_DependencyUnavailable"));
    }

    @Test
    void from_quality_other_bad_are_error() {
        assertEquals(SubscriptionState.ERROR, SubscriptionState.fromQuality("Bad_NotFound"));
        assertEquals(SubscriptionState.ERROR, SubscriptionState.fromQuality("Bad_CommunicationFailure"));
        assertEquals(SubscriptionState.ERROR, SubscriptionState.fromQuality("Bad_DataLost"));
        assertEquals(SubscriptionState.ERROR, SubscriptionState.fromQuality("Bad_DependencyBad"));
        assertEquals(SubscriptionState.ERROR, SubscriptionState.fromQuality("Bad_Configuration"));
        assertEquals(SubscriptionState.ERROR, SubscriptionState.fromQuality("Bad_CalculationError"));
        assertEquals(SubscriptionState.ERROR, SubscriptionState.fromQuality("Bad_TypeMismatch"));
    }
}