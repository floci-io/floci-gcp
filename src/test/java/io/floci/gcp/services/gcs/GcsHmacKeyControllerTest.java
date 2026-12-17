package io.floci.gcp.services.gcs;

import io.floci.gcp.core.common.ProjectNumbers;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ExtractableResponse;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** HMAC keys, the credentials S3-compatible clients use against GCS. */
@QuarkusTest
class GcsHmacKeyControllerTest {

    private static final String PROJECT = "test-project";
    private static final String EMAIL = "compat@test-project.iam.gserviceaccount.com";

    private String createKey() {
        return given().queryParam("serviceAccountEmail", EMAIL)
                .when().post("/storage/v1/projects/" + PROJECT + "/hmacKeys")
                .then().statusCode(200)
                .body("kind", equalTo("storage#hmacKey"))
                .body("secret", notNullValue())
                .body("metadata.state", equalTo("ACTIVE"))
                .extract().path("metadata.accessId");
    }

    @Test
    void createReturnsAnAccessIdAndSecret() {
        String accessId = createKey();
        org.junit.jupiter.api.Assertions.assertTrue(accessId.startsWith("GOOG"));
    }

    @Test
    void createRequiresAServiceAccountEmail() {
        given().when().post("/storage/v1/projects/" + PROJECT + "/hmacKeys")
                .then().statusCode(400);
    }

    @Test
    void theProjectNumberAndTheProjectIdAddressTheSameKeys() {
        String number = ProjectNumbers.of(PROJECT);
        String byId = createKey();
        String byNumber = given().queryParam("serviceAccountEmail", EMAIL)
                .when().post("/storage/v1/projects/" + number + "/hmacKeys")
                .then().statusCode(200)
                .body("metadata.projectId", equalTo(PROJECT))
                .extract().path("metadata.accessId");

        given().when().get("/storage/v1/projects/" + number + "/hmacKeys/" + byId)
                .then().statusCode(200)
                .body("projectId", equalTo(PROJECT))
                .body("selfLink", equalTo(testBaseUri.resolve(
                        "/storage/v1/projects/" + PROJECT + "/hmacKeys/" + byId).toString()));
        given().when().get("/storage/v1/projects/" + PROJECT + "/hmacKeys/" + byNumber)
                .then().statusCode(200);
        given().when().get("/storage/v1/projects/" + number + "/hmacKeys")
                .then().statusCode(200)
                .body("items.accessId", hasItem(byId))
                .body("items.accessId", hasItem(byNumber));
    }

    @TestHTTPResource
    URI testBaseUri;

    @Test
    void returnsTheKeyResourceLinkInMetadata() {
        String collection = "/storage/v1/projects/" + PROJECT + "/hmacKeys";
        ExtractableResponse<Response> created = given().queryParam("serviceAccountEmail", EMAIL).post(collection)
                .then().statusCode(200).extract();
        String id = created.path("metadata.accessId");
        String keyPath = collection + "/" + id;
        try {
            String createdLink = created.path("metadata.selfLink");
            String fetchedLink = given().get(keyPath).then().statusCode(200).extract().path("selfLink");
            String listedLink = given().get(collection).then().statusCode(200).extract()
                    .path("items.find { it.accessId == '%s' }.selfLink".formatted(id));
            String updatedLink = given().contentType("application/json").body(Map.of("state", "INACTIVE"))
                    .put(keyPath).then().statusCode(200).extract().path("selfLink");
            String expected = testBaseUri.resolve(keyPath).toString();
            assertAll(
                    () -> assertEquals(expected, createdLink, "create metadata selfLink"),
                    () -> assertEquals(expected, fetchedLink, "get metadata selfLink"),
                    () -> assertEquals(expected, listedLink, "list metadata selfLink"),
                    () -> assertEquals(expected, updatedLink, "update metadata selfLink"));
        } finally {
            given().contentType("application/json").body(Map.of("state", "INACTIVE"))
                    .put(keyPath).then().statusCode(200);
            given().delete(keyPath).then().statusCode(204);
        }
    }

    @Test
    void theKeyResourceLinkEncodesTheProjectPathSegment() {
        String collection = "/storage/v1/projects/test%20project/hmacKeys";
        ExtractableResponse<Response> created = given().urlEncodingEnabled(false)
                .queryParam("serviceAccountEmail", EMAIL).post(collection)
                .then().statusCode(200)
                .body("metadata.projectId", equalTo("test project"))
                .extract();
        String id = created.path("metadata.accessId");
        String keyPath = collection + "/" + id;
        try {
            String link = created.path("metadata.selfLink");
            assertEquals(testBaseUri.resolve(keyPath).toString(), link);
            given().urlEncodingEnabled(false).get(link)
                    .then().statusCode(200)
                    .body("accessId", equalTo(id))
                    .body("projectId", equalTo("test project"));
        } finally {
            given().urlEncodingEnabled(false).contentType("application/json")
                    .body(Map.of("state", "INACTIVE")).put(keyPath).then().statusCode(200);
            given().urlEncodingEnabled(false).delete(keyPath).then().statusCode(204);
        }
    }

    @Test
    void listIncludesTheCreatedKey() {
        String accessId = createKey();
        given().when().get("/storage/v1/projects/" + PROJECT + "/hmacKeys")
                .then().statusCode(200)
                .body("kind", equalTo("storage#hmacKeysMetadata"))
                .body("items.accessId", hasItem(accessId));
    }

    @Test
    void getReturnsTheMetadataWithoutTheSecret() {
        String accessId = createKey();
        given().when().get("/storage/v1/projects/" + PROJECT + "/hmacKeys/" + accessId)
                .then().statusCode(200)
                .body("accessId", equalTo(accessId))
                .body("state", equalTo("ACTIVE"))
                .body("serviceAccountEmail", equalTo(EMAIL))
                .body("secret", org.hamcrest.Matchers.nullValue());
    }

    @Test
    void anActiveKeyCannotBeDeleted() {
        String accessId = createKey();
        given().when().delete("/storage/v1/projects/" + PROJECT + "/hmacKeys/" + accessId)
                .then().statusCode(400);
    }

    @Test
    void deactivateThenDelete() {
        String accessId = createKey();
        given().contentType("application/json").body(Map.of("state", "INACTIVE"))
                .when().put("/storage/v1/projects/" + PROJECT + "/hmacKeys/" + accessId)
                .then().statusCode(200)
                .body("state", equalTo("INACTIVE"));

        given().when().delete("/storage/v1/projects/" + PROJECT + "/hmacKeys/" + accessId)
                .then().statusCode(204);

        given().when().get("/storage/v1/projects/" + PROJECT + "/hmacKeys/" + accessId)
                .then().statusCode(404);
    }

    @Test
    void anInvalidStateIsRejected() {
        String accessId = createKey();
        given().contentType("application/json").body(Map.of("state", "BANANA"))
                .when().put("/storage/v1/projects/" + PROJECT + "/hmacKeys/" + accessId)
                .then().statusCode(400);
    }

    @Test
    void anUnknownKeyIs404() {
        given().when().get("/storage/v1/projects/" + PROJECT + "/hmacKeys/GOOG1ENOPE")
                .then().statusCode(404);
    }
}
