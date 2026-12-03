package io.floci.gcp.services.gcs;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;

@QuarkusTest
class GcsCorsRestIntegrationTest {

    private static final String BUCKET = "cors-repro";
    private static final String OBJECT = "hello.txt";
    private static final String ALLOWED_ORIGIN = "http://allowed.example";
    private static final String DISALLOWED_ORIGIN = "http://evil.example";
    private static final String UPLOAD_BUCKET = "cors-resumable";
    private static final String JSON_API_METHODS = "DELETE, GET, HEAD, PATCH, POST, PUT";

    private static boolean fixtureCreated;

    @BeforeEach
    void createBucketWithCors() {
        // The RestAssured port is only bound per-test by the Quarkus extension, so the
        // fixture has to be created from a @BeforeEach rather than a @BeforeAll.
        if (fixtureCreated) {
            return;
        }
        fixtureCreated = true;

        given()
                .contentType("application/json")
                .body("""
                        {
                          "name": "%s",
                          "cors": [
                            {
                              "origin": ["%s"],
                              "method": ["GET"],
                              "responseHeader": ["Content-Type"],
                              "maxAgeSeconds": 3600
                            }
                          ]
                        }
                        """.formatted(BUCKET, ALLOWED_ORIGIN))
                .when().post("/storage/v1/b?project=cors-test")
                .then().statusCode(200);

        given()
                .contentType("text/plain")
                .body("hello")
                .when().post("/upload/storage/v1/b/" + BUCKET + "/o?uploadType=media&name=" + OBJECT)
                .then().statusCode(200);

        given()
                .contentType("application/json")
                .body("""
                        {
                          "name": "%s",
                          "cors": [
                            {
                              "origin": ["%s"],
                              "method": ["PUT", "DELETE"],
                              "responseHeader": ["Content-Range", "Content-Type", "Range"],
                              "maxAgeSeconds": 3600
                            }
                          ]
                        }
                        """.formatted(UPLOAD_BUCKET, ALLOWED_ORIGIN))
                .when().post("/storage/v1/b?project=cors-test")
                .then().statusCode(200);
    }

    @Test
    void preflightFromAllowedOriginAdvertisesTheConfiguredMethodsAndHeaders() {
        given()
                .header("Origin", ALLOWED_ORIGIN)
                .header("Access-Control-Request-Method", "GET")
                .when().options("/" + BUCKET + "/" + OBJECT)
                .then()
                .statusCode(200)
                .header("Access-Control-Allow-Origin", equalTo(ALLOWED_ORIGIN))
                .header("Access-Control-Allow-Methods", equalTo("GET"))
                .header("Access-Control-Allow-Headers", equalTo("Content-Type"))
                .header("Access-Control-Max-Age", equalTo("3600"))
                .header("Vary", equalTo("Origin"));
    }

    @Test
    void preflightFromDisallowedOriginGetsNoCorsHeaders() {
        given()
                .header("Origin", DISALLOWED_ORIGIN)
                .header("Access-Control-Request-Method", "GET")
                .when().options("/" + BUCKET + "/" + OBJECT)
                .then()
                .statusCode(200)
                .header("Access-Control-Allow-Origin", nullValue())
                .header("Access-Control-Allow-Methods", nullValue());
    }

    @Test
    void preflightForDisallowedMethodGetsNoCorsHeaders() {
        given()
                .header("Origin", ALLOWED_ORIGIN)
                .header("Access-Control-Request-Method", "DELETE")
                .when().options("/" + BUCKET + "/" + OBJECT)
                .then()
                .statusCode(200)
                .header("Access-Control-Allow-Origin", nullValue())
                .header("Access-Control-Allow-Methods", nullValue());
    }

    @Test
    void pathStyleGetFromAllowedOriginCarriesCorsHeaders() {
        given()
                .header("Origin", ALLOWED_ORIGIN)
                .when().get("/" + BUCKET + "/" + OBJECT)
                .then()
                .statusCode(200)
                .header("Access-Control-Allow-Origin", equalTo(ALLOWED_ORIGIN))
                .header("Access-Control-Expose-Headers", equalTo("Content-Type"))
                .header("Vary", equalTo("Origin"));
    }

    @Test
    void pathStyleGetFromDisallowedOriginGetsNoCorsHeaders() {
        given()
                .header("Origin", DISALLOWED_ORIGIN)
                .when().get("/" + BUCKET + "/" + OBJECT)
                .then()
                .statusCode(200)
                .header("Access-Control-Allow-Origin", nullValue());
    }

