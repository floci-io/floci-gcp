package io.floci.gcp.services.pubsub;

import io.floci.gcp.core.common.GcpException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class UpdateMaskPathsTest {

    private static final String KNOWN_FORM = "Note that field paths must be of the form 'push_config' rather than"
            + " 'pushConfig'.";

    @ParameterizedTest
    @EnumSource(UpdateMaskPaths.class)
    void maskWithoutPathsIsRefused(UpdateMaskPaths paths) {
        String request = switch (paths) {
            case SNAPSHOT -> "UpdateSnapshotRequest";
            case SUBSCRIPTION -> "UpdateSubscriptionRequest";
            case TOPIC -> "UpdateTopicRequest";
        };

        assertRefused("The update_mask in the " + request + " must be set, and must contain a non-empty paths list.",
                () -> paths.requirePresent(List.of()));
        assertDoesNotThrow(() -> paths.requirePresent(List.of("labels")));
    }

    @Test
    void fieldsAndFieldsOfAMessageAreAccepted() {
        assertDoesNotThrow(() -> UpdateMaskPaths.SUBSCRIPTION.requireMutable(List.of("labels", "ack_deadline_seconds",
                "retry_policy.minimum_backoff", "expiration_policy.ttl.seconds", "push_config.oidc_token.audience",
                "bigquery_config.table", "topic_message_retention_duration", "message_transforms",
                "dead_letter_policy.dead_letter_topic")));
        assertDoesNotThrow(() -> UpdateMaskPaths.TOPIC.requireMutable(List.of("labels", "state", "kms_key_name",
                "schema_settings", "message_storage_policy.allowed_persistence_regions")));
        assertDoesNotThrow(() -> UpdateMaskPaths.SNAPSHOT.requireMutable(List.of("labels", "expire_time.seconds")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "bogus", "labels.a", "topic.x", "ack_deadline_seconds.x", "push_config.bogus",
            "push_config.oidc_token.bogus", "dead_letter_policy.bogus", "retry_policy.", "message_transforms.disabled",
            "pushConfig", "deadLetterPolicy.maxDeliveryAttempts", "dead_letter_policy.maxDeliveryAttempts"})
    void subscriptionPathThatNamesNoFieldIsRefused(String path) {
        assertRefused("Invalid update_mask provided in the UpdateSubscriptionRequest: '" + path
                        + "' is not a known Subscription field. " + KNOWN_FORM,
                () -> UpdateMaskPaths.SUBSCRIPTION.requireMutable(List.of("labels", path)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"name", "topic", "detached", "state", "filter", "enable_message_ordering",
            "analytics_hub_subscription_info"})
    void subscriptionFieldThatCannotChangeIsRefused(String field) {
        assertRefused("Invalid update_mask provided in the UpdateSubscriptionRequest: the '" + field
                        + "' field in the Subscription is not mutable.",
                () -> UpdateMaskPaths.SUBSCRIPTION.requireMutable(List.of("labels", field)));
    }

    @Test
    void fieldBelowOneThatCannotChangeIsAccepted() {
        assertDoesNotThrow(() -> UpdateMaskPaths.SUBSCRIPTION.requireMutable(
                List.of("analytics_hub_subscription_info.listing", "analytics_hub_subscription_info.subscription")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"name", "satisfies_pzs"})
    void topicFieldThatCannotChangeIsRefused(String field) {
        assertRefused("Invalid update_mask provided in the UpdateTopicRequest: the '" + field
                        + "' field in the Topic is not mutable.",
                () -> UpdateMaskPaths.TOPIC.requireMutable(List.of("labels", field)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"name", "topic", "expire_time"})
    void snapshotFieldThatCannotChangeIsRefused(String field) {
        assertRefused("Invalid update_mask provided in the UpdateSnapshotRequest: the '" + field
                        + "' field in the Snapshot is not mutable.",
                () -> UpdateMaskPaths.SNAPSHOT.requireMutable(List.of("labels", field)));
    }

    @Test
    void firstRefusedPathIsNamed() {
        String prefix = "Invalid update_mask provided in the UpdateTopicRequest: ";

        assertRefused(prefix + "the 'name' field in the Topic is not mutable.",
                () -> UpdateMaskPaths.TOPIC.requireMutable(List.of("name", "bogus")));
        assertRefused(prefix + "'bogus' is not a known Topic field. " + KNOWN_FORM,
                () -> UpdateMaskPaths.TOPIC.requireMutable(List.of("bogus", "name")));
    }

    private static void assertRefused(String message, Runnable check) {
        GcpException refused = assertThrows(GcpException.class, check::run);
        assertEquals("INVALID_ARGUMENT", refused.getGcpStatus());
        assertEquals(message, refused.getMessage());
    }
}
