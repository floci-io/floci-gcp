package io.floci.gcp.services.pubsub;

import com.google.protobuf.Duration;
import com.google.protobuf.util.Durations;
import com.google.pubsub.v1.RetryPolicy;
import io.floci.core.json.CoreJackson;
import io.floci.gcp.core.common.GcpException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SubscriptionRetryPolicyTest {

    @Test
    void restPolicyWithProtoFieldNamesIsStoredUnderTheJsonNames() {
        Map<String, Object> rest = new LinkedHashMap<>();
        rest.put("minimum_backoff", "15s");
        rest.put("maximum_backoff", "100s");

        Map<String, Object> stored = SubscriptionRetryPolicy.fromRest(Map.of("retry_policy", rest), "");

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

        assertEquals(Map.of("minimumBackoff", "20s"), fromRest(rest));
        rest.put("minimumBackoff", null);
        assertEquals(Map.of("minimumBackoff", "15s"), fromRest(rest));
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

    // What real Pub/Sub answers.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "\"abc\"                      | Invalid value at 'PATH' (type.googleapis.com/google.pubsub.v1.RetryPolicy), \"abc\"",
            "5                          | Invalid value at 'PATH' (type.googleapis.com/google.pubsub.v1.RetryPolicy), 5",
            "{\"bogus\": 1}             | Invalid JSON payload received. Unknown name \"bogus\" at 'PATH': Cannot find field.",
            "{\"minimumBackoff\": []}   | Invalid JSON payload received. Unknown name \"minimumBackoff\" at 'PATH': Proto field"
                    + " is not repeating, cannot start list.",
            "{\"minimumBackoff\": \"abc\"} | Invalid value at 'PATH.minimum_backoff' (type.googleapis.com/google.protobuf"
                    + ".Duration), Field 'minimumBackoff', Illegal duration format; duration must end with 's'",
            "{\"maximum_backoff\": \"5\"} | Invalid value at 'PATH.maximum_backoff' (type.googleapis.com/google.protobuf"
                    + ".Duration), Field 'maximum_backoff', Illegal duration format; duration must end with 's'",
            "{\"maximumBackoff\": true} | Invalid value at 'PATH.maximum_backoff' (type.googleapis.com/google.protobuf"
                    + ".Duration), Field 'maximumBackoff', Invalid data type for duration, value is true"})
    void malformedRestPolicyIsRefusedWithTheTextOfPubSub(String policy, String message) {
        Map<?, ?> subscription = CoreJackson.jsonMapper().readValue("{\"retryPolicy\": " + policy + "}", Map.class);

        for (String parent : List.of("", "subscription")) {
            String path = parent.isEmpty() ? "retry_policy" : parent + ".retry_policy";
            assertEquals(message.replace("PATH", path), assertThrows(GcpException.class,
                    () -> SubscriptionRetryPolicy.fromRest(subscription, parent)).getMessage());
        }
    }

    @Test
    void listAsARestPolicyIsRefusedUnderTheNameOfTheBody() {
        String list = ": Proto field is not repeating, cannot start list.";

        assertEquals("Invalid JSON payload received. Unknown name \"retryPolicy\"" + list,
                assertThrows(GcpException.class, () -> SubscriptionRetryPolicy.fromRest(
                        Map.of("retryPolicy", List.of()), "")).getMessage());
        assertEquals("Invalid JSON payload received. Unknown name \"retry_policy\" at 'subscription'" + list,
                assertThrows(GcpException.class, () -> SubscriptionRetryPolicy.fromRest(
                        Map.of("retry_policy", List.of()), "subscription")).getMessage());
    }

    @Test
    void restBackoffIsStoredAsProtobufPrintsIt() {
        assertEquals(Map.of("minimumBackoff", "15.500s", "maximumBackoff", "20s"),
                fromRest(Map.of("minimumBackoff", "+15.5s", "maximumBackoff", "020s")));
    }

    @Test
    void restSubscriptionWithoutAPolicyHasNone() {
        Map<String, Object> nullPolicy = new LinkedHashMap<>();
        nullPolicy.put("retryPolicy", null);

        assertNull(SubscriptionRetryPolicy.fromRest(nullPolicy, ""));
        assertNull(SubscriptionRetryPolicy.fromRest(null, ""));
        assertNull(SubscriptionRetryPolicy.toStored(null));
        SubscriptionRetryPolicy.requireValid((Map<String, Object>) null);
        assertEquals(Map.of("minimumBackoff", "10s", "maximumBackoff", "600s"),
                SubscriptionRetryPolicy.toStored(fromRest(Map.of())));
    }

    private static Map<String, Object> fromRest(Map<String, Object> policy) {
        return SubscriptionRetryPolicy.fromRest(Map.of("retryPolicy", policy), "");
    }

    @Test
    void restNullBackoffCountsAsUnset() {
        Map<String, Object> rest = new LinkedHashMap<>();
        rest.put("minimumBackoff", null);
        rest.put("maximumBackoff", "30s");

        assertEquals(Map.of("minimumBackoff", "10s", "maximumBackoff", "30s"),
                SubscriptionRetryPolicy.toStored(fromRest(rest)));
    }

    @ParameterizedTest
    @CsvSource({"abc 600s, 10s 600s", "abcs 600s, 10s 600s", "1.5.5s 600s, 10s 600s", "10 5s, 5s 5s",
            "20s abc, 20s 600s", "abc abc, 10s 600s"})
    void backoffThatAnEarlierReleaseStoredAsTextIsServedAsTheDefault(String stored, String served) {
        Map<String, Object> policy = SubscriptionRetryPolicy.served(backoffs(stored));

        assertEquals(backoffs(served), policy);
        assertEquals(policy, SubscriptionRetryPolicy.sent(SubscriptionRetryPolicy.toProto(backoffs(stored))));
        // A client can send back what it read.
        Map<String, Object> sentBack = fromRest(policy);
        SubscriptionRetryPolicy.requireValid(sentBack);
        assertEquals(policy, sentBack);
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
                Map.of("minimumBackoff", "7s", "maximumBackoff", "5s"))) {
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

    // What real Pub/Sub answers. "-" stands for a field that the request does not set or a policy that is not stored.
    @ParameterizedTest
    @CsvSource({
            // stored     mask                                            request     left
            "20s 100s,    retry_policy.maximum_backoff,                   - 300s,     20s 300s",
            "20s 100s,    retry_policy.minimum_backoff,                   30s 200s,   30s 100s",
            "20s 100s,    retry_policy.minimum_backoff,                   200s -,     200s 100s",
            "20s 100s,    retry_policy.maximum_backoff,                   - 15s,      20s 15s",
            "10s 100s,    retry_policy.maximum_backoff,                   - 5s,       10s 5s",
            "10s 5s,      retry_policy.maximum_backoff,                   - 30s,      10s 30s",
            "20s 100s,    retry_policy.minimum_backoff,                   - -,        10s 100s",
            "20s 100s,    retry_policy.maximum_backoff,                   - -,        20s 600s",
            "1s 5s,       retry_policy.minimum_backoff,                   - -,        5s 5s",
            "20s 100s,    retry_policy.minimum_backoff.seconds,           30s -,      30s 100s",
            "20s 100s,    retry_policy.minimum_backoff.nanos,             30.500s -,  20.500s 100s",
            "10s 5s,      retry_policy.minimum_backoff.nanos,             30.500s -,  10.500s 5s",
            "20s 100s,    retry_policy.minimum_backoff.seconds,           - -,        0s 100s",
            "20s 100s,    retry_policy.maximum_backoff.seconds,           - 300.500s, 20s 300s",
            "20s 100s,    retry_policy.minimum_backoff.seconds retry_policy.minimum_backoff.nanos, 30.500s -, 30.500s 100s",
            "-,           retry_policy.minimum_backoff.seconds,           - -,        10s 600s",
            "-,           retry_policy.minimum_backoff.nanos,             30.500s -,  0.500s 600s",
            "20s 100s,    labels retry_policy.minimum_backoff retry_policy.maximum_backoff, 30s 200s, 30s 200s",
            "20s 100s,    retry_policy.minimum_backoff retry_policy,      30s -,      30s 600s",
            "-,           retry_policy.minimum_backoff,                   30s -,      30s 600s",
            "-,           retry_policy.maximum_backoff,                   - 5s,       5s 5s",
            "-,           retry_policy.minimum_backoff,                   - -,        10s 600s"})
    void maskOfOneBackoffKeepsTheOther(String stored, String mask, String request, String left) {
        List<String> paths = List.of(mask.split(" "));

        assertEquals(backoffs(left), SubscriptionRetryPolicy.updated(paths, backoffs(stored), backoffs(request)));
        if (request.equals("- -") && !paths.contains("retry_policy")) {
            assertEquals(backoffs(left), SubscriptionRetryPolicy.updated(paths, backoffs(stored), null));
        }
    }

    @Test
    void maskOfOneBackoffKeepsAStoredValueThatIsNotADuration() {
        assertEquals(backoffs("abc 30s"), SubscriptionRetryPolicy.updated(
                List.of("retry_policy.maximum_backoff"), backoffs("abc 100s"), backoffs("- 30s")));
        assertEquals(backoffs("30s abc"), SubscriptionRetryPolicy.updated(
                List.of("retry_policy.minimum_backoff.seconds"), backoffs("20s abc"), backoffs("30s -")));
    }

    @Test
    void maskOfABackoffReplacesAStoredValueThatIsNotADuration() {
        for (String mask : List.of("minimum_backoff", "minimum_backoff.seconds", "minimum_backoff.nanos")) {
            List<String> paths = List.of("retry_policy." + mask);

            assertEquals(backoffs("10s 100s"), SubscriptionRetryPolicy.updated(paths, backoffs("abc 100s"), null));
        }
        assertEquals(backoffs("30s 100s"), SubscriptionRetryPolicy.updated(
                List.of("retry_policy.minimum_backoff.seconds"), backoffs("abc 100s"), backoffs("30.500s -")));
    }

    @Test
    void maskOfTheWholePolicyRemovesItWhenTheRequestHasNone() {
        assertNull(SubscriptionRetryPolicy.updated(List.of("retry_policy.minimum_backoff", "retry_policy"),
                backoffs("20s 100s"), null));
    }

    private static Map<String, Object> backoffs(String values) {
        if (values.equals("-")) {
            return null;
        }
        String[] fields = values.split(" ");
        Map<String, Object> policy = new LinkedHashMap<>();
        if (!fields[0].equals("-")) {
            policy.put("minimumBackoff", fields[0]);
        }
        if (!fields[1].equals("-")) {
            policy.put("maximumBackoff", fields[1]);
        }
        return policy;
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
