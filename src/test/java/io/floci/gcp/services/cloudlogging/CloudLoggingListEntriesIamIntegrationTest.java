package io.floci.gcp.services.cloudlogging;

import com.google.logging.v2.ListLogEntriesRequest;
import com.google.logging.v2.LogEntry;
import com.google.logging.v2.LoggingServiceV2Grpc;
import io.floci.gcp.services.credentials.CredentialTokenService;
import io.floci.gcp.testing.IamEnforceProfile;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.MetadataUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static io.floci.gcp.services.cloudlogging.AuditLogIntegrationTest.project;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
@TestProfile(IamEnforceProfile.class)
class CloudLoggingListEntriesIamIntegrationTest {

    private static final String DATA_ACCESS = "cloudaudit.googleapis.com%2Fdata_access";

    @Inject
    CredentialTokenService tokens;
    @TestHTTPResource
    URI endpoint;

    @Test
    void listingNeedsALogReadPermissionOnEveryRequestedResource() throws Exception {
        String project = project();
        String other = project();
        String reader = "reader@" + project + ".iam.gserviceaccount.com";
        String token = token(reader);
        write(project, "app", "started");
        write(other, "app", "started elsewhere");

        given().urlEncodingEnabled(false).header("Authorization", token).contentType("application/json")
                .body(Map.of("resourceNames", List.of("projects/" + project)))
                .when().post("/v2/entries:list")
                .then().statusCode(403).body("error.status", equalTo("PERMISSION_DENIED"))
                .body("error.details[0].'@type'", equalTo("type.googleapis.com/google.rpc.ErrorInfo"))
                .body("error.details[0].reason", equalTo("IAM_PERMISSION_DENIED"))
                .body("error.details[0].domain", equalTo("iam.googleapis.com"))
                .body("error.details[0].metadata.permission", equalTo("logging.logEntries.list"))
                .body("error.details[0].metadata.resource", equalTo("projects/" + project));
        assertEquals(Status.Code.PERMISSION_DENIED, assertThrows(StatusRuntimeException.class,
                () -> grpcList(token, "projects/" + project)).getStatus().getCode());

        bind(project, "roles/logging.viewer", reader);
        assertEquals(List.of("projects/" + project + "/logs/app"), logNames(token, List.of("projects/" + project)));
        assertEquals(List.of("projects/" + project + "/logs/app"),
                withoutAdminActivity(grpcList(token, "projects/" + project).stream().map(LogEntry::getLogName).toList()));

        given().urlEncodingEnabled(false).header("Authorization", token).contentType("application/json")
                .body(Map.of("resourceNames", List.of("projects/" + project, "projects/" + other)))
                .when().post("/v2/entries:list").then().statusCode(403)
                .body("error.details[0].metadata.resource", equalTo("projects/" + other));
    }

    @Test
    void dataAccessEntriesAreListedOnlyWithThePrivateLogPermission() {
        String project = project();
        String reader = "auditor@" + project + ".iam.gserviceaccount.com";
        String token = token(reader);
        given().contentType("application/json").body(Map.of("replication", Map.of("automatic", Map.of())))
                .when().post("/v1/projects/" + project + "/secrets?secretId=s").then().statusCode(200);
        given().urlEncodingEnabled(false).contentType("application/json")
                .body(Map.of("policy", Map.of("auditConfigs", List.of(Map.of("service", "secretmanager.googleapis.com",
                        "auditLogConfigs", List.of(Map.of("logType", "ADMIN_READ"))))), "updateMask", "auditConfigs"))
                .when().post("/v1/projects/" + project + ":setIamPolicy").then().statusCode(200);
        given().urlEncodingEnabled(false).when().get("/v1/projects/" + project + "/secrets/s").then().statusCode(200);
        write(project, "app", "read a secret");
        String dataAccess = "projects/" + project + "/logs/" + DATA_ACCESS;

        bind(project, "roles/logging.viewer", reader);
        assertEquals(List.of("projects/" + project + "/logs/app"), logNames(token, List.of("projects/" + project)),
                "Logs Viewer does not see Data Access audit logs");

        bind(project, "roles/logging.privateLogViewer", reader);
        assertEquals(List.of(dataAccess, "projects/" + project + "/logs/app"),
                logNames(token, List.of("projects/" + project)));
    }

    @Test
    void dataAccessEntriesAreRecognizedByTheirDecodedLogId() {
        String project = project();
        String reader = "decoder@" + project + ".iam.gserviceaccount.com";
        String token = token(reader);
        String lowerCase = "projects/" + project + "/logs/cloudaudit.googleapis.com%2fdata_access";
        write(project, "cloudaudit.googleapis.com%2fdata_access", "written by a client");
        write(project, "app", "started");

        bind(project, "roles/logging.viewer", reader);
        assertEquals(List.of("projects/" + project + "/logs/app"), logNames(token, List.of("projects/" + project)),
                "the log ID decodes to cloudaudit.googleapis.com/data_access");

        bind(project, "roles/logging.privateLogViewer", reader);
        assertEquals(List.of(lowerCase, "projects/" + project + "/logs/app"),
                logNames(token, List.of("projects/" + project)));
    }

