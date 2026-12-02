package io.floci.gcp.lifecycle;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A {@code /_floci-gcp} request keeps answering as before and logs one deprecation warning per path
 * naming the {@code /_floci} replacement; the persisted GKE webhook path logs none.
 */
@QuarkusTest
class LegacyPrefixDeprecationIntegrationTest {

    private final List<String> warnings = new CopyOnWriteArrayList<>();
    private final Handler capture = new Handler() {
        @Override
        public void publish(LogRecord record) {
            if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
                warnings.add(record.getMessage());
            }
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };

    /** Held strongly, so the logger the handler is attached to is not collected mid-test. */
    private Logger logger;

    @BeforeEach
    void attach() {
        logger = Logger.getLogger(LegacyPrefixDeprecationFilter.class.getName());
        logger.addHandler(capture);
    }

    @AfterEach
    void detach() {
        logger.removeHandler(capture);
    }

    @Test
    void legacyPathAnswersAndWarnsOnce() {
        // A path no other test calls, so this process has not warned about it yet.
        String endpoint = "deprecation-probe-" + UUID.randomUUID();
        String path = "/_floci-gcp/" + endpoint;
        for (int i = 0; i < 3; i++) {
            given().when().get(path).then().statusCode(404).body("error", equalTo("NotFound"));
        }

        List<String> matching = warnings.stream().filter(m -> m.contains(path)).toList();
        assertEquals(1, matching.size(), "warnings: " + warnings);
        assertTrue(matching.getFirst().contains("use /_floci/" + endpoint + " instead"), matching.getFirst());
    }

    @Test
    void legacyHealthStillAnswersAndCanonicalPathDoesNotWarn() {
        given().when().get("/_floci-gcp/health").then().statusCode(200).body("status", equalTo("UP"));
        given().when().get("/_floci/health").then().statusCode(200);

        assertTrue(warnings.stream().noneMatch(m -> m.contains("Deprecated path /_floci/")), "warnings: " + warnings);
    }

    @Test
    void persistedGkeWebhookPathDoesNotWarn() {
        given().contentType("application/json")
                .body("{\"apiVersion\": \"authentication.k8s.io/v1\", \"spec\": {\"token\": \"t\"}}")
                .when().post("/_floci-gcp/gke/token-webhook")
                .then().statusCode(200).body("status.authenticated", equalTo(true));

        assertTrue(warnings.stream().noneMatch(m -> m.contains("token-webhook")), "warnings: " + warnings);
    }
}
