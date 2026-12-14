package io.floci.gcp.services.pubsub;

import com.google.firestore.v1.MapValue;
import com.google.pubsub.v1.AcknowledgeRequest;
import com.google.pubsub.v1.PublishRequest;
import com.google.pubsub.v1.Subscription;
import com.google.pubsub.v1.Topic;
import com.google.pubsub.v1.UpdateSubscriptionRequest;
import com.google.pubsub.v1.UpdateTopicRequest;
import com.google.rpc.Status;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class RestFieldNamesTest {

    @Test
    void protoNamesBecomeJsonNamesAtEveryDepth() {
        Map<String, Object> body = map(
                "topic", "projects/p/topics/t",
                "ack_deadline_seconds", 33,
                "retainAckedMessages", true,
                "message_retention_duration", "1200s",
                "retry_policy", map("minimum_backoff", "20s"),
                "push_config", map("push_endpoint", "https://example.com/hook",
                        "oidc_token", map("service_account_email", "sa@example.com", "audience", "a")),
                "dead_letter_policy", map("dead_letter_topic", "projects/p/topics/d", "max_delivery_attempts", 7),
                "bigquery_config", map("use_topic_schema", true, "table", "p.d.t"));

        assertEquals(map(
                "topic", "projects/p/topics/t",
                "ackDeadlineSeconds", 33,
                "retainAckedMessages", true,
                "messageRetentionDuration", "1200s",
                "retryPolicy", map("minimumBackoff", "20s"),
                "pushConfig", map("pushEndpoint", "https://example.com/hook",
                        "oidcToken", map("serviceAccountEmail", "sa@example.com", "audience", "a")),
                "deadLetterPolicy", map("deadLetterTopic", "projects/p/topics/d", "maxDeliveryAttempts", 7),
                "bigqueryConfig", map("useTopicSchema", true, "table", "p.d.t")),
                RestFieldNames.toJsonNames(body, Subscription.getDescriptor()));
    }

    @Test
    void resourceOfAnUpdateAndMessagesOfAPublishAreRead() {
        assertEquals(map("subscription", map("ackDeadlineSeconds", 44), "updateMask", "ack_deadline_seconds"),
                RestFieldNames.toJsonNames(
                        map("subscription", map("ack_deadline_seconds", 44), "update_mask", "ack_deadline_seconds"),
                        UpdateSubscriptionRequest.getDescriptor()));
        assertEquals(map("messages", List.of(map("data", "eA==", "orderingKey", "k"), map("orderingKey", "l"))),
                RestFieldNames.toJsonNames(
                        map("messages", List.of(map("data", "eA==", "ordering_key", "k"), map("orderingKey", "l"))),
                        PublishRequest.getDescriptor()));
    }

    @Test
    void keysOfAMapFieldAreKept() {
        Map<String, Object> body = map(
                "labels", map("snake_key", "v", "ack_deadline_seconds", "w"),
                "push_config", map("attributes", map("push_endpoint", "x")));

        assertEquals(map(
                "labels", map("snake_key", "v", "ack_deadline_seconds", "w"),
                "pushConfig", map("attributes", map("push_endpoint", "x"))),
                RestFieldNames.toJsonNames(body, Subscription.getDescriptor()));
    }

    @Test
    void laterScalarWinsWhenAFieldIsSentInBothSpellings() {
        assertEquals(map("ackDeadlineSeconds", 30), RestFieldNames.toJsonNames(
                map("ackDeadlineSeconds", 20, "ack_deadline_seconds", 30), Subscription.getDescriptor()));
        assertEquals(map("ackDeadlineSeconds", 21), RestFieldNames.toJsonNames(
                map("ack_deadline_seconds", 31, "ackDeadlineSeconds", 21), Subscription.getDescriptor()));
        assertEquals(map("ackDeadlineSeconds", 20), RestFieldNames.toJsonNames(
                map("ackDeadlineSeconds", 20, "ack_deadline_seconds", null), Subscription.getDescriptor()));
        assertEquals(map("messageRetentionDuration", "600s"), RestFieldNames.toJsonNames(
                map("message_retention_duration", "1200s", "messageRetentionDuration", "600s"),
                Subscription.getDescriptor()));
    }

    @Test
    void messagesAndMapsInBothSpellingsAreMerged() {
        Map<String, Object> body = map(
                "push_config", map("push_endpoint", "https://example.com/hook",
                        "attributes", map("foo", "bar", "x-goog-version", "v1beta1"),
                        "oidc_token", map("audience", "a")),
                "pushConfig", map("attributes", map("baz", "qux", "x-goog-version", "v1beta2"),
                        "oidcToken", map("serviceAccountEmail", "sa@example.com")));

        assertEquals(map("pushConfig", map(
                "pushEndpoint", "https://example.com/hook",
                "attributes", map("foo", "bar", "x-goog-version", "v1beta2", "baz", "qux"),
                "oidcToken", map("audience", "a", "serviceAccountEmail", "sa@example.com"))),
                RestFieldNames.toJsonNames(body, Subscription.getDescriptor()));
    }

    @Test
    void listsAndMasksInBothSpellingsAddUp() {
        assertEquals(map("ackIds", List.of("a", "b", "c")), RestFieldNames.toJsonNames(
                map("ackIds", List.of("a"), "ack_ids", List.of("b", "c")), AcknowledgeRequest.getDescriptor()));
        assertEquals(map("ackIds", List.of("a", "b")), RestFieldNames.toJsonNames(
                map("ack_ids", "a", "ackIds", List.of("b")), AcknowledgeRequest.getDescriptor()));
        assertEquals(map("updateMask", "labels,ack_deadline_seconds"), RestFieldNames.toJsonNames(
                map("updateMask", "labels", "update_mask", "ack_deadline_seconds"),
                UpdateSubscriptionRequest.getDescriptor()));
    }

    @Test
    void namesThatAreNoFieldAndValuesOfAnotherShapeAreKept() {
        List<Object> items = new ArrayList<>();
        items.add("text");
        items.add(null);
        items.add(map("ordering_key", "k"));

        assertNull(RestFieldNames.toJsonNames(null, Subscription.getDescriptor()));
        assertEquals(map("AckDeadlineSeconds", 1, "ack_Deadline_Seconds", 2, "pushConfig", "x", "labels", null),
                RestFieldNames.toJsonNames(
                        map("AckDeadlineSeconds", 1, "ack_Deadline_Seconds", 2, "push_config", "x", "labels", null),
                        Subscription.getDescriptor()));
        List<Object> named = new ArrayList<>();
        named.add("text");
        named.add(null);
        named.add(map("orderingKey", "k"));
        assertEquals(map("messages", named),
                RestFieldNames.toJsonNames(map("messages", items), PublishRequest.getDescriptor()));
    }

    @Test
    void objectSentForAScalarIsKept() {
        assertEquals(map("ackDeadlineSeconds", map("some_name", 1), "topic", List.of(map("some_name", 2))),
                RestFieldNames.toJsonNames(
                        map("ack_deadline_seconds", map("some_name", 1), "topic", List.of(map("some_name", 2))),
                        Subscription.getDescriptor()));
    }

    // Pub/Sub has no field of these two kinds today, so other request types stand in.
    @Test
    void typeOfGoogleProtobufAndValuesOfAMapKeepTheirNames() {
        Map<String, Object> details = map("details", List.of(map("type_url", "t")));
        assertEquals(details, RestFieldNames.toJsonNames(details, Status.getDescriptor()));

        Map<String, Object> fields = map("fields", map("value", map("string_value", "x")));
        assertEquals(fields, RestFieldNames.toJsonNames(fields, MapValue.getDescriptor()));
    }

    @Test
    void storagePolicyOfATopicIsLeftAsSent() {
        Map<String, Object> policy = map("allowed_persistence_regions", List.of("us-central1"));

        assertEquals(map("message_storage_policy", policy, "messageRetentionDuration", "600s"),
                RestFieldNames.toJsonNames(
                        map("message_storage_policy", policy, "message_retention_duration", "600s"),
                        Topic.getDescriptor()));
        assertEquals(map("topic", map("message_storage_policy", policy), "updateMask", "message_storage_policy"),
                RestFieldNames.toJsonNames(
                        map("topic", map("message_storage_policy", policy), "update_mask", "message_storage_policy"),
                        UpdateTopicRequest.getDescriptor()));
    }

    @Test
    void expirationPolicyOfASubscriptionIsLeftAsSent() {
        Map<String, Object> policy = map("ttl", "864000s");

        assertEquals(map("expiration_policy", policy, "ackDeadlineSeconds", 20),
                RestFieldNames.toJsonNames(
                        map("expiration_policy", policy, "ack_deadline_seconds", 20), Subscription.getDescriptor()));
        assertEquals(map("subscription", map("expiration_policy", policy), "updateMask", "expiration_policy"),
                RestFieldNames.toJsonNames(
                        map("subscription", map("expiration_policy", policy), "update_mask", "expiration_policy"),
                        UpdateSubscriptionRequest.getDescriptor()));
    }

    private static Map<String, Object> map(Object... pairs) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            map.put((String) pairs[i], pairs[i + 1]);
        }
        return map;
    }
}
