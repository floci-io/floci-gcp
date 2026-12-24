package io.floci.gcp.core.common;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;

/** A known project's number in a REST path addresses the same data as its ID (BL-175). */
@QuarkusTest
class RestProjectNumberPathIntegrationTest {

    @Test
    void aSecretCreatedByIdIsReadByNumberAndNamedById() {
        String project = "rest-number-secrets";
        String number = ProjectNumbers.of(project);

        given().contentType("application/json")
                .body("{\"replication\": {\"automatic\": {}}}")
                .queryParam("secretId", "s")
                .when().post("/v1/projects/" + project + "/secrets")
                .then().statusCode(200);

        given().when().get("/v1/projects/" + number + "/secrets/s")
                .then().statusCode(200)
                .body("name", equalTo("projects/" + project + "/secrets/s"));
        given().urlEncodingEnabled(false).when().get("/v1/projects/" + number + "/secrets/s:getIamPolicy")
                .then().statusCode(200);
        given().when().get("/v1/projects/" + number + "/secrets")
                .then().statusCode(200)
                .body("secrets.name", hasItem("projects/" + project + "/secrets/s"));
    }

    @Test
    void aTopicCreatedByNumberIsReadById() {
        String project = "rest-number-topics";
        String number = ProjectNumbers.of(project);
        given().when().get("/v1/projects/" + project + "/topics").then().statusCode(200);

        given().contentType("application/json").body("{}")
                .when().put("/v1/projects/" + number + "/topics/topic")
                .then().statusCode(200)
                .body("name", equalTo("projects/" + project + "/topics/topic"));

        given().when().get("/v1/projects/" + project + "/topics/topic")
                .then().statusCode(200)
                .body("name", equalTo("projects/" + project + "/topics/topic"));
    }

    @Test
    void aNumberNoKnownProjectHasIsLeftAsSent() {
        given().when().get("/v1/projects/100000000001/secrets/missing")
                .then().statusCode(404);
    }

    @Test
    void aGcsXmlObjectNamedLikeAProjectPathKeepsItsName() {
        String bucket = "rest-number-xml";
        String object = "v1/projects/" + ProjectNumbers.of("test-project") + "/file";
        given().contentType("application/json").body(Map.of("name", bucket))
                .when().post("/storage/v1/b?project=test-project")
                .then().statusCode(200);

        given().contentType("application/octet-stream").body("xml body".getBytes(StandardCharsets.UTF_8))
                .when().put("/" + bucket + "/" + object)
                .then().statusCode(200);

        given().when().get("/" + bucket + "/" + object)
                .then().statusCode(200)
                .body(equalTo("xml body"));
        given().when().get("/storage/v1/b/" + bucket + "/o")
                .then().statusCode(200)
                .body("items.name", hasItem(object));
    }

    @Test
    void anXmlObjectInABucketNamedLikeAnApiRootKeepsItsName() {
        String number = ProjectNumbers.of("test-project");
        Map<String, String> objects = Map.of(
                "run", "v2/projects/" + number + "/x",
                "dns", "v1/projects/" + number + "/x",
                "upload", "bigquery/v2/projects/" + number + "/x");
        objects.forEach((bucket, object) -> {
            given().contentType("application/json").body(Map.of("name", bucket))
                    .when().post("/storage/v1/b?project=test-project")
                    .then().statusCode(200);
            given().contentType("application/octet-stream").body(object.getBytes(StandardCharsets.UTF_8))
                    .when().put("/" + bucket + "/" + object)
                    .then().statusCode(200);
            given().when().get("/storage/v1/b/" + bucket + "/o")
                    .then().statusCode(200)
                    .body("items.name", hasItem(object));
        });
    }
}
