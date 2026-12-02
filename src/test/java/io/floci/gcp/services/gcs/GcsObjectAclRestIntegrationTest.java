package io.floci.gcp.services.gcs;

import io.floci.gcp.core.common.ProjectNumbers;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;

/**
 * Object ACLs per generation, seeded from the bucket's default object ACL, and objects.restore
 * with and without {@code copySourceAcl}.
 */
@QuarkusTest
class GcsObjectAclRestIntegrationTest {

    private static final String NUMBER = ProjectNumbers.of("test-project");

    @Test
    void aNewBucketsDefaultObjectAclIsProjectPrivateAndANewObjectInheritsIt() {
        // "The initial value for the default object ACL of every bucket is projectPrivate"
        // (https://cloud.google.com/storage/docs/access-control/lists#default).
        String bucket = createBucket("acl-default-", Map.of());

        given().when().get("/storage/v1/b/" + bucket + "/defaultObjectAcl")
                .then().statusCode(200)
                .body("items.entity", containsInAnyOrder("project-owners-" + NUMBER,
                        "project-editors-" + NUMBER, "project-viewers-" + NUMBER))
                .body("items.find { it.entity == 'project-viewers-" + NUMBER + "' }.role", equalTo("READER"))
                .body("items.find { it.entity == 'project-owners-" + NUMBER + "' }.projectTeam.team",
                        equalTo("owners"));

        String generation = upload(bucket, "obj.txt");

        given().when().get("/storage/v1/b/" + bucket + "/o/obj.txt/acl")
                .then().statusCode(200)
                .body("items.entity", containsInAnyOrder("project-owners-" + NUMBER,
                        "project-editors-" + NUMBER, "project-viewers-" + NUMBER))
                .body("items.generation", hasItem(generation));
    }

    @Test
    void theGenerationParameterAddressesANoncurrentVersionsOwnAcl() {
        String bucket = createBucket("acl-versions-", Map.of("versioning", Map.of("enabled", true)));
        String first = upload(bucket, "obj.txt");
        upload(bucket, "obj.txt");

        given().contentType("application/json")
                .queryParam("generation", first)
                .body(Map.of("entity", "allUsers", "role", "READER"))
                .when().post("/storage/v1/b/" + bucket + "/o/obj.txt/acl")
                .then().statusCode(200)
                .body("generation", equalTo(first));

        given().queryParam("generation", first)
                .when().get("/storage/v1/b/" + bucket + "/o/obj.txt/acl/allUsers")
                .then().statusCode(200)
                .body("role", equalTo("READER"));
        given().when().get("/storage/v1/b/" + bucket + "/o/obj.txt/acl")
                .then().statusCode(200)
                .body("items.entity", not(hasItem("allUsers")));
        given().queryParam("generation", "1")
                .when().get("/storage/v1/b/" + bucket + "/o/obj.txt/acl")
                .then().statusCode(404);
    }

    @Test
    void restoreInheritsTheDefaultObjectAclUnlessCopySourceAclIsTrue() {
        // "If true, copies the soft-deleted object's ACL and applies it to the restored object. If
        // false or not specified, the restored object inherits the bucket's default object ACL"
        // (https://cloud.google.com/storage/docs/json_api/v1/objects/restore).
        String bucket = createBucket("acl-restore-", Map.of());
        String generation = upload(bucket, "obj.txt");
        given().contentType("application/json")
                .body(Map.of("entity", "allUsers", "role", "READER"))
                .when().post("/storage/v1/b/" + bucket + "/o/obj.txt/acl")
                .then().statusCode(200);

        given().when().delete("/storage/v1/b/" + bucket + "/o/obj.txt").then().statusCode(204);
        given().queryParam("generation", generation)
                .when().post("/storage/v1/b/" + bucket + "/o/obj.txt/restore")
                .then().statusCode(200);
        given().when().get("/storage/v1/b/" + bucket + "/o/obj.txt/acl")
                .then().statusCode(200)
                .body("items.entity", not(hasItem("allUsers")));

        given().when().delete("/storage/v1/b/" + bucket + "/o/obj.txt").then().statusCode(204);
        given().queryParam("generation", generation)
                .queryParam("copySourceAcl", true)
                .when().post("/storage/v1/b/" + bucket + "/o/obj.txt/restore")
                .then().statusCode(200);
        given().when().get("/storage/v1/b/" + bucket + "/o/obj.txt/acl/allUsers")
                .then().statusCode(200)
                .body("role", equalTo("READER"));
    }

    @Test
    void copySourceAclIsIgnoredOnAUniformBucket() {
        // copySourceAcl is "Applicable only for buckets that don't have uniform bucket-level access
        // enabled", and restore needs storage.objects.setIamPolicy only "if copySourceAcl is true and
        // the relevant bucket has uniform bucket-level access disabled".
        String bucket = createBucket("acl-restore-ubla-",
                Map.of("iamConfiguration", Map.of("uniformBucketLevelAccess", Map.of("enabled", true))));
        String generation = upload(bucket, "obj.txt");
        given().when().delete("/storage/v1/b/" + bucket + "/o/obj.txt").then().statusCode(204);

        given().queryParam("generation", generation)
                .queryParam("copySourceAcl", true)
                .when().post("/storage/v1/b/" + bucket + "/o/obj.txt/restore")
                .then().statusCode(200)
                .body("name", equalTo("obj.txt"));
    }

    private static String createBucket(String prefix, Map<String, Object> settings) {
        String bucket = prefix + UUID.randomUUID().toString().substring(0, 8);
        Map<String, Object> body = new HashMap<>(settings);
        body.put("name", bucket);
        given().contentType("application/json")
                .body(body)
                .when().post("/storage/v1/b?project=test-project")
                .then().statusCode(200);
        return bucket;
    }

    private static String upload(String bucket, String name) {
        return given().contentType("text/plain")
                .body("data")
                .when().post("/upload/storage/v1/b/" + bucket + "/o?uploadType=media&name=" + name)
                .then().statusCode(200)
                .extract().path("generation");
    }
}