    @Test
    void jsonApiGetFromAllowedOriginCarriesCorsHeaders() {
        given()
                .header("Origin", ALLOWED_ORIGIN)
                .when().get("/storage/v1/b/" + BUCKET + "/o/" + OBJECT + "?alt=media")
                .then()
                .statusCode(200)
                .header("Access-Control-Allow-Origin", equalTo(ALLOWED_ORIGIN))
                .header("Access-Control-Allow-Credentials", equalTo("true"))
                .header("Vary", equalTo("Origin"));
    }

    @Test
    void jsonApiGetFromAnOriginNoRuleListsStillCarriesCorsHeaders() {
        given()
                .header("Origin", DISALLOWED_ORIGIN)
                .when().get("/storage/v1/b/" + BUCKET + "/o/" + OBJECT + "?alt=media")
                .then()
                .statusCode(200)
                .header("Access-Control-Allow-Origin", equalTo(DISALLOWED_ORIGIN))
                .header("Access-Control-Allow-Credentials", equalTo("true"))
                .header("Access-Control-Expose-Headers", nullValue());
    }

    @Test
    void jsonApiRouteWithoutABucketCarriesCorsHeaders() {
        given()
                .header("Origin", DISALLOWED_ORIGIN)
                .when().get("/storage/v1/b?project=cors-test")
                .then()
                .statusCode(200)
                .header("Access-Control-Allow-Origin", equalTo(DISALLOWED_ORIGIN))
                .header("Access-Control-Allow-Credentials", equalTo("true"));
    }

