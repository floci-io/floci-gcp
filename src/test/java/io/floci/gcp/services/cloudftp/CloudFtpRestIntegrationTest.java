package io.floci.gcp.services.cloudftp;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;

/** The Cloud FTP v1 REST surface, with the requests Google's Terraform provider sends. */
@QuarkusTest
class CloudFtpRestIntegrationTest {

    private static final String METADATA_TYPE = "type.googleapis.com/google.cloud.ftp.v1.OperationMetadata";
    private static final String SERVER = """
            {"accessType":"EXTERNAL","displayName":"one","labels":{"env":"test"},
             "externalConfig":{"allowedCidrBlocks":["10.0.0.0/8"]}}""";
    private static final String USER = """
            {"customerServiceAccount":"sa@p.iam.gserviceaccount.com",
             "userCredentials":[{"credentialName":"k","credentialType":"PUBLIC_KEY","sshPublicKeyBody":"ssh-ed25519 AAAA"}],
             "storageDirectoryMappings":[{"bucket":"b","bucketPrefix":"p","directory":"/in","permission":"READ_ONLY"}]}""";

    @Test
    void serverAndUserLifecycle() {
        String parent = parent("ftp-lifecycle");
        String server = parent + "/servers/sftp-srv";
        String user = server + "/users/alice";

        String create = given().contentType("application/json").queryParam("serverId", "sftp-srv").body(SERVER)
                .when().post("/v1/" + parent + "/servers")
                .then().statusCode(200)
                .body("name", startsWith(parent + "/operations/"))
                .body("done", equalTo(true))
                .body("metadata.'@type'", equalTo(METADATA_TYPE))
                .body("metadata.target", equalTo(server))
                .body("metadata.verb", equalTo("create"))
                .body("response.'@type'", equalTo("type.googleapis.com/google.cloud.ftp.v1.Server"))
                .body("response.name", equalTo(server))
                .extract().path("name");
        given().when().get("/v1/" + create)
                .then().statusCode(200)
                .body("done", equalTo(true))
                .body("response.name", equalTo(server));
        given().contentType("application/json").queryParam("serverId", "sftp-srv").body(SERVER)
                .when().post("/v1/" + parent + "/servers")
                .then().statusCode(409).body("error.status", equalTo("ALREADY_EXISTS"));

        given().contentType("application/json").queryParam("updateMask", "displayName,externalConfig")
                .body("{\"displayName\":\"two\",\"externalConfig\":{\"allowedCidrBlocks\":[\"172.16.0.0/12\"]}}")
                .when().patch("/v1/" + server)
                .then().statusCode(200).body("metadata.verb", equalTo("update"));
        given().when().get("/v1/" + server)
                .then().statusCode(200)
                .body("displayName", equalTo("two"))
                .body("labels.env", equalTo("test"))
                .body("externalConfig.allowedCidrBlocks", contains("172.16.0.0/12"))
                .body("externalConfig.ipAddress", notNullValue())
                .body("serviceAgent", endsWith("@gcp-sa-ftp.iam.gserviceaccount.com"))
                .body("state", equalTo("ACTIVE"));

        given().urlEncodingEnabled(false).contentType("application/json").body("{}")
                .when().post("/v1/" + server + ":stop")
                .then().statusCode(200).body("response.state", equalTo("STOPPED"));
        given().urlEncodingEnabled(false)
                .when().post("/v1/" + server + ":start")
                .then().statusCode(200).body("response.state", equalTo("ACTIVE"));

        given().contentType("application/json").queryParam("user_id", "alice").body(USER)
                .when().post("/v1/" + server + "/users")
                .then().statusCode(200).body("response.name", equalTo(user));
        given().when().get("/v1/" + user)
                .then().statusCode(200)
                .body("username", equalTo("alice"))
                .body("state", equalTo("ACTIVE"))
                .body("userCredentials[0].credentialType", equalTo("PUBLIC_KEY"))
                .body("storageDirectoryMappings[0].bucketPrefix", equalTo("p"));
        given().contentType("application/json").queryParam("updateMask", "labels").body("{\"labels\":{\"a\":\"b\"}}")
                .when().patch("/v1/" + user)
                .then().statusCode(200).body("response.labels.a", equalTo("b"));

        given().when().delete("/v1/" + server)
                .then().statusCode(400).body("error.status", equalTo("FAILED_PRECONDITION"));
        given().queryParam("force", "true").when().delete("/v1/" + user)
                .then().statusCode(200)
                .body("metadata.verb", equalTo("delete"))
                .body("response.'@type'", equalTo("type.googleapis.com/google.protobuf.Empty"));
        given().when().delete("/v1/" + server).then().statusCode(200);
        given().when().get("/v1/" + server)
                .then().statusCode(404).body("error.status", equalTo("NOT_FOUND"));
    }

