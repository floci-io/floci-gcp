package io.floci.gcp.services.pubsub;

import com.google.protobuf.util.Durations;
import com.google.pubsub.v1.RetryPolicy;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
}
