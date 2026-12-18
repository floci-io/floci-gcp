package io.floci.gcp.lifecycle;

import io.floci.gcp.core.tls.TlsConfigSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.startsWith;

/**
 * The Floci control-plane contract: the same endpoints and required fields
 * under the canonical {@code /_floci} and the legacy {@code /_floci-gcp}, and a JSON 404 for an
 * unknown path under either prefix instead of the GCS routes.
 */
@QuarkusTest
class FlociControlPlaneIntegrationTest {

    private static final String TEST_PEM = "-----BEGIN CERTIFICATE-----\n"
            + "MIIBdGVzdC1vbmx5LWNlcnRpZmljYXRl\n"
            + "-----END CERTIFICATE-----\n";

    @Inject
    InitLifecycleState initLifecycleState;

    // The two lifecycle types must resolve to the same bean despite their matching simple names.
    @Inject
    io.floci.core.lifecycle.InitLifecycleState sharedInitLifecycleState;

    @Inject
    HealthController healthController;

    @Inject
    FlociControlPlaneController controlPlaneController;

    @Test
    void sharedHookStateAndGcpReadinessUseTheSameBean() {
        assertSame(initLifecycleState, sharedInitLifecycleState);
    }

    @Test
    void injectedHealthControllersReflectStartupSeedingStateTransitions() {
        assertTrue(initLifecycleState.isStartupSeedingCompleted());
        assertControllerHealth(healthController.health(), 200, "UP");
        assertControllerHealth(controlPlaneController.health(), 200, "UP");

        InitLifecycleState.StartupSeedingState previous = initLifecycleState.getStartupSeedingState();
        try {
            initLifecycleState.setStartupSeedingState(InitLifecycleState.StartupSeedingState.PENDING);
            assertControllerHealth(healthController.health(), 503, "DOWN");
            assertControllerHealth(controlPlaneController.health(), 503, "DOWN");

            initLifecycleState.setStartupSeedingState(InitLifecycleState.StartupSeedingState.FAILED);
            assertControllerHealth(healthController.health(), 503, "DOWN");
            assertControllerHealth(controlPlaneController.health(), 503, "DOWN");
        } finally {
            initLifecycleState.setStartupSeedingState(previous);
        }

        assertControllerHealth(healthController.health(), 200, "UP");
        assertControllerHealth(controlPlaneController.health(), 200, "UP");
    }

