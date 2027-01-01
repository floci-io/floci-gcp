package io.floci.gcp.services.pubsub;

import com.google.iam.v1.IAMPolicyGrpc;
import com.google.iam.v1.TestIamPermissionsRequest;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The accepted permissions and the texts are what Pub/Sub answered to the same requests. */
@QuarkusTest
class PubSubTestPermissionsIntegrationTest {

    private static final List<String> TAGS =
            List.of("createTagBinding", "deleteTagBinding", "listEffectiveTags", "listTagBindings");

    @TestHTTPResource
    URI endpoint;

    private final String project = "projects/pubsub-permissions-" + UUID.randomUUID().toString().substring(0, 8);
    private ManagedChannel channel;

    @BeforeEach
    void setUp() {
        channel = ManagedChannelBuilder.forAddress(endpoint.getHost(), endpoint.getPort()).usePlaintext().build();
        rest().body(Map.of()).put("/v1/" + project + "/topics/tested").then().statusCode(200);
        rest().body(Map.of("topic", project + "/topics/tested")).put("/v1/" + project + "/subscriptions/tested")
                .then().statusCode(200);
        rest().body(Map.of("subscription", project + "/subscriptions/tested"))
                .put("/v1/" + project + "/snapshots/tested").then().statusCode(200);
        rest().body(Map.of("type", "AVRO", "definition", "\"int\""))
                .post("/v1/" + project + "/schemas?schemaId=tested").then().statusCode(200);
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }

    @ParameterizedTest
    @CsvSource({
            "topics, attachSubscription delete detachSubscription get getIamPolicy publish setIamPolicy update "
                    + "updateTag",
            "subscriptions, consume delete get getIamPolicy setIamPolicy update",
            "snapshots, delete get getIamPolicy seek setIamPolicy update",
            "schemas, attach commit delete get getIamPolicy listRevisions rollback setIamPolicy"})
    void eachKindTakesItsOwnPermissionsAndNoOther(String kind, String actions) {
        String resource = project + "/" + kind + "/tested";
        List<String> own = Stream.concat(Arrays.stream(actions.split(" ")),
                kind.equals("schemas") ? Stream.empty() : TAGS.stream()).map(action -> name(kind, action)).toList();

        assertEquals(own, overGrpc(resource, own));
        overRest(resource, own).statusCode(200).body("permissions", equalTo(own));

        List<String> others = Stream.concat(
                Stream.of(name(kind, "create"), name(kind, "list"), name(kind, "bogus"), "storage.buckets.get"),
                Stream.of("topics", "subscriptions", "snapshots", "schemas").filter(other -> !other.equals(kind))
                        .map(other -> name(other, "get"))).toList();
        for (String other : others) {
            assertRefused(resource, List.of(own.getFirst(), other),
                    "Permission " + other + " is not valid for this resource.");
        }
    }

    @Test
    void schemasTakeNeitherTheirProjectPermissionsNorTagPermissions() {
        for (String action : List.of("validate", "createTagBinding", "listEffectiveTags")) {
            assertRefused(project + "/schemas/tested", List.of(name("schemas", action)),
                    "Permission pubsub.schemas." + action + " is not valid for this resource.");
        }
    }

    @Test
    void theFirstBadPermissionIsReportedAndItsFormatIsCheckedFirst() {
        String topic = project + "/topics/tested";
        for (String malformed : List.of("", "bogus", "pubsub.*", "pubsub.topics.*", "pubsub.topics.get-x",
                "a.b.c.d", " pubsub.topics.get")) {
            assertRefused(topic, List.of(malformed), "The permission " + malformed + " is invalid.");
        }
        assertRefused(topic, List.of("pubsub.topics.get_x"),
                "Permission pubsub.topics.get_x is not valid for this resource.");
        assertRefused(topic, List.of("pubsub.schemas.get", "bogus"),
                "Permission pubsub.schemas.get is not valid for this resource.");
        assertRefused(topic, List.of("bogus", "pubsub.schemas.get"), "The permission bogus is invalid.");
    }

    @ParameterizedTest
    @CsvSource({"topics", "subscriptions", "snapshots", "schemas"})
    void aMissingResourceIsReportedBeforeThePermissions(String kind) {
        String missing = project + "/" + kind + "/missing";
        for (String permission : List.of(name(kind, "get"), "bogus")) {
            StatusRuntimeException refused = assertThrows(StatusRuntimeException.class,
                    () -> overGrpc(missing, List.of(permission)));
            assertEquals(Status.Code.NOT_FOUND, refused.getStatus().getCode());
            overRest(missing, List.of(permission)).statusCode(404).body("error.status", equalTo("NOT_FOUND"));
        }
    }

    @Test
    void restReadsOneStringAsAListOfOneAndSkipsNull() {
        String topic = project + "/topics/tested";
        List<String> get = List.of("pubsub.topics.get");

        overRest(topic, "pubsub.topics.get").statusCode(200).body("permissions", equalTo(get));
        overRest(topic, Arrays.asList("pubsub.topics.get", null)).statusCode(200).body("permissions", equalTo(get));
        overRest(topic, List.of()).statusCode(200).body("permissions", empty());
        overRest(project + "/schemas/tested", "pubsub.schemas.get").statusCode(200)
                .body("permissions", equalTo(List.of("pubsub.schemas.get")));
    }

    @ParameterizedTest
    @CsvSource({"topics", "subscriptions", "snapshots", "schemas"})
    void restRefusesPermissionsThatAreNoStringsBeforeItLooksForTheResource(String kind) {
        for (String id : List.of("tested", "missing")) {
            String resource = project + "/" + kind + "/" + id;
            overRest(resource, Map.of()).statusCode(400).body("error.status", equalTo("INVALID_ARGUMENT"))
                    .body("error.message",
                            equalTo("Invalid value (permissions), Starting an object on a scalar field"));
            overRest(resource, List.of(name(kind, "get"), 1)).statusCode(400)
                    .body("error.message", equalTo("Invalid value at 'permissions[0]' (TYPE_STRING), 1"));
        }
    }

    private void assertRefused(String resource, List<String> permissions, String message) {
        StatusRuntimeException refused =
                assertThrows(StatusRuntimeException.class, () -> overGrpc(resource, permissions));
        assertEquals(message, refused.getStatus().getDescription());
        assertEquals(Status.Code.INVALID_ARGUMENT, refused.getStatus().getCode());
        overRest(resource, permissions).statusCode(400).body("error.message", equalTo(message))
                .body("error.status", equalTo("INVALID_ARGUMENT"));
    }

    private List<String> overGrpc(String resource, List<String> permissions) {
        return IAMPolicyGrpc.newBlockingStub(channel).withDeadlineAfter(30, TimeUnit.SECONDS)
                .testIamPermissions(TestIamPermissionsRequest.newBuilder().setResource(resource)
                        .addAllPermissions(permissions).build()).getPermissionsList();
    }

    private static ValidatableResponse overRest(String resource, Object permissions) {
        return rest().body(Map.of("permissions", permissions)).post("/v1/" + resource + ":testIamPermissions").then();
    }

    /** RestAssured would escape the colon of a custom verb. */
    private static RequestSpecification rest() {
        return given().urlEncodingEnabled(false).contentType("application/json");
    }

    private static String name(String kind, String action) {
        return "pubsub." + kind + "." + action;
    }
}
