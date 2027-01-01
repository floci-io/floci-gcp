package io.floci.gcp.services.pubsub;

import io.floci.gcp.core.common.GcpException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TopicKmsKeyTest {

    private static final String KEY = "projects/p/locations/us-central1/keyRings/r/cryptoKeys/k";

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {KEY, KEY + "12345678901234567890123456789012345678901234567890123456789012", "projects/example.com:p/locations/global/keyRings/R_1-a/cryptoKeys/K_1-a",
            "projects/123/locations/US-CENTRAL1/keyRings/r/cryptoKeys/k"})
    void nameOfAKeyIsTaken(String name) {
        assertDoesNotThrow(() -> TopicKmsKey.requireValid(name));
    }

    // Real Pub/Sub refuses all of these.
    @ParameterizedTest
    @ValueSource(strings = {" ", "k", KEY + "/", KEY + " ", " " + KEY, "/" + KEY, KEY + "\n", KEY + ".b", KEY + "é",
            KEY + "%2Fb", KEY + "/cryptoKeyVersions/1", "//cloudkms.googleapis.com/" + KEY,
            "projects/p/locations/us-central1/keyRings/r", "projects//locations/us-central1/keyRings/r/cryptoKeys/k",
            "projects/p/locations//keyRings/r/cryptoKeys/k", "projects/p/locations/a b/keyRings/r/cryptoKeys/k",
            "projects/p/locations/us-central1/keyRings//cryptoKeys/k",
            "projects/p/locations/us-central1/keyRings/a b/cryptoKeys/k",
            "projects/p/locations/us-central1/keyRings/r/cryptoKeys/",
            "projects/p/locations/us-central1/keyRings/r/cryptokeys/k",
            KEY + "123456789012345678901234567890123456789012345678901234567890123"})
    void anythingElseIsRefused(String name) {
        assertThrows(GcpException.class, () -> TopicKmsKey.requireValid(name));
    }
}
