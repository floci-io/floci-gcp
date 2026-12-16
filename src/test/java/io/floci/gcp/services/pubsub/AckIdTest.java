package io.floci.gcp.services.pubsub;

import io.floci.gcp.core.common.GcpException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AckIdTest {

    private static final String SUBSCRIPTION = "projects/p1/subscriptions/s1";
    private static final String OTHER = "projects/p1/subscriptions/s2";

    @Test
    void createdIdsDifferAndBelongToTheirSubscription() {
        String first = AckId.create(SUBSCRIPTION);
        String second = AckId.create(SUBSCRIPTION);

        assertNotEquals(first, second);
        assertDoesNotThrow(() -> AckId.requireOf(SUBSCRIPTION, List.of(first, second)));
    }

    @Test
    void anIdThatWasNeverCreatedIsRefusedByName() {
        String created = AckId.create(SUBSCRIPTION);

        for (String malformed : List.of("", "x", UUID.randomUUID().toString(), created + "0", "0" + created,
                created.substring(1), created + "\n", created.substring(0, created.length() - 1) + "Z")) {
            String message = "You have passed an invalid ack ID to the service (ack_id=" + malformed + ").";
            assertRefused(message, () -> AckId.requireWellFormed(malformed));
            assertRefused(message, () -> AckId.requireOf(SUBSCRIPTION, List.of(created, malformed)));
        }
    }

    @Test
    void anIdOfAnotherSubscriptionIsWellFormedAndRefusedWithTheSubscriptionOfTheRequest() {
        String foreign = AckId.create(OTHER);

        assertDoesNotThrow(() -> AckId.requireWellFormed(foreign));
        assertRefused("You have passed a subscription that does not belong to the given ack ID (resource="
                + SUBSCRIPTION + ").", () -> AckId.requireOf(SUBSCRIPTION, List.of(foreign)));
    }

    @Test
    void theFirstBadIdOfTheListIsReported() {
        String foreign = AckId.create(OTHER);

        assertRefused("You have passed an invalid ack ID to the service (ack_id=x).",
                () -> AckId.requireOf(SUBSCRIPTION, List.of("x", foreign, "y")));
        assertRefused("You have passed a subscription that does not belong to the given ack ID (resource="
                + SUBSCRIPTION + ").", () -> AckId.requireOf(SUBSCRIPTION, List.of(foreign, "x")));
    }

    private static void assertRefused(String message, Runnable check) {
        GcpException refused = assertThrows(GcpException.class, check::run);
        assertEquals("INVALID_ARGUMENT", refused.getGcpStatus());
        assertEquals(message, refused.getMessage());
    }
}
