package io.floci.gcp.services.cloudlogging;

import io.floci.gcp.core.common.JacksonConfig;
import io.floci.gcp.services.credentials.CredentialTokenService;
import io.floci.gcp.services.iam.authorization.AuditRequest;
import io.floci.gcp.services.iam.authorization.IamOperation;
import io.floci.gcp.services.secretmanager.SecretManagerIamAuthorizationAdapter;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.floci.gcp.services.cloudlogging.AuditLogIntegrationTest.project;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class AuditLogRecorderTest {

    @Inject
    AuditLogRecorder recorder;
    @Inject
    SecretManagerIamAuthorizationAdapter secretManager;
    @Inject
    CredentialTokenService tokens;

    @Test
    void begin_dataAccessOff_buildsNoAuditContext() {
        String project = project();

        assertTrue(begin(project, "AccessSecretVersion", null).isEmpty(),
                "a Data Access read writes no entry while no auditConfigs enable its type");

        enable(project, Map.of("logType", "ADMIN_READ"));
        assertTrue(begin(project, "AccessSecretVersion", null).isEmpty(), "DATA_READ is still off");

        enable(project, Map.of("logType", "DATA_READ"));
        assertTrue(begin(project, "AccessSecretVersion", null).isPresent());
    }

    @Test
    void begin_callerExemptedFromEveryEnabledType_buildsNoAuditContext() {
        String project = project();
        String caller = "batch@" + project + ".iam.gserviceaccount.com";
        String authorization = "Bearer "
                + tokens.mintImpersonatedToken(caller, Instant.now().plusSeconds(300)).getTokenValue();
        enable(project, Map.of("logType", "DATA_READ", "exemptedMembers", List.of("serviceAccount:" + caller)));

        assertTrue(begin(project, "AccessSecretVersion", authorization).isEmpty());
        assertTrue(begin(project, "AccessSecretVersion", null).isPresent(), "other callers are still logged");
    }

    private Optional<AuditLogRecorder.Call> begin(String project, String method, String authorization) {
        return recorder.begin(secretManager,
                new IamOperation(method, "projects/" + project + "/secrets/db-password/versions/1"),
                new AuditRequest("GET", JacksonConfig.jsonMapper().createObjectNode(), Map.of(), false),
                authorization, "127.0.0.1", "test");
    }

    private static void enable(String project, Map<String, Object> logConfig) {
        given().urlEncodingEnabled(false).contentType("application/json")
                .body(Map.of("policy", Map.of("auditConfigs", List.of(Map.of("service", "secretmanager.googleapis.com",
                        "auditLogConfigs", List.of(logConfig)))), "updateMask", "auditConfigs"))
                .when().post("/v1/projects/" + project + ":setIamPolicy").then().statusCode(200);
    }
}
