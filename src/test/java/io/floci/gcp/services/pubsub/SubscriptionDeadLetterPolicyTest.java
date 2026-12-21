package io.floci.gcp.services.pubsub;

import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.pubsub.model.StoredSubscription;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SubscriptionDeadLetterPolicyTest {

    private static final String TOPIC = "projects/p1/topics/dlq";
    private static final String OTHER_TOPIC = "projects/p1/topics/other";
    private static final String TOPIC_PATH = "dead_letter_policy.dead_letter_topic";
    private static final String ATTEMPTS_PATH = "dead_letter_policy.max_delivery_attempts";

    @Test
    void requestWithoutATopicNameHasNoPolicy() {
        assertNull(SubscriptionDeadLetterPolicy.ofRequest(null, 7));
        assertEquals(new SubscriptionDeadLetterPolicy("", 7), SubscriptionDeadLetterPolicy.ofRequest("", 7));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 5, 6, 99, 100})
    void attemptsFromFiveToOneHundredAndZeroPass(int attempts) {
        assertDoesNotThrow(() -> new SubscriptionDeadLetterPolicy(TOPIC, attempts).requireValid());
    }

    @ParameterizedTest
    @ValueSource(ints = {Integer.MIN_VALUE, -1, 1, 4})
    void attemptsBelowFiveAreRefused(int attempts) {
        assertRefused("The value for max_delivery_attempts is too small. You passed " + attempts
                + " in the request, but the minimum value is 5.", new SubscriptionDeadLetterPolicy(TOPIC, attempts));
    }

    @ParameterizedTest
    @ValueSource(ints = {101, 1000, Integer.MAX_VALUE})
    void attemptsAboveOneHundredAreRefused(int attempts) {
        assertRefused("The value for max_delivery_attempts is too large. You passed " + attempts
                + " in the request, but the maximum value is 100.", new SubscriptionDeadLetterPolicy(TOPIC, attempts));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "bad", "topics/dlq", "projects/p1/topics/", "projects/p1/topics/dlq/x",
            " projects/p1/topics/dlq", "projects/p1/topics/dlq ", "projects/p1/subscriptions/dlq",
            "//pubsub.googleapis.com/projects/p1/topics/dlq", "_deleted-topic_", "projects/p1/topics/dlq\n"})
    void topicNameOfAnotherShapeIsRefusedBeforeTheAttempts(String topic) {
        assertRefused("Invalid resource name given (dead_letter_topic=" + topic + "). Refer to"
                + " https://cloud.google.com/pubsub/docs/pubsub-basics#resource_names for more information.",
                new SubscriptionDeadLetterPolicy(topic, 3));
    }

    @Test
    void zeroAttemptsAreStoredAsFive() {
        assertEquals(5, new SubscriptionDeadLetterPolicy(TOPIC, 0).storedMaxDeliveryAttempts());
        assertEquals(42, new SubscriptionDeadLetterPolicy(TOPIC, 42).storedMaxDeliveryAttempts());
    }

    @Test
    void maskOfTheWholePolicyTakesTheRequest() {
        SubscriptionDeadLetterPolicy requested = new SubscriptionDeadLetterPolicy(OTHER_TOPIC, 9);

        assertEquals(requested, updated(List.of("dead_letter_policy"), stored(TOPIC, 7), requested));
        assertNull(updated(List.of("dead_letter_policy"), stored(TOPIC, 7), null));
        // The whole policy wins over a child path.
        assertNull(updated(List.of(ATTEMPTS_PATH, "dead_letter_policy"), stored(TOPIC, 7), null));
        assertEquals(requested, SubscriptionDeadLetterPolicy.updated(List.of(), true, stored(TOPIC, 7), requested));
        assertNull(SubscriptionDeadLetterPolicy.updated(List.of(), true, stored(TOPIC, 7), null));
    }

    @Test
    void childPathChangesThatFieldOfTheStoredPolicy() {
        SubscriptionDeadLetterPolicy requested = new SubscriptionDeadLetterPolicy(OTHER_TOPIC, 9);

        assertEquals(new SubscriptionDeadLetterPolicy(TOPIC, 9),
                updated(List.of(ATTEMPTS_PATH), stored(TOPIC, 7), requested));
        assertEquals(new SubscriptionDeadLetterPolicy(OTHER_TOPIC, 7),
                updated(List.of(TOPIC_PATH), stored(TOPIC, 7), requested));
        assertEquals(requested, updated(List.of(TOPIC_PATH, ATTEMPTS_PATH), stored(TOPIC, 7), requested));
        // A request without a policy has no topic and zero attempts.
        assertEquals(new SubscriptionDeadLetterPolicy(TOPIC, 0),
                updated(List.of(ATTEMPTS_PATH), stored(TOPIC, 7), null));
        assertEquals(new SubscriptionDeadLetterPolicy("", 7), updated(List.of(TOPIC_PATH), stored(TOPIC, 7), null));
    }

    @Test
    void childPathOnASubscriptionWithoutAPolicyStartsFromAnEmptyOne() {
        SubscriptionDeadLetterPolicy requested = new SubscriptionDeadLetterPolicy(OTHER_TOPIC, 9);

        assertEquals(new SubscriptionDeadLetterPolicy("", 9),
                updated(List.of(ATTEMPTS_PATH), stored(null, 0), requested));
        assertEquals(new SubscriptionDeadLetterPolicy(OTHER_TOPIC, 0),
                updated(List.of(TOPIC_PATH), stored(null, 0), requested));
    }

    @Test
    void unknownPathBelowThePolicyIsRefused() {
        assertDoesNotThrow(() -> SubscriptionDeadLetterPolicy.requireKnownPaths(
                List.of("labels", "dead_letter_policy", TOPIC_PATH, ATTEMPTS_PATH, "dead_letter_policy_x",
                        "deadLetterPolicyX", "ackDeadlineSeconds")));

        GcpException refused = assertThrows(GcpException.class, () -> SubscriptionDeadLetterPolicy.requireKnownPaths(
                List.of(TOPIC_PATH, "dead_letter_policy.bogus", "dead_letter_policy.other")));
        assertEquals("INVALID_ARGUMENT", refused.getGcpStatus());
        assertEquals("Invalid update_mask provided in the UpdateSubscriptionRequest: 'dead_letter_policy.bogus' is"
                + " not a known Subscription field. Note that field paths must be of the form 'push_config' rather"
                + " than 'pushConfig'.", refused.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"deadLetterPolicy", "deadLetterPolicy.maxDeliveryAttempts",
            "dead_letter_policy.maxDeliveryAttempts", "deadLetterPolicy.dead_letter_topic", "deadLetterPolicy.bogus"})
    void pathInJsonSpellingIsRefused(String path) {
        GcpException refused = assertThrows(GcpException.class,
                () -> SubscriptionDeadLetterPolicy.requireKnownPaths(List.of("labels", path, "dead_letter_policy.x")));
        assertEquals("INVALID_ARGUMENT", refused.getGcpStatus());
        assertEquals("Invalid update_mask provided in the UpdateSubscriptionRequest: '" + path + "' is not a known"
                + " Subscription field. Note that field paths must be of the form 'push_config' rather than"
                + " 'pushConfig'.", refused.getMessage());
    }

    private static SubscriptionDeadLetterPolicy updated(List<String> paths, StoredSubscription stored,
            SubscriptionDeadLetterPolicy requested) {
        return SubscriptionDeadLetterPolicy.updated(paths, false, stored, requested);
    }

    private static StoredSubscription stored(String deadLetterTopic, int maxDeliveryAttempts) {
        StoredSubscription subscription = new StoredSubscription(
                "projects/p1/subscriptions/s1", "projects/p1/topics/t1", 10);
        subscription.setDeadLetterTopic(deadLetterTopic);
        subscription.setMaxDeliveryAttempts(maxDeliveryAttempts);
        return subscription;
    }

    private static void assertRefused(String message, SubscriptionDeadLetterPolicy policy) {
        GcpException refused = assertThrows(GcpException.class, policy::requireValid);
        assertEquals("INVALID_ARGUMENT", refused.getGcpStatus());
        assertEquals(message, refused.getMessage());
    }
}