    /**
     * Google's basic roles: Viewer "includes all permissions granted by the Logs Viewer (roles/logging.viewer) role";
     * Editor "doesn't let users [...] read Data Access audit logs that are in the _Default bucket"; Owner gives "full
     * access to most Google Cloud services" (https://docs.cloud.google.com/logging/docs/access-control).
     */
    @Test
    void basicRolesListEntriesAndOnlyOwnerSeesDataAccessEntries() {
        String project = project();
        String reader = "basic@" + project + ".iam.gserviceaccount.com";
        String token = token(reader);
        String dataAccess = "projects/" + project + "/logs/" + DATA_ACCESS;
        write(project, DATA_ACCESS, "read a secret");
        write(project, "app", "started");

        bind(project, "roles/viewer", reader);
        assertEquals(List.of("projects/" + project + "/logs/app"), logNames(token, List.of("projects/" + project)));

        bind(project, "roles/editor", reader);
        assertEquals(List.of("projects/" + project + "/logs/app"), logNames(token, List.of("projects/" + project)));

        bind(project, "roles/owner", reader);
        assertEquals(List.of(dataAccess, "projects/" + project + "/logs/app"),
                logNames(token, List.of("projects/" + project)));
    }

    /**
     * entries.list accepts "resource containers or specific LogViews"
     * (https://docs.cloud.google.com/logging/docs/reference/v2/rest/v2/entries/list), and a view shows only the
     * entries its filter selects from its bucket (https://docs.cloud.google.com/logging/docs/logs-views). The emulator
     * has no log buckets or views: it refuses a view name rather than answer an empty page.
     */
    @Test
    void logViewNamesAreRefusedAsUnsupported() throws Exception {
        String project = project();
        String reader = "views@" + project + ".iam.gserviceaccount.com";
        String token = token(reader);
        String view = "projects/" + project + "/locations/global/buckets/_Default/views/_AllLogs";
        write(project, "app", "started");
        bind(project, "roles/logging.viewer", reader);

        given().urlEncodingEnabled(false).header("Authorization", token).contentType("application/json")
                .body(Map.of("resourceNames", List.of(view)))
                .when().post("/v2/entries:list")
                .then().statusCode(501).body("error.status", equalTo("UNIMPLEMENTED"));
        assertEquals(Status.Code.UNIMPLEMENTED, assertThrows(StatusRuntimeException.class,
                () -> grpcList(token, view)).getStatus().getCode());
        given().urlEncodingEnabled(false).contentType("application/json")
                .body(Map.of("resourceNames", List.of(view)))
                .when().post("/v2/entries:list")
                .then().statusCode(501).body("error.status", equalTo("UNIMPLEMENTED"));

        given().urlEncodingEnabled(false).header("Authorization", token).contentType("application/json")
                .body(Map.of("resourceNames", List.of("projects/" + project + "/logs")))
                .when().post("/v2/entries:list")
                .then().statusCode(400).body("error.status", equalTo("INVALID_ARGUMENT"));
    }

    @Test
    void callersOutsideEnforcementStillListEverything() {
        String project = project();
        write(project, "app", "anonymous");

        assertEquals(List.of("projects/" + project + "/logs/app"), logNames(null, List.of("projects/" + project)));
    }

    private String token(String email) {
        return "Bearer " + tokens.mintImpersonatedToken(email, Instant.now().plusSeconds(300)).getTokenValue();
    }

    private static void write(String project, String log, String text) {
        given().urlEncodingEnabled(false).contentType("application/json")
                .body(Map.of("logName", "projects/" + project + "/logs/" + log, "resource", Map.of("type", "global"),
                        "entries", List.of(Map.of("textPayload", text))))
                .when().post("/v2/entries:write").then().statusCode(200);
    }

    private static void bind(String project, String role, String member) {
        given().urlEncodingEnabled(false).contentType("application/json")
                .body(Map.of("policy", Map.of("bindings", List.of(Map.of("role", role,
                        "members", List.of("serviceAccount:" + member)))), "updateMask", "bindings,etag"))
                .when().post("/v1/projects/" + project + ":setIamPolicy").then().statusCode(200);
    }

    private static List<String> logNames(String token, List<String> resourceNames) {
        RequestSpecification request = given().urlEncodingEnabled(false).contentType("application/json");
        if (token != null) {
            request = request.header("Authorization", token);
        }
        List<String> names = request.body(Map.of("resourceNames", resourceNames))
                .when().post("/v2/entries:list")
                .then().statusCode(200).extract().jsonPath().getList("entries.logName");
        return names == null ? List.of() : withoutAdminActivity(names);
    }

    /** The policy changes the tests make write Admin Activity entries, which every reader sees. */
    private static List<String> withoutAdminActivity(List<String> logNames) {
        return logNames.stream().filter(name -> !name.endsWith("/logs/cloudaudit.googleapis.com%2Factivity")).toList();
    }

    private List<LogEntry> grpcList(String token, String resourceName) throws InterruptedException {
        ManagedChannel channel = ManagedChannelBuilder.forAddress(endpoint.getHost(), endpoint.getPort())
                .usePlaintext().build();
        try {
            Metadata headers = new Metadata();
            headers.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), token);
            return LoggingServiceV2Grpc.newBlockingStub(channel)
                    .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
                    .withDeadlineAfter(10, TimeUnit.SECONDS)
                    .listLogEntries(ListLogEntriesRequest.newBuilder().addResourceNames(resourceName).build())
                    .getEntriesList();
        } finally {
            channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }
}
