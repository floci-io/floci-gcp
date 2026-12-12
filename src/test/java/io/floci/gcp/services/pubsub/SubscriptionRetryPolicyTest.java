package io.floci.gcp.services.pubsub;

import com.google.protobuf.Duration;
import com.google.protobuf.util.Durations;
import com.google.pubsub.v1.RetryPolicy;
import io.floci.gcp.core.common.GcpException;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SubscriptionRetryPolicyTest {

    @Test
    void restPolicyWithProtoFieldNamesIsStoredUnderTheJsonNames() {
        Map<String, Object> rest = new LinkedHashMap<>();
        rest.put("minimum_backoff", "15s");
        rest.put("maximum_backoff", "100s");

        Map<String, Object> stored = SubscriptionRetryPolicy.toStored(rest);

        assertEquals(Map.of("minimumBackoff", "15s", "maximumBackoff", "100s"), stored);
        assertEquals(RetryPolicy.newBuilder().setMinimumBackoff(Durations.fromSeconds(15))
                .setMaximumBackoff(Durations.fromSeconds(100)).build(), SubscriptionRetryPolicy.toProto(stored));
        assertEquals(TimeUnit.SECONDS.toNanos(15), SubscriptionRetryPolicy.pushBackoffNanos(stored, 1));
    }

    @Test
    void laterSpellingOfOneFieldWins() {
        Map<String, Object> rest = new LinkedHashMap<>();
        rest.put("minimum_backoff", "15s");
        rest.put("minimumBackoff", "20s");

        assertEquals(Map.of("minimumBackoff", "20s", "maximumBackoff", "600s"),
                SubscriptionRetryPolicy.toStored(rest));
    }

    @Test
    void backoffOutsideZeroToTenMinutesIsRefused() {
        assertRefused("The value for minimum_backoff is out of bounds. You passed 10m1s in the request,"
                + " but the value must be between 0 and 10m.", policy(601L, null));
        assertRefused("The value for maximum_backoff is out of bounds. You passed 10m1s in the request,"
                + " but the value must be between 0 and 10m.", policy(null, 601L));
        assertRefused("The value for minimum_backoff is out of bounds. You passed -1s in the request,"
                + " but the value must be between 0 and 10m.", policy(-1L, null));
        assertRefused("The value for maximum_backoff is out of bounds. You passed -1s in the request,"
                + " but the value must be between 0 and 10m.", policy(null, -1L));

        assertEquals(Map.of("minimumBackoff", "0s", "maximumBackoff", "0s"),
                SubscriptionRetryPolicy.toStored(true, policy(0L, 0L)));
        assertEquals(Map.of("minimumBackoff", "600s", "maximumBackoff", "600s"),
                SubscriptionRetryPolicy.toStored(true, policy(600L, 600L)));
    }

    @Test
    void maximumBelowTheMinimumIsRefused() {
        assertRefused("The specified maximum_backoff 50s cannot be smaller than minimum_backoff 1m40s.",
                policy(100L, 50L));
    }

    @Test
    void unsetMinimumFollowsAMaximumBelowTenSeconds() {
        assertEquals(Map.of("minimumBackoff", "5s", "maximumBackoff", "5s"),
                SubscriptionRetryPolicy.toStored(true, policy(null, 5L)));
        assertEquals(Map.of("minimumBackoff", "0s", "maximumBackoff", "0s"),
                SubscriptionRetryPolicy.toStored(true, policy(null, 0L)));
        assertEquals(Map.of("minimumBackoff", "10s", "maximumBackoff", "11s"),
                SubscriptionRetryPolicy.toStored(true, policy(null, 11L)));
        assertEquals(Map.of("minimumBackoff", "600s", "maximumBackoff", "600s"),
                SubscriptionRetryPolicy.toStored(true, policy(600L, null)));
        assertEquals(Map.of("minimumBackoff", "5s", "maximumBackoff", "5s"),
                SubscriptionRetryPolicy.toStored(Map.of("maximumBackoff", "5s")));
    }

    @Test
    void restPolicyIsCheckedLikeTheGrpcOne() {
        GcpException range = assertThrows(GcpException.class,
                () -> SubscriptionRetryPolicy.toStored(Map.of("minimumBackoff", "601s")));
        assertEquals("The value for minimum_backoff is out of bounds. You passed 10m1s in the request,"
                + " but the value must be between 0 and 10m.", range.getMessage());

        GcpException order = assertThrows(GcpException.class,
                () -> SubscriptionRetryPolicy.toStored(Map.of("minimumBackoff", "100s", "maximumBackoff", "50s")));
        assertEquals("The specified maximum_backoff 50s cannot be smaller than minimum_backoff 1m40s.",
                order.getMessage());
    }

    @Test
    void restPolicyWithAnUnknownNameIsRefused() {
        Map<String, Object> rest = new LinkedHashMap<>();
        rest.put("minimumBackoff", "15s");
        rest.put("bogus", "1");

        GcpException unknown = assertThrows(GcpException.class, () -> SubscriptionRetryPolicy.toStored(rest));
        assertEquals("Invalid JSON payload received. Unknown name \"bogus\" at 'retry_policy': Cannot find field.",
                unknown.getMessage());
    }

    @Test
    void restNullBackoffCountsAsUnset() {
        Map<String, Object> rest = new LinkedHashMap<>();
        rest.put("minimumBackoff", null);
        rest.put("maximumBackoff", "30s");

        assertEquals(Map.of("minimumBackoff", "10s", "maximumBackoff", "30s"), SubscriptionRetryPolicy.toStored(rest));
    }

    @Test
    void restBackoffThatIsNotADurationIsStoredAsSent() {
        for (Object value : new Object[] {"abc", "abcs", "1.5.5s", 10}) {
            Map<String, Object> stored = SubscriptionRetryPolicy.toStored(Map.of("minimumBackoff", value));

            assertEquals(value, stored.get("minimumBackoff"), String.valueOf(value));
            assertEquals("600s", stored.get("maximumBackoff"), String.valueOf(value));
            assertFalse(SubscriptionRetryPolicy.toProto(stored).hasMinimumBackoff(), String.valueOf(value));
        }
    }

    @Test
    void backoffThatIsNotAValidDurationIsRefused() {
        assertRefused("You have passed an invalid argument to the service (argument=minimum_backoff).",
                RetryPolicy.newBuilder().setMinimumBackoff(Duration.newBuilder().setSeconds(1).setNanos(-5)).build());
        assertRefused("You have passed an invalid argument to the service (argument=maximum_backoff).",
                RetryPolicy.newBuilder().setMaximumBackoff(Duration.newBuilder().setNanos(1_500_000_000)).build());
        assertRefused("You have passed an invalid argument to the service (argument=minimum_backoff).",
                RetryPolicy.newBuilder().setMinimumBackoff(Duration.newBuilder().setSeconds(400_000_000_000L)).build());
    }

    @Test
    void defaultMinimumStoredAboveASmallerMaximumIsServedAsTheMaximum() {
        Map<String, Object> old = Map.of("minimumBackoff", "10s", "maximumBackoff", "5s");

        assertEquals(Map.of("minimumBackoff", "5s", "maximumBackoff", "5s"), SubscriptionRetryPolicy.served(old));
        assertEquals(policy(5L, 5L), SubscriptionRetryPolicy.toProto(old));
        for (Map<String, Object> kept : List.<Map<String, Object>>of(
                Map.of("minimumBackoff", "10s", "maximumBackoff", "600s"),
                Map.of("minimumBackoff", "10s", "maximumBackoff", "10s"),
                Map.of("minimumBackoff", "7s", "maximumBackoff", "5s"),
                Map.of("minimumBackoff", "10s"))) {
            assertEquals(kept, SubscriptionRetryPolicy.served(kept));
        }
        assertNull(SubscriptionRetryPolicy.served(null));
    }

    @Test
    void restMinimumOfTenSecondsAboveTheMaximumIsRefused() {
        GcpException refused = assertThrows(GcpException.class, () -> SubscriptionRetryPolicy.toStored(
                Map.of("minimumBackoff", "10s", "maximumBackoff", "5s")));
        assertEquals("The specified maximum_backoff 5s cannot be smaller than minimum_backoff 10s.",
                refused.getMessage());
    }

    private static void assertRefused(String message, RetryPolicy policy) {
        GcpException refused = assertThrows(GcpException.class, () -> SubscriptionRetryPolicy.toStored(true, policy));
        assertEquals(message, refused.getMessage());
    }

    private static RetryPolicy policy(Long minimumSeconds, Long maximumSeconds) {
        RetryPolicy.Builder builder = RetryPolicy.newBuilder();
        if (minimumSeconds != null) {
            builder.setMinimumBackoff(Durations.fromSeconds(minimumSeconds));
        }
        if (maximumSeconds != null) {
            builder.setMaximumBackoff(Durations.fromSeconds(maximumSeconds));
        }
        return builder.build();
    }
}
