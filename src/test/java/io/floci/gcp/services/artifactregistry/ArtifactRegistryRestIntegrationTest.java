package io.floci.gcp.services.artifactregistry;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;

/** The Artifact Registry v1 REST surface, with the requests Google's Terraform provider sends. */
@QuarkusTest
class ArtifactRegistryRestIntegrationTest {

    private static final String TYPES = "type.googleapis.com/google.devtools.artifactregistry.v1.";
    private static final String REPOSITORY = """
            {"format":"DOCKER","mode":"STANDARD_REPOSITORY","description":"one","labels":{"env":"test"},
             "dockerConfig":{"immutableTags":true},
             "cleanupPolicies":{"old":{"id":"old","action":"DELETE",
                                       "condition":{"tagState":"ANY","olderThan":"2592000s"}}}}""";

    @Test
    void repositoryLifecycle() {
        String parent = parent("ar-lifecycle");
        String repository = parent + "/repositories/app";

        // The operation's response has no times and no registry URI, as the live API answers.
        String create = given().contentType("application/json").queryParam("repository_id", "app").body(REPOSITORY)
                .when().post("/v1/" + parent + "/repositories")
                .then().statusCode(200)
                .body("name", startsWith(parent + "/operations/"))
                .body("done", equalTo(true))
                .body("metadata.'@type'", equalTo(TYPES + "OperationMetadata"))
                .body("response.'@type'", equalTo(TYPES + "Repository"))
                .body("response.name", equalTo(repository))
                .body("response.createTime", nullValue())
                .body("response.registryUri", nullValue())
                .extract().path("name");
        given().when().get("/v1/" + create)
                .then().statusCode(200)
                .body("done", equalTo(true))
                .body("response.name", equalTo(repository));
        given().contentType("application/json").queryParam("repositoryId", "app").body(REPOSITORY)
                .when().post("/v1/" + parent + "/repositories")
                .then().statusCode(409).body("error.status", equalTo("ALREADY_EXISTS"));

        given().when().get("/v1/" + repository)
                .then().statusCode(200)
                .body("format", equalTo("DOCKER"))
                .body("mode", equalTo("STANDARD_REPOSITORY"))
                .body("registryUri", equalTo("us-central1-docker.pkg.dev/ar-lifecycle/app"))
                .body("dockerConfig.immutableTags", equalTo(true))
                .body("cleanupPolicies.old.condition.olderThan", equalTo("2592000s"))
                .body("vulnerabilityScanningConfig.enablementState", equalTo("SCANNING_DISABLED"))
                .body("createTime", notNullValue());

        // An update answers with the repository itself, not an operation.
        given().contentType("application/json").queryParam("updateMask", "description")
                .body("{\"description\":\"two\",\"labels\":{\"env\":\"ignored\"}}")
                .when().patch("/v1/" + repository)
                .then().statusCode(200)
                .body("name", equalTo(repository))
                .body("description", equalTo("two"))
                .body("labels.env", equalTo("test"))
                .body("registryUri", nullValue());
        given().when().get("/v1/" + parent + "/repositories")
                .then().statusCode(200)
                .body("repositories.name", contains(repository))
                .body("repositories.description", contains("two"));

        given().when().delete("/v1/" + repository)
                .then().statusCode(200)
                .body("done", equalTo(true))
                .body("response.'@type'", equalTo("type.googleapis.com/google.protobuf.Empty"));
        given().when().get("/v1/" + repository)
                .then().statusCode(404)
                .body("error.status", equalTo("NOT_FOUND"))
                .body("error.message", equalTo("Requested entity was not found."));
        given().when().delete("/v1/" + repository).then().statusCode(404);
    }

    @Test
    void anotherFormatIsUnimplemented() {
        given().contentType("application/json").queryParam("repositoryId", "maven").body("{\"format\":\"MAVEN\"}")
                .when().post("/v1/" + parent("ar-format") + "/repositories")
                .then().statusCode(501).body("error.status", equalTo("UNIMPLEMENTED"));
    }