    @Test
    void viewsAreReadByNameAndByNumber() {
        String parent = parent("ftp-views");
        String server = parent + "/servers/s1";
        createServer(parent, "s1");
        given().contentType("application/json").queryParam("userId", "alice").body(USER)
                .when().post("/v1/" + server + "/users").then().statusCode(200);

        for (String basic : new String[] {"SERVER_VIEW_BASIC", "1", "SERVER_VIEW_UNSPECIFIED", "0"}) {
            given().queryParam("view", basic).when().get("/v1/" + server)
                    .then().statusCode(200)
                    .body("displayName", equalTo("one"))
                    .body("externalConfig", nullValue())
                    .body("googleManagedServerCredential", nullValue());
        }
        for (String basic : new String[] {"USER_VIEW_BASIC", "1", "USER_VIEW_UNSPECIFIED", "0"}) {
            given().queryParam("view", basic).when().get("/v1/" + server + "/users/alice")
                    .then().statusCode(200)
                    .body("username", equalTo("alice"))
                    .body("userCredentials", nullValue())
                    .body("storageDirectoryMappings", nullValue());
        }
        given().when().get("/v1/" + server)
                .then().statusCode(200)
                .body("externalConfig.allowedCidrBlocks", contains("10.0.0.0/8"));
        given().when().get("/v1/" + server + "/users/alice")
                .then().statusCode(200)
                .body("userCredentials.credentialName", hasSize(1));
        for (String full : new String[] {"SERVER_VIEW_FULL", "2"}) {
            given().queryParam("view", full).when().get("/v1/" + parent + "/servers")
                    .then().statusCode(200)
                    .body("servers[0].externalConfig.allowedCidrBlocks", contains("10.0.0.0/8"));
        }
        given().when().get("/v1/" + parent + "/servers")
                .then().statusCode(200)
                .body("servers.name", contains(server))
                .body("servers[0].externalConfig", nullValue());
        given().when().get("/v1/" + server + "/users")
                .then().statusCode(200)
                .body("users[0].username", equalTo("alice"))
                .body("users[0].userCredentials", nullValue());
    }

    @Test
    void parametersAreReadByTheirProtoNames() {
        String parent = parent("ftp-proto-names");
        String server = parent + "/servers/s1";
        String user = server + "/users/alice";
        given().contentType("application/json").queryParam("server_id", "s1").body(SERVER)
                .when().post("/v1/" + parent + "/servers").then().statusCode(200);
        given().contentType("application/json").queryParam("user_id", "alice").body(USER)
                .when().post("/v1/" + server + "/users").then().statusCode(200);

        // A mask that went unread would let the other field through.
        given().contentType("application/json").queryParam("update_mask", "display_name")
                .body("{\"displayName\":\"two\",\"labels\":{\"env\":\"changed\"}}")
                .when().patch("/v1/" + server)
                .then().statusCode(200)
                .body("response.displayName", equalTo("two"))
                .body("response.labels.env", equalTo("test"));
        given().contentType("application/json").queryParam("update_mask", "labels")
                .body("{\"customerServiceAccount\":\"other@p.iam.gserviceaccount.com\",\"labels\":{\"a\":\"b\"}}")
                .when().patch("/v1/" + user)
                .then().statusCode(200)
                .body("response.labels.a", equalTo("b"))
                .body("response.customerServiceAccount", equalTo("sa@p.iam.gserviceaccount.com"));
    }

    /** gcloud calls v1alpha: the same resources, polled under the same prefix, with nested update masks. */
    @Test
    void v1AlphaServesTheSameResources() {
        String parent = parent("ftp-v1alpha");
        String server = parent + "/servers/s1";
        String operation = given().contentType("application/json").queryParam("serverId", "s1").body(SERVER)
                .when().post("/v1alpha/" + parent + "/servers")
                .then().statusCode(200)
                .body("done", equalTo(true))
                .body("metadata.apiVersion", equalTo("v1alpha"))
                .extract().path("name");
        given().when().get("/v1alpha/" + operation)
                .then().statusCode(200)
                .body("metadata.'@type'", equalTo(METADATA_TYPE))
                .body("metadata.apiVersion", equalTo("v1alpha"))
                .body("response.name", equalTo(server));
        given().when().get("/v1alpha/" + parent + "/operations/missing")
                .then().statusCode(404).body("error.status", equalTo("NOT_FOUND"));

        given().contentType("application/json").queryParam("updateMask", "externalConfig.allowedCidrBlocks")
                .body("{\"externalConfig\":{\"allowedCidrBlocks\":[\"172.16.0.0/12\"]}}")
                .when().patch("/v1alpha/" + server).then().statusCode(200);
        given().urlEncodingEnabled(false).when().post("/v1alpha/" + server + ":stop").then().statusCode(200);
        given().when().get("/v1/" + server)
                .then().statusCode(200)
                .body("displayName", equalTo("one"))
                .body("state", equalTo("STOPPED"))
                .body("externalConfig.allowedCidrBlocks", contains("172.16.0.0/12"));
        given().when().delete("/v1/" + server)
                .then().statusCode(200).body("metadata.apiVersion", equalTo("v1"));
    }

    @Test
    void operationsAreListedForTheFtpHostOnly() {
        String parent = parent("ftp-operations");
        String operation = createServer(parent, "s1");

        given().header("Host", "ftp.googleapis.com").when().get("/v1/" + parent + "/operations")
                .then().statusCode(200).body("operations.name", contains(operation));
        given().header("Host", "eventarc.googleapis.com").when().get("/v1/" + parent + "/operations")
                .then().statusCode(200).body("operations", nullValue());

        given().urlEncodingEnabled(false).contentType("application/json").body("{}")
                .when().post("/v1/" + operation + ":cancel").then().statusCode(200);
        given().when().delete("/v1/" + operation).then().statusCode(200);
        given().when().get("/v1/" + operation).then().statusCode(404);
    }

    private static String createServer(String parent, String id) {
        return given().contentType("application/json").queryParam("serverId", id).body(SERVER)
                .when().post("/v1/" + parent + "/servers")
                .then().statusCode(200).extract().path("name");
    }

    private static String parent(String project) {
        return "projects/" + project + "/locations/us-west1";
    }
}