    private static void assertControllerHealth(Response response, int expectedStatus, String expectedBodyStatus) {
        assertEquals(expectedStatus, response.getStatus());
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getEntity();
        assertEquals(expectedBodyStatus, body.get("status"));
        assertEquals("gcp", body.get("cloud"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/_floci/health", "/_floci-gcp/health", "/health"})
    void healthAnswersTheRequiredFields(String path) {
        given()
                .when().get(path)
                .then()
                .statusCode(200)
                .contentType("application/json")
                .body("status", equalTo("UP"))
                .body("cloud", equalTo("gcp"))
                .body("version", notNullValue())
                .body("services.pubsub", equalTo("running"));

        given()
                .when().head(path)
                .then()
                .statusCode(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/_floci/health", "/_floci-gcp/health", "/health"})
    void healthAnswersServiceUnavailableWhileStartupSeedingIsPending(String path) {
        InitLifecycleState.StartupSeedingState previous = initLifecycleState.getStartupSeedingState();
        initLifecycleState.setStartupSeedingState(InitLifecycleState.StartupSeedingState.PENDING);
        try {
            given()
                    .when().get(path)
                    .then()
                    .statusCode(503)
                    .contentType("application/json")
                    .body("status", equalTo("DOWN"))
                    .body("cloud", equalTo("gcp"))
                    .body("version", notNullValue())
                    .body("services.pubsub", equalTo("running"));

            given()
                    .when().head(path)
                    .then()
                    .statusCode(503);
        } finally {
            initLifecycleState.setStartupSeedingState(previous);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"/_floci/health", "/_floci-gcp/health", "/health"})
    void healthAnswersServiceUnavailableWhenStartupSeedingFailed(String path) {
        InitLifecycleState.StartupSeedingState previous = initLifecycleState.getStartupSeedingState();
        initLifecycleState.setStartupSeedingState(InitLifecycleState.StartupSeedingState.FAILED);
        try {
            given()
                    .when().get(path)
                    .then()
                    .statusCode(503)
                    .contentType("application/json")
                    .body("status", equalTo("DOWN"))
                    .body("cloud", equalTo("gcp"))
                    .body("version", notNullValue())
                    .body("services.pubsub", equalTo("running"));

            given()
                    .when().head(path)
                    .then()
                    .statusCode(503);
        } finally {
            initLifecycleState.setStartupSeedingState(previous);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"/_floci/info", "/_floci-gcp/info"})
    void infoIsTheConsoleManifestAndKeepsItsOwnKeys(String path) {
        given()
                .when().get(path)
                .then()
                .statusCode(200)
                .body("manifest_version", equalTo(1))
                .body("console_contract", equalTo(2))
                .body("cloud", equalTo("gcp"))
                .body("emulator", equalTo("floci-gcp"))
                .body("version", notNullValue())
                .body("endpoint", notNullValue())
                .body("health_url", equalTo("/_floci/health"))
                .body("tls.enabled", equalTo(false))
                .body("services.pubsub", equalTo("enabled"))
                .body("defaults.project_id", equalTo("test-project"))
                .body("ui.enabled", equalTo(false))
                .body("port", equalTo(4588))
                .body("defaultProject", equalTo("test-project"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/_floci/init", "/_floci-gcp/init"})
    void initAnswersTheHookState(String path) {
        given()
                .when().get(path)
                .then()
                .statusCode(200)
                .body("completed.boot", equalTo(true))
                .body("completed", hasKey("ready"))
                .body("scripts", hasKey("ready"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/_floci/tls-cert", "/_floci-gcp/tls-cert", "/_floci/ca.pem", "/_floci-gcp/ca.pem"})
    void tlsCertAnswersTheJsonExplanationWhenTlsIsOff(String path) {
        given()
                .when().get(path)
                .then()
                .statusCode(404)
                .contentType("application/json")
                .body("tlsEnabled", equalTo(false))
                .body("error", equalTo("TLS is not enabled"));
    }

    @Test
    void caPemServesTheTlsCertPemAsPlainTextWhenACertificateIsServed() {
        String previous = TlsConfigSource.currentCertPem;
        TlsConfigSource.currentCertPem = TEST_PEM;
        try {
            String tlsCert = given()
                    .when().get("/_floci/tls-cert")
                    .then()
                    .statusCode(200)
                    .contentType("application/x-pem-file")
                    .extract().asString();

            for (String path : new String[] {"/_floci/ca.pem", "/_floci-gcp/ca.pem"}) {
                given()
                        .when().get(path)
                        .then()
                        .statusCode(200)
                        .contentType(startsWith("text/plain"))
                        .body(equalTo(tlsCert));
            }
            assertEquals(TEST_PEM, tlsCert);
        } finally {
            TlsConfigSource.currentCertPem = previous;
        }
    }

    @Test
    void certificateEndpointsAnswerTheirOwnAcceptType() {
        String previous = TlsConfigSource.currentCertPem;
        TlsConfigSource.currentCertPem = TEST_PEM;
        try {
            for (String path : new String[] {"/_floci/ca.pem", "/_floci-gcp/ca.pem"}) {
                given()
                        .accept("text/plain")
                        .when().get(path)
                        .then()
                        .statusCode(200)
                        .contentType(startsWith("text/plain"))
                        .body(equalTo(TEST_PEM));
            }
            given()
                    .accept("application/x-pem-file")
                    .when().get("/_floci/tls-cert")
                    .then()
                    .statusCode(200)
                    .contentType("application/x-pem-file")
                    .body(equalTo(TEST_PEM));
        } finally {
            TlsConfigSource.currentCertPem = previous;
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"text/plain", "application/json"})
    void caPemAnswersTheJsonExplanationWhenTlsIsOffWhateverTheAcceptType(String accept) {
        given()
                .accept(accept)
                .when().get("/_floci/ca.pem")
                .then()
                .statusCode(404)
                .contentType("application/json")
                .body("tlsEnabled", equalTo(false))
                .body("error", equalTo("TLS is not enabled"));
    }

    @Test
    void caPemCalledWithPostNamesGetInAllow() {
        given()
                .when().post("/_floci/ca.pem")
                .then()
                .statusCode(405)
                .header("Allow", equalTo("GET, HEAD"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/_floci/state/reset", "/_floci-gcp/state/reset"})
    void resetAnswersOk(String path) {
        given()
                .when().post(path)
                .then()
                .statusCode(200)
                .contentType("application/json")
                .body("status", equalTo("OK"));
    }

    @Test
    void resetOnTheCanonicalPrefixClearsServiceState() {
        String project = "control-plane-reset";
        String topic = "/v1/projects/" + project + "/topics/to-be-reset";

        given()
                .contentType("application/json")
                .body("{}")
                .when().put(topic)
                .then()
                .statusCode(200);

        given()
                .when().post("/_floci/state/reset")
                .then()
                .statusCode(200);

        given()
                .when().get(topic)
                .then()
                .statusCode(404);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/_floci/x", "/_floci/health/extra", "/_floci-gcp/x"})
    void unknownPathAnswersTheJsonNotFound(String path) {
        given()
                .when().get(path)
                .then()
                .statusCode(404)
                .contentType("application/json")
                .body("error", equalTo("NotFound"))
                .body("path", equalTo(path));

        given()
                .contentType("application/json")
                .body("{}")
                .when().post(path)
                .then()
                .statusCode(404)
                .body("error", equalTo("NotFound"))
                .body("path", equalTo(path));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/_floci/health", "/_floci-gcp/health"})
    void servedEndpointWithTheWrongMethodStaysMethodNotAllowed(String path) {
        given()
                .when().post(path)
                .then()
                .statusCode(405)
                .header("Allow", equalTo("GET, HEAD"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/_floci/state/reset", "/_floci-gcp/state/reset"})
    void stateEndpointCalledWithGetNamesPostInAllow(String path) {
        given()
                .when().get(path)
                .then()
                .statusCode(405)
                .header("Allow", equalTo("POST"));
    }

    @Test
    void bucketStyleHostDoesNotCaptureTheControlPlane() {
        given()
                .header("Host", "mybucket.storage.localhost:4588")
                .when().get("/_floci/health")
                .then()
                .statusCode(200)
                .body("cloud", equalTo("gcp"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/_floci/gke/token-webhook", "/_floci-gcp/gke/token-webhook"})
    void gkeTokenWebhookAnswersOnTheNewAndThePersistedPath(String path) {
        given()
                .contentType("application/json")
                .body("""
                        {"apiVersion": "authentication.k8s.io/v1beta1", "kind": "TokenReview",
                         "spec": {"token": "ya29.test-token"}}
                        """)
                .when().post(path)
                .then()
                .statusCode(200)
                .body("apiVersion", equalTo("authentication.k8s.io/v1beta1"))
                .body("kind", equalTo("TokenReview"))
                .body("status.authenticated", equalTo(true))
                .body("status.user.groups", hasItem("system:masters"));
    }

    @Test
    void bigQueryInternalRouteIsNotSwallowedByTheControlPlaneCatchAll() {
        given()
                .when().get("/_floci/bigquery/projects/control-plane/load-files/missing")
                .then()
                .statusCode(404)
                .body("error.status", equalTo("NOT_FOUND"));
    }
}