    @Test
    void theProtoNameOfTheUpdateMaskIsRead() {
        String parent = parent("ar-proto-names");
        createRepository(parent, "app");
        // A mask that went unread would let the other field through.
        given().contentType("application/json").queryParam("update_mask", "labels")
                .body("{\"description\":\"ignored\",\"labels\":{\"a\":\"b\"}}")
                .when().patch("/v1/" + parent + "/repositories/app")
                .then().statusCode(200)
                .body("description", equalTo("one"))
                .body("labels.a", equalTo("b"));
    }

    @Test
    void aPolicyBelongsToItsRepository() {
        String parent = parent("ar-iam");
        String repository = parent + "/repositories/app";
        String policy = """
                {"policy":{"bindings":[{"role":"roles/artifactregistry.reader","members":["user:a@example.com"]}]}}""";
        given().urlEncodingEnabled(false).when().get("/v1/" + repository + ":getIamPolicy")
                .then().statusCode(404).body("error.status", equalTo("NOT_FOUND"));
        given().urlEncodingEnabled(false).contentType("application/json").body(policy)
                .when().post("/v1/" + repository + ":setIamPolicy").then().statusCode(404);

        createRepository(parent, "app");
        given().urlEncodingEnabled(false).contentType("application/json").body(policy)
                .when().post("/v1/" + repository + ":setIamPolicy")
                .then().statusCode(200).body("etag", notNullValue());
        given().urlEncodingEnabled(false).queryParam("options.requestedPolicyVersion", "3")
                .when().get("/v1/" + repository + ":getIamPolicy")
                .then().statusCode(200)
                .body("bindings[0].role", equalTo("roles/artifactregistry.reader"))
                .body("bindings[0].members", contains("user:a@example.com"));
        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"permissions\":[\"artifactregistry.repositories.get\"]}")
                .when().post("/v1/" + repository + ":testIamPermissions")
                .then().statusCode(200).body("permissions", contains("artifactregistry.repositories.get"));

        // A repository that takes a deleted one's name does not get its policy.
        given().when().delete("/v1/" + repository).then().statusCode(200);
        createRepository(parent, "app");
        given().urlEncodingEnabled(false).when().get("/v1/" + repository + ":getIamPolicy")
                .then().statusCode(200).body("bindings", nullValue());
    }

    @Test
    void mockModeServesNoRegistry() {
        String parent = parent("ar-mock");
        createRepository(parent, "app");

        given().when().get("/v1/" + parent + "/repositories/app/dockerImages")
                .then().statusCode(200).body("dockerImages", nullValue());
        given().when().get("/v2/").then().statusCode(503).body("errors[0].code", equalTo("UNAVAILABLE"));
        given().when().get("/v2/us-central1-docker.pkg.dev/ar-mock/app/web/manifests/v1")
                .then().statusCode(503).body("errors[0].code", equalTo("UNAVAILABLE"));
    }

    /** The live API can only get and cancel an operation. */
    @Test
    void operationsAreNeitherListedNorDeleted() {
        String parent = parent("ar-operations");
        String operation = createRepository(parent, "app");

        given().header("Host", "artifactregistry.googleapis.com").when().get("/v1/" + parent + "/operations")
                .then().statusCode(501).body("error.status", equalTo("UNIMPLEMENTED"));
        given().header("Host", "eventarc.googleapis.com").when().get("/v1/" + parent + "/operations")
                .then().statusCode(200).body("operations", nullValue());
        given().when().delete("/v1/" + operation)
                .then().statusCode(501).body("error.status", equalTo("UNIMPLEMENTED"));
        given().when().get("/v1/" + operation).then().statusCode(200).body("done", equalTo(true));
        given().urlEncodingEnabled(false).when().post("/v1/" + operation + ":cancel").then().statusCode(200);
    }

    private static String createRepository(String parent, String id) {
        return given().contentType("application/json").queryParam("repositoryId", id).body(REPOSITORY)
                .when().post("/v1/" + parent + "/repositories")
                .then().statusCode(200).extract().path("name");
    }

    private static String parent(String project) {
        return "projects/" + project + "/locations/us-central1";
    }
}
