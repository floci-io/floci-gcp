package io.floci.gcp.services.pubsub;

import io.floci.gcp.core.common.GcpException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PubSubResourceNameTest {

    @ParameterizedTest
    @ValueSource(strings = {"abc", "a12", "Events", "goo-events", "x-goog-events", "a-_.~+%", "a%41"})
    void idThatPubSubAcceptsPasses(String id) {
        assertDoesNotThrow(() -> PubSubResourceName.TOPIC.requireValid("projects/p1/topics/" + id));
        assertDoesNotThrow(() -> PubSubResourceName.SUBSCRIPTION.requireValid("projects/p1/subscriptions/" + id));
        assertDoesNotThrow(() -> PubSubResourceName.SNAPSHOT.requireValid("projects/p1/snapshots/" + id));
        assertDoesNotThrow(() -> PubSubResourceName.SCHEMA.requireValid("projects/p1/schemas/" + id));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "ab", "1abc", "-abc", "_abc", "_deleted-topic_", "googabc", "Googabc", "GOOGabc",
            "gOOgabc", "google-abc", "abc d", "abc@a", "abc:a", "abc*", "abc#", "abc/d", "abc,", "abc!", "abc(d)",
            "abc?", "abc=", "abc$", "abc&", "abc'", "abc\n", "abcé", "日本語"})
    void idThatPubSubRefusesIsRefused(String id) {
        assertRefused(PubSubResourceName.TOPIC, "projects/p1/topics/" + id);
        assertRefused(PubSubResourceName.SUBSCRIPTION, "projects/p1/subscriptions/" + id);
        assertRefused(PubSubResourceName.SNAPSHOT, "projects/p1/snapshots/" + id);
        assertRefused(PubSubResourceName.SCHEMA, "projects/p1/schemas/" + id);
    }

    @Test
    void idHasAtMost255Characters() {
        String longest = "projects/p1/topics/" + "a".repeat(255);

        assertDoesNotThrow(() -> PubSubResourceName.TOPIC.requireValid(longest));
        assertRefused(PubSubResourceName.TOPIC, longest + "a");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "events", "projects/p1/topics", "projects/p1/topics/events/", "/projects/p1/topics/events",
            "projects//topics/events", "Projects/p1/topics/events", "projects/p1/subscriptions/events",
            "//pubsub.googleapis.com/projects/p1/topics/events"})
    void nameOfAnotherShapeIsRefused(String name) {
        assertRefused(PubSubResourceName.TOPIC, name);
    }

    @Test
    void missingNameIsReportedAsEmpty() {
        GcpException refused = assertThrows(GcpException.class, () -> PubSubResourceName.TOPIC.requireValid(null));

        assertEquals(refusal(""), refused.getMessage());
    }

    private static void assertRefused(PubSubResourceName kind, String name) {
        GcpException refused = assertThrows(GcpException.class, () -> kind.requireValid(name), name);
        assertEquals("INVALID_ARGUMENT", refused.getGcpStatus());
        assertEquals(refusal(name), refused.getMessage());
    }

    private static String refusal(String name) {
        return "Invalid resource name given (name=" + name + "). Refer to"
                + " https://cloud.google.com/pubsub/docs/pubsub-basics#resource_names for more information.";
    }
}