    @Test
    void jsonApiErrorResponseCarriesCorsHeaders() {
        given()
                .header("Origin", DISALLOWED_ORIGIN)
                .when().get("/storage/v1/b/cors-no-such-bucket")
                .then()
                .statusCode(404)
                .header("Access-Control-Allow-Origin", equalTo(DISALLOWED_ORIGIN));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/storage/v1/b",
            "/storage/v1/b/" + BUCKET,
            "/storage/v1/b/" + BUCKET + "/o",
            "/storage/v1/b/" + BUCKET + "/o/" + OBJECT,
            "/storage/v1/b/cors-no-such-bucket/o/" + OBJECT,
            "/storage/v1/b/" + BUCKET + "/notificationConfigs",
            "/storage/v1/b/" + BUCKET + "/notificationConfigs/1",
            "/upload/storage/v1/b/" + BUCKET + "/o",
            "/download/storage/v1/b/" + BUCKET + "/o/" + OBJECT,
            "/batch/storage/v1",
            "/storage/v1/projects/cors-test/hmacKeys",
            "/storage/v1/projects/cors-test/hmacKeys/GOOG1EXAMPLE",
            "/storage/v1/projects/cors-test/serviceAccount"
    })
    void jsonApiPreflightGetsTheJsonApiDefaultsWhateverTheBucketRules(String path) {
        given()
                .header("Origin", DISALLOWED_ORIGIN)
                .header("Access-Control-Request-Method", "PUT")
                .header("Access-Control-Request-Headers", "content-range,content-type,x-goog-meta-a")
                .when().options(path)
                .then()
                .statusCode(200)
                .header("Access-Control-Allow-Origin", equalTo(DISALLOWED_ORIGIN))
                .header("Access-Control-Allow-Methods", equalTo(JSON_API_METHODS))
                .header("Access-Control-Allow-Headers", equalTo("content-range,content-type,x-goog-meta-a"))
                .header("Access-Control-Max-Age", equalTo("3600"))
                .header("Vary", equalTo("Origin"));
    }

    @Test
    void jsonApiPreflightWithoutRequestHeadersOmitsAllowHeaders() {
        given()
                .header("Origin", ALLOWED_ORIGIN)
                .header("Access-Control-Request-Method", "GET")
                .when().options("/storage/v1/b/" + BUCKET + "/o/" + OBJECT)
                .then()
                .statusCode(200)
                .header("Access-Control-Allow-Methods", equalTo(JSON_API_METHODS))
                .header("Access-Control-Allow-Headers", nullValue());
    }

    @Test
    void jsonApiPreflightWithoutRequestMethodIsRejectedWith404() {
        given()
                .header("Origin", ALLOWED_ORIGIN)
                .when().options("/storage/v1/b/" + BUCKET + "/o/" + OBJECT)
                .then()
                .statusCode(404)
                .header("Access-Control-Allow-Credentials", equalTo("true"))
                .header("Access-Control-Allow-Methods", nullValue());
    }

    @Test
    void bucketNamedLikeAnotherRouteDoesNotGovernThatRoute() {
        // A bucket may legally be named after the first path segment of an unrelated
        // endpoint (here the GCS JSON batch route). Its CORS configuration must not
        // leak onto that endpoint just because the names collide: the batch route is
        // JSON API, so it answers with the JSON API defaults, not the bucket's rule.
        given()
                .contentType("application/json")
                .body("""
                        {
                          "name": "batch",
                          "cors": [
                            {"origin": ["*"], "method": ["*"], "responseHeader": ["Content-Type"]}
                          ]
                        }
                        """)
                .when().post("/storage/v1/b?project=cors-test")
                .then().statusCode(200);

        given()
                .header("Origin", DISALLOWED_ORIGIN)
                .header("Access-Control-Request-Method", "POST")
                .when().options("/batch/storage/v1")
                .then()
                .statusCode(200)
                .header("Access-Control-Allow-Origin", equalTo(DISALLOWED_ORIGIN))
                .header("Access-Control-Allow-Methods", equalTo(JSON_API_METHODS))
                .header("Access-Control-Allow-Headers", nullValue())
                .header("Access-Control-Max-Age", equalTo("3600"));
    }

    @Test
    void jsonApiRequestToABucketWithoutCorsConfigStillCarriesCorsHeaders() {
        given()
                .contentType("application/json")
                .body("{\"name\": \"cors-unconfigured\"}")
                .when().post("/storage/v1/b?project=cors-test")
                .then().statusCode(200);

        given()
                .header("Origin", ALLOWED_ORIGIN)
                .when().get("/storage/v1/b/cors-unconfigured")
                .then()
                .statusCode(200)
                .header("Access-Control-Allow-Origin", equalTo(ALLOWED_ORIGIN));
    }

    @Test
    void pathStyleRequestToABucketWithoutCorsConfigGetsNoCorsHeaders() {
        given()
                .contentType("application/json")
                .body("{\"name\": \"cors-unconfigured-xml\"}")
                .when().post("/storage/v1/b?project=cors-test")
                .then().statusCode(200);
        given()
                .contentType("text/plain")
                .body("hello")
                .when().post("/upload/storage/v1/b/cors-unconfigured-xml/o?uploadType=media&name=" + OBJECT)
                .then().statusCode(200);

        given()
                .header("Origin", ALLOWED_ORIGIN)
                .when().get("/cors-unconfigured-xml/" + OBJECT)
                .then()
                .statusCode(200)
                .header("Access-Control-Allow-Origin", nullValue());
    }

    @Test
    void preflightOnResumableSessionUriGetsTheJsonApiDefaultsNotTheBucketRule() {
        given()
                .header("Origin", ALLOWED_ORIGIN)
                .header("Access-Control-Request-Method", "PUT")
                .header("Access-Control-Request-Headers", "content-range,content-type")
                .urlEncodingEnabled(false)
                .when().options(startResumableSession())
                .then()
                .statusCode(200)
                .header("Access-Control-Allow-Origin", equalTo(ALLOWED_ORIGIN))
                .header("Access-Control-Allow-Methods", equalTo(JSON_API_METHODS))
                .header("Access-Control-Allow-Headers", equalTo("content-range,content-type"))
                .header("Access-Control-Max-Age", equalTo("3600"))
                .header("Vary", equalTo("Origin"));
    }

    @Test
    void preflightOnResumableSessionUriFromAnOriginNoRuleListsGetsTheJsonApiDefaults() {
        given()
                .header("Origin", DISALLOWED_ORIGIN)
                .header("Access-Control-Request-Method", "PUT")
                .urlEncodingEnabled(false)
                .when().options(startResumableSession())
                .then()
                .statusCode(200)
                .header("Access-Control-Allow-Origin", equalTo(DISALLOWED_ORIGIN))
                .header("Access-Control-Allow-Methods", equalTo(JSON_API_METHODS));
    }

    private static String startResumableSession() {
        String location = given()
                .contentType("application/json")
                .body("{}")
                .when().post("/upload/storage/v1/b/" + UPLOAD_BUCKET + "/o?uploadType=resumable&name=upload.txt")
                .then().statusCode(200)
                .extract().header("Location");
        URI uri = URI.create(location);
        return uri.getRawPath() + "?" + uri.getRawQuery();
    }
}
