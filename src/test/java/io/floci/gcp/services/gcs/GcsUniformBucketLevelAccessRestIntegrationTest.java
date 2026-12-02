package io.floci.gcp.services.gcs;

import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class GcsUniformBucketLevelAccessRestIntegrationTest {

    @Inject GcsService gcsService;

    @Test
    void uniformBucketLevelAccessRoundTripsThroughJsonCreateAndPatch() {
        String bucket = "ubla-" + UUID.randomUUID().toString().substring(0, 8);

        given()
                .contentType("application/json")
                .body(Map.of(
                        "name", bucket,
                        "iamConfiguration", Map.of(
                                "uniformBucketLevelAccess", Map.of("enabled", true,
                                        "lockedTime", "2100-01-01T00:00:00Z"),
                                "publicAccessPrevention", "enforced")))
                .when().post("/storage/v1/b?project=test-project")
                .then().statusCode(200)
                .body("iamConfiguration.uniformBucketLevelAccess.enabled", equalTo(true))
                .body("iamConfiguration.bucketPolicyOnly.enabled", equalTo(true));

        assertTrue(GcsGrpcMapper.toProto(gcsService.getBucket(bucket)).getIamConfig()
                .getUniformBucketLevelAccess().getEnabled());
        assertTrue(GcsGrpcMapper.toProto(gcsService.getBucket(bucket)).getIamConfig()
                .getUniformBucketLevelAccess().hasLockTime());
        assertNotEquals("2100-01-01T00:00:00Z",
                ((Map<?, ?>) gcsService.getBucket(bucket).getIamConfiguration()
                        .get("uniformBucketLevelAccess")).get("lockedTime"));
        assertEquals("enforced", GcsGrpcMapper.toProto(gcsService.getBucket(bucket)).getIamConfig()
                .getPublicAccessPrevention());

        given()
                .contentType("application/json")
                .body(Map.of("iamConfiguration", Map.of("uniformBucketLevelAccess", Map.of("enabled", false))))
                .when().patch("/storage/v1/b/" + bucket)
                .then().statusCode(200)
                .body("iamConfiguration.uniformBucketLevelAccess.enabled", equalTo(false))
                .body("iamConfiguration.bucketPolicyOnly.enabled", equalTo(false))
                .body("iamConfiguration.publicAccessPrevention", equalTo("enforced"));

        assertFalse(GcsGrpcMapper.toProto(gcsService.getBucket(bucket)).getIamConfig()
                .getUniformBucketLevelAccess().getEnabled());
        assertEquals("enforced", GcsGrpcMapper.toProto(gcsService.getBucket(bucket)).getIamConfig()
                .getPublicAccessPrevention());

        given()
                .when().get("/storage/v1/b/" + bucket)
                .then().statusCode(200)
                .body("iamConfiguration.uniformBucketLevelAccess.enabled", equalTo(false))
                .body("iamConfiguration.bucketPolicyOnly.enabled", equalTo(false))
                .body("iamConfiguration.publicAccessPrevention", equalTo("enforced"));
    }

    @Test
    void legacyBucketPolicyOnlyInputPopulatesBothRestFields() {
        String bucket = "bucket-policy-only-" + UUID.randomUUID().toString().substring(0, 8);

        given()
                .contentType("application/json")
                .body(Map.of(
                        "name", bucket,
                        "iamConfiguration", Map.of(
                                "bucketPolicyOnly", Map.of("enabled", true))))
                .when().post("/storage/v1/b?project=test-project")
                .then().statusCode(200)
                .body("iamConfiguration.uniformBucketLevelAccess.enabled", equalTo(true))
                .body("iamConfiguration.bucketPolicyOnly.enabled", equalTo(true));

        given()
                .contentType("application/json")
                .body(Map.of(
                        "iamConfiguration", Map.of(
                                "bucketPolicyOnly", Map.of("enabled", false))))
                .when().patch("/storage/v1/b/" + bucket)
                .then().statusCode(200)
                .body("iamConfiguration.uniformBucketLevelAccess.enabled", equalTo(false))
                .body("iamConfiguration.bucketPolicyOnly.enabled", equalTo(false));
    }

    @Test
    void invalidPublicAccessPreventionIsRejectedOnCreateAndPatch() {
        String bucket = "pap-" + UUID.randomUUID().toString().substring(0, 8);

        given()
                .contentType("application/json")
                .body(Map.of(
                        "name", bucket,
                        "iamConfiguration", Map.of("publicAccessPrevention", "invalid")))
                .when().post("/storage/v1/b?project=test-project")
                .then().statusCode(400);

        given()
                .contentType("application/json")
                .body(Map.of("name", bucket))
                .when().post("/storage/v1/b?project=test-project")
                .then().statusCode(200);

        given()
                .contentType("application/json")
                .body(Map.of("iamConfiguration", Map.of("publicAccessPrevention", "invalid")))
                .when().patch("/storage/v1/b/" + bucket)
                .then().statusCode(400);
    }

    @Test
    void absentIamConfigurationRemainsAbsent() {
        String bucket = "ubla-absent-" + UUID.randomUUID().toString().substring(0, 8);

        given()
                .contentType("application/json")
                .body(Map.of("name", bucket))
                .when().post("/storage/v1/b?project=test-project")
                .then().statusCode(200)
                .body("iamConfiguration", nullValue());
    }

    @Test
    void objectUpdateAndPatchRefuseAclsOnAUniformBucketAndLeaveTheObjectAsItWas() {
        // objects.update: "Requests to such objects fail with a 400 Bad Request response if the request
        // contains a non-empty" acl[], and the same for predefinedAcl.
        String bucket = createBucketWithObject("ubla-acl-", true);
        String path = "/storage/v1/b/" + bucket + "/o/obj.txt";
        List<Map<String, String>> acl = List.of(Map.of("entity", "allUsers", "role", "READER"));

        for (String method : List.of("PUT", "PATCH")) {
            given()
                    .contentType("application/json")
                    .body(Map.of("contentType", "text/csv", "acl", acl))
                    .when().request(method, path)
                    .then().statusCode(400)
                    .body("error.errors[0].reason", equalTo("badRequest"));
            given()
                    .contentType("application/json")
                    .queryParam("predefinedAcl", "publicRead")
                    .body(Map.of("contentType", "text/csv"))
                    .when().request(method, path)
                    .then().statusCode(400)
                    .body("error.errors[0].reason", equalTo("badRequest"));
        }
        given()
                .contentType("application/json")
                .header("X-HTTP-Method-Override", "PATCH")
                .body(Map.of("contentType", "text/csv", "acl", acl))
                .when().post(path)
                .then().statusCode(400)
                .body("error.errors[0].reason", equalTo("badRequest"));
        given()
                .when().get(path)
                .then().statusCode(200)
                .body("metageneration", equalTo("1"))
                .body("contentType", startsWith("text/plain"));

        given()
                .contentType("application/json")
                .body(Map.of("contentType", "text/csv", "acl", List.of()))
                .when().patch(path)
                .then().statusCode(200)
                .body("contentType", equalTo("text/csv"));
    }

    @Test
    void aclMethodsAreRefusedOnAUniformBucket() {
        // "Requests to set, read, or modify bucket and object ACLs fail with 400 Bad Request errors",
        // covering the BucketAccessControls, DefaultObjectAccessControls and ObjectAccessControls methods.
        String bucket = createBucketWithObject("ubla-acl-methods-", true);
        Map<String, String> entry = Map.of("entity", "allUsers", "role", "READER");
        for (String collection : List.of("/o/obj.txt/acl", "/acl", "/defaultObjectAcl")) {
            String path = "/storage/v1/b/" + bucket + collection;
            given()
                    .when().get(path)
                    .then().statusCode(400)
                    .body("error.errors[0].reason", equalTo("badRequest"));
            given()
                    .contentType("application/json")
                    .body(entry)
                    .when().post(path)
                    .then().statusCode(400)
                    .body("error.errors[0].reason", equalTo("badRequest"));
            given()
                    .when().get(path + "/allUsers")
                    .then().statusCode(400)
                    .body("error.errors[0].reason", equalTo("badRequest"));
            given()
                    .when().delete(path + "/allUsers")
                    .then().statusCode(400)
                    .body("error.errors[0].reason", equalTo("badRequest"));
        }
    }

    @Test
    void aclsStillWorkOnABucketWithoutUniformAccess() {
        String bucket = createBucketWithObject("ubla-off-acl-", false);
        Map<String, String> entry = Map.of("entity", "allUsers", "role", "READER");
        for (String collection : List.of("/o/obj.txt/acl", "/acl", "/defaultObjectAcl")) {
            String path = "/storage/v1/b/" + bucket + collection;
            given()
                    .contentType("application/json")
                    .body(entry)
                    .when().post(path)
                    .then().statusCode(200)
                    .body("entity", equalTo("allUsers"));
            given()
                    .when().get(path)
                    .then().statusCode(200);
        }
        given()
                .contentType("application/json")
                .queryParam("predefinedAcl", "publicRead")
                .body(Map.of("contentType", "text/csv",
                        "acl", List.of(entry)))
                .when().patch("/storage/v1/b/" + bucket + "/o/obj.txt")
                .then().statusCode(200)
                .body("contentType", equalTo("text/csv"));
    }

    private static String createBucketWithObject(String prefix, boolean uniformAccess) {
        String bucket = prefix + UUID.randomUUID().toString().substring(0, 8);
        given()
                .contentType("application/json")
                .body(Map.of("name", bucket, "iamConfiguration",
                        Map.of("uniformBucketLevelAccess", Map.of("enabled", uniformAccess))))
                .when().post("/storage/v1/b?project=test-project")
                .then().statusCode(200);
        given()
                .contentType("text/plain")
                .body("data")
                .when().post("/upload/storage/v1/b/" + bucket + "/o?uploadType=media&name=obj.txt")
                .then().statusCode(200);
        return bucket;
    }
}
