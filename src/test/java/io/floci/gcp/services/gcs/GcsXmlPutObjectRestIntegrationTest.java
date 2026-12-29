package io.floci.gcp.services.gcs;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.emptyString;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;

/**
 * XML API PUT Object answers the way GCS does (probed live on 2026-10-28): no body, the entity
 * tag in quotes, and the generation and hash headers. S3-compatible clients such as DuckDB
 * httpfs read the ETag header to confirm the upload and fail without it.
 */
@QuarkusTest
class GcsXmlPutObjectRestIntegrationTest {

    private String bucket;

    @BeforeEach
    void createBucket() {
        bucket = "xml-put-" + System.nanoTime();
        given().contentType("application/json").queryParam("project", "test-project")
                .body(Map.of("name", bucket)).post("/storage/v1/b").then().statusCode(200);
    }

    @Test
    void putObjectAnswersWithGcsHeadersAndNoBody() {
        Response response = given()
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=any/20261027//s3/aws4_request, "
                        + "SignedHeaders=content-type;host;x-amz-content-sha256;x-amz-date, Signature=0")
                .header("x-amz-content-sha256", "UNSIGNED-PAYLOAD")
                .header("x-amz-date", "20261027T000000Z")
                .contentType("application/octet-stream")
                .body("hello world\n".getBytes(StandardCharsets.UTF_8))
                .when().put("/{bucket}/plain.txt", bucket);

        response.then().statusCode(200)
                .header("Content-Type", equalTo("text/html; charset=UTF-8"))
                .header("ETag", equalTo("\"6f5902ac237024bdd0c176cb93063dc4\""))
                .header("x-goog-metageneration", equalTo("1"))
                .header("x-goog-hash", equalTo("crc32c=8P9ykg==,md5=b1kCrCNwJL3QwXbLkwY9xA=="))
                .header("x-goog-stored-content-length", equalTo("12"))
                .header("x-goog-stored-content-encoding", equalTo("identity"))
                .header("x-goog-storage-class", nullValue())
                .body(emptyString());

        given().when().get("/storage/v1/b/{bucket}/o/plain.txt", bucket)
                .then().statusCode(200)
                .body("generation", equalTo(response.header("x-goog-generation")))
                .body("size", equalTo("12"));
        given().when().get("/{bucket}/plain.txt", bucket)
                .then().statusCode(200)
                .body(equalTo("hello world\n"));
    }

    @Test
    void emptyObjectReportsTheEmptyHashes() {
        given()
                .contentType("application/octet-stream")
                .when().put("/{bucket}/empty.bin", bucket)
                .then().statusCode(200)
                .header("ETag", equalTo("\"d41d8cd98f00b204e9800998ecf8427e\""))
                .header("x-goog-hash", equalTo("crc32c=AAAAAA==,md5=1B2M2Y8AsgTpgAmY7PhCfg=="))
                .header("x-goog-stored-content-length", equalTo("0"))
                .body(emptyString());
    }

    @Test
    void bucketNamedLikeServiceUsageVersionStaysReachable() {
        String versionBucket = "v1beta1";
        given().contentType("application/json").queryParam("project", "test-project")
                .body(Map.of("name", versionBucket)).post("/storage/v1/b").then().statusCode(200);
        try {
            given().contentType("text/plain").body("beta\n".getBytes(StandardCharsets.UTF_8))
                    .when().put("/{bucket}/obj.txt", versionBucket)
                    .then().statusCode(200);
            given().when().get("/{bucket}/obj.txt", versionBucket)
                    .then().statusCode(200)
                    .body(equalTo("beta\n"));
        } finally {
            given().delete("/storage/v1/b/{bucket}/o/obj.txt", versionBucket);
            given().delete("/storage/v1/b/{bucket}", versionBucket);
        }
    }

    @Test
    void putObjectEnforcesIfGenerationMatchPrecondition() {
        String generation = given()
                .header("x-goog-if-generation-match", "0")
                .contentType("text/plain")
                .body("first")
                .when().put("/{bucket}/cond.txt", bucket)
                .then().statusCode(200)
                .extract().header("x-goog-generation");

        given()
                .header("x-goog-if-generation-match", "0")
                .contentType("text/plain")
                .body("second")
                .when().put("/{bucket}/cond.txt", bucket)
                .then().statusCode(412)
                .header("Content-Type", containsString("application/xml"))
                .body(containsString("<Code>PreconditionFailed</Code>"));

        given().when().get("/{bucket}/cond.txt", bucket)
                .then().statusCode(200)
                .header("x-goog-generation", equalTo(generation))
                .body(equalTo("first"));

        given()
                .header("x-goog-if-generation-match", generation)
                .contentType("text/plain")
                .body("second")
                .when().put("/{bucket}/cond.txt", bucket)
                .then().statusCode(200)
                .header("x-goog-generation", not(equalTo(generation)));

        given().when().get("/{bucket}/cond.txt", bucket)
                .then().statusCode(200)
                .body(equalTo("second"));
    }

    @Test
    void putObjectEnforcesCombinedGenerationAndMetagenerationPreconditions() {
        Response created = given()
                .contentType("text/plain")
                .body("v1")
                .when().put("/{bucket}/meta.txt", bucket)
                .then().statusCode(200)
                .extract().response();
        String generation = created.header("x-goog-generation");
        String metageneration = created.header("x-goog-metageneration");

        given()
                .header("x-goog-if-generation-match", generation)
                .header("x-goog-if-metageneration-match", "999")
                .contentType("text/plain")
                .body("blocked")
                .when().put("/{bucket}/meta.txt", bucket)
                .then().statusCode(412)
                .header("Content-Type", containsString("application/xml"))
                .body(containsString("<Code>PreconditionFailed</Code>"));

        given().when().get("/{bucket}/meta.txt", bucket)
                .then().statusCode(200)
                .header("x-goog-generation", equalTo(generation))
                .body(equalTo("v1"));

        given()
                .header("x-goog-if-generation-match", generation)
                .header("x-goog-if-metageneration-match", metageneration)
                .contentType("text/plain")
                .body("v2")
                .when().put("/{bucket}/meta.txt", bucket)
                .then().statusCode(200);

        given().when().get("/{bucket}/meta.txt", bucket)
                .then().statusCode(200)
                .body(equalTo("v2"));
    }

    @Test
    void putObjectRejectsMalformedPreconditionHeaders() {
        for (String bad : new String[] {"abc", "-1", "+0", ""}) {
            given()
                    .header("x-goog-if-generation-match", bad)
                    .contentType("text/plain")
                    .body("x")
                    .when().put("/{bucket}/bad.txt", bucket)
                    .then().statusCode(400)
                    .header("Content-Type", containsString("application/xml"))
                    .body(containsString("<Code>InvalidArgument</Code>"));
        }

        given()
                .header("x-goog-if-generation-match", "0", "1")
                .contentType("text/plain")
                .body("x")
                .when().put("/{bucket}/bad.txt", bucket)
                .then().statusCode(400)
                .header("Content-Type", containsString("application/xml"))
                .body(containsString("<Code>InvalidArgument</Code>"));

        given()
                .header("x-goog-if-metageneration-match", "abc")
                .contentType("text/plain")
                .body("x")
                .when().put("/{bucket}/bad.txt", bucket)
                .then().statusCode(400)
                .header("Content-Type", containsString("application/xml"))
                .body(containsString("<Code>InvalidArgument</Code>"));
    }
}
