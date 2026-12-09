package io.floci.gcp.services.cloudlogging;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Audit entries routed to a BigQuery sink, read back with GoogleSQL as a client queries them. The queries need the
 * floci-duck engine, so this needs Docker; skipped when no Docker daemon is reachable or
 * {@code -Dfloci.skip-docker-tests=true} is set.
 */
@QuarkusTest
@TestProfile(CloudLoggingBigQueryAuditExportIntegrationTest.DuckEngineProfile.class)
@EnabledIf("dockerAvailable")
class CloudLoggingBigQueryAuditExportIntegrationTest {
    private static final String PARENT = "projects/test-project";
    private static final String DAY = DateTimeFormatter.ofPattern("uuuuMMdd").withZone(ZoneOffset.UTC)
            .format(Instant.parse("2026-11-17T10:00:00Z"));

    public static class DuckEngineProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            // floci-duck calls back into the emulator, so the advertised port must be the one
            // the test instance listens on.
            return Map.of(
                    "floci-gcp.services.bigquery.mock", "false",
                    "quarkus.http.test-port", "18589",
                    "floci-gcp.port", "18589",
                    "floci-gcp.docker.resource-namespace", "logging-bq-audit-it");
        }
    }

    static boolean dockerAvailable() {
        if (Boolean.getBoolean("floci.skip-docker-tests")) {
            return false;
        }
        return System.getenv("DOCKER_HOST") != null || Files.exists(Path.of("/var/run/docker.sock"));
    }

    @Test
    void auditEntriesLandInTheAuditTableWithTheirPayloadAndOperationColumns() {
        String id = id("audit");
        String dataset = dataset("test-project", id);
        String log = PARENT + "/logs/cloudaudit.googleapis.com%2Factivity";
        sink(id, "bigquery.googleapis.com/projects/test-project/datasets/" + dataset,
                "logName=\"" + log + "\" AND labels.run=\"" + id + "\"");
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("@type", "type.googleapis.com/google.cloud.audit.AuditLog");
            payload.put("serviceName", "iam.googleapis.com");
            payload.put("methodName", "google.iam.admin.v1.CreateServiceAccountKey");
            payload.put("resourceName", "projects/-/serviceAccounts/sa@test-project.iam.gserviceaccount.com");
            payload.put("authenticationInfo", Map.of("principalEmail", "attacker@example.com"));
            payload.put("requestMetadata", Map.of("callerIp", "203.0.113.7",
                    "callerSuppliedUserAgent", "google-cloud-sdk"));
            payload.put("authorizationInfo", List.of(Map.of("resource", "projects/test-project",
                    "permission", "iam.serviceAccountKeys.create", "granted", true)));
            payload.put("status", Map.of("code", 7, "message", "PERMISSION_DENIED"));
            payload.put("request", Map.of("@type",
                    "type.googleapis.com/google.iam.admin.v1.CreateServiceAccountKeyRequest",
                    "name", "projects/-/serviceAccounts/sa@test-project.iam.gserviceaccount.com"));
            payload.put("response", Map.of("name", "keys/1"));
            payload.put("metadata", Map.of("reason", "rotation"));
            payload.put("serviceData", Map.of("@type", "type.googleapis.com/google.iam.v1.logging.AuditData",
                    "policyDelta", Map.of("bindingDeltas", List.of(Map.of("action", "ADD",
                            "role", "roles/owner", "member", "user:attacker@example.com")))));
            write(log, Map.of("timestamp", "2026-11-17T10:00:00Z", "severity", "NOTICE",
                    "labels", Map.of("run", id), "protoPayload", payload,
                    "operation", Map.of("id", "op-1", "producer", "iam.googleapis.com", "first", true)));
            String table = "cloudaudit_googleapis_com_activity_" + DAY;

            JsonPath schema = given().get(tableUrl("test-project", dataset, table)).then().statusCode(200)
                    .extract().jsonPath();
            List<String> top = schema.getList("schema.fields.name");
            assertTrue(top.containsAll(List.of("protopayload_auditlog", "operation")), top.toString());
            assertFalse(top.contains("protoPayload"), top.toString());
            String audit = "schema.fields.find { it.name == 'protopayload_auditlog' }";
            for (String json : List.of("requestJson", "responseJson", "metadataJson")) {
                assertEquals("STRING", schema.getString(audit + ".fields.find { it.name == '" + json + "' }.type"));
            }
            assertEquals("REPEATED", schema.getString(audit + ".fields.find { it.name == 'authorizationInfo' }.mode"));

            JsonPath row = query("SELECT protopayload_auditlog.methodName, "
                    + "protopayload_auditlog.authenticationInfo.principalEmail, "
                    + "protopayload_auditlog.requestMetadata.callerIp, protopayload_auditlog.serviceName, "
                    + "protopayload_auditlog.status.message, "
                    + "JSON_VALUE(protopayload_auditlog.requestJson, '$.name') AS requestName, "
                    + "JSON_VALUE(protopayload_auditlog.requestJson, '$.\"@type\"') AS requestType, "
                    + "JSON_VALUE(protopayload_auditlog.responseJson, '$.name') AS responseName, "
                    + "JSON_VALUE(protopayload_auditlog.metadataJson, '$.reason') AS reason, operation.id "
                    + "FROM `test-project." + dataset + "." + table + "` WHERE operation.first IS TRUE");
            assertEquals(List.of("google.iam.admin.v1.CreateServiceAccountKey", "attacker@example.com",
                    "203.0.113.7", "iam.googleapis.com", "PERMISSION_DENIED",
                    "projects/-/serviceAccounts/sa@test-project.iam.gserviceaccount.com",
                    "type.googleapis.com/google.iam.admin.v1.CreateServiceAccountKeyRequest", "keys/1", "rotation",
                    "op-1"), row.getList("rows[0].f.v"));

            JsonPath grants = query("SELECT bindingDelta.member, bindingDelta.role, auth.permission "
                    + "FROM `test-project." + dataset + "." + table + "`, "
                    + "UNNEST(protopayload_auditlog.servicedata_v1_iam.policyDelta.bindingDeltas) AS bindingDelta, "
                    + "UNNEST(protopayload_auditlog.authorizationInfo) AS auth "
                    + "WHERE bindingDelta.action = 'ADD' AND auth.granted");
            assertEquals(List.of("user:attacker@example.com", "roles/owner", "iam.serviceAccountKeys.create"),
                    grants.getList("rows[0].f.v"));
        } finally {
            deleteSink(id);
        }
    }

    private static String id(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private static String dataset(String project, String id) {
        String dataset = "logs_" + id.replace("-", "_");
        given().contentType("application/json")
                .body(Map.of("datasetReference", Map.of("projectId", project, "datasetId", dataset)))
                .post("/bigquery/v2/projects/" + project + "/datasets").then().statusCode(200);
        return dataset;
    }

    private static void sink(String id, String destination, String filter) {
        Map<String, Object> body = Map.of("name", id, "destination", destination, "filter", filter);
        given().queryParam("uniqueWriterIdentity", true).contentType("application/json").body(body)
                .post("/v2/" + PARENT + "/sinks").then().statusCode(200);
    }

    private static void deleteSink(String id) {
        given().delete("/v2/" + PARENT + "/sinks/" + id).then().statusCode(200);
    }

    private static void write(String log, Map<String, Object> entry) {
        given().urlEncodingEnabled(false).contentType("application/json")
                .body(Map.of("logName", log, "resource", Map.of("type", "global"), "entries", List.of(entry)))
                .post("/v2/entries:write").then().statusCode(200);
    }

    private static JsonPath query(String sql) {
        return given().contentType("application/json").body(Map.of("query", sql, "useLegacySql", false))
                .post("/bigquery/v2/projects/test-project/queries").then().log().ifValidationFails().statusCode(200)
                .body("jobComplete", equalTo(true)).body("totalRows", equalTo("1")).extract().jsonPath();
    }

    private static String tableUrl(String project, String dataset, String table) {
        return "/bigquery/v2/projects/" + project + "/datasets/" + dataset + "/tables/" + table;
    }
}
