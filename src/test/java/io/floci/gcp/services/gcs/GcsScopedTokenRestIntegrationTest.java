package io.floci.gcp.services.gcs;

import io.floci.gcp.services.credentials.CredentialAccessBoundaryCondition;
import io.floci.gcp.services.credentials.CredentialAccessBoundaryRule;
import io.floci.gcp.services.credentials.CredentialTokenService;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.startsWith;

@QuarkusTest
class GcsScopedTokenRestIntegrationTest {

	private static final String READER = "inRole:roles/storage.legacyObjectReader";
	private static final String VIEWER = "inRole:roles/storage.objectViewer";
	private static final String WRITER = "inRole:roles/storage.legacyBucketWriter";
	private static final String USER = "inRole:roles/storage.objectUser";

	@Inject
	CredentialTokenService tokenService;

	private String bucket;

	@BeforeEach
	void setUp() {
		tokenService.clear();
		bucket = "scoped-" + System.nanoTime();
		createBucket(bucket);
	}

	@Test
	void missingAndUnmanagedBearerTokensPreserveExistingBypassBehavior() {
		upload(null, "bypass/missing.txt", "missing").statusCode(200);
		upload("Bearer static-token", "bypass/static.txt", "static").statusCode(200);
		upload("Bearer floci-gcp-oauth-token", "bypass/oauth.txt", "oauth").statusCode(200);

		given()
				.header("Authorization", "Bearer static-token")
				.when().get("/storage/v1/b/{bucket}/o/{object}?alt=media", bucket, "bypass/static.txt")
				.then()
					.statusCode(200)
					.body(equalTo("static"));
	}

	@Test
	void storedImpersonatedBearerTokenPreservesExistingBypassBehavior() {
		String authorization = bearer(tokenService.mintImpersonatedToken(
				"test@test-project.iam.gserviceaccount.com", java.time.Instant.now().plusSeconds(1200))
				.getTokenValue());

		upload(authorization, "impersonated/outside.txt", "impersonated").statusCode(200);

		given()
				.header("Authorization", authorization)
				.when().get("/storage/v1/b/{bucket}/o/{object}?alt=media", bucket, "impersonated/outside.txt")
				.then()
				.statusCode(200)
				.body(equalTo("impersonated"));
	}

	@Test
	void unknownFlociTokenIsUnauthenticated() {
		given()
				.header("Authorization", "Bearer floci-gcp-downscoped-missing")
				.when().get("/storage/v1/b/{bucket}/o/{object}?alt=media", bucket, "allowed/file.txt")
				.then()
				.statusCode(401)
				.body("error.status", equalTo("UNAUTHENTICATED"));
	}

	@Test
	void downscopedTokenAllowsOnlyMatchingPrefixOperations() {
		String authorization = bearer(mint("allowed/", READER, VIEWER, WRITER));

		upload(authorization, "allowed/file.txt", "allowed").statusCode(200);

		given()
				.header("Authorization", authorization)
				.when().get("/storage/v1/b/{bucket}/o/{object}?alt=media", bucket, "allowed/file.txt")
				.then()
				.statusCode(200)
				.body(equalTo("allowed"));

		given()
				.header("Authorization", authorization)
				.queryParam("prefix", "allowed/")
				.when().get("/storage/v1/b/{bucket}/o", bucket)
				.then()
				.statusCode(200)
				.body("items[0].name", equalTo("allowed/file.txt"));

		given()
				.header("Authorization", authorization)
				.when().delete("/storage/v1/b/{bucket}/o/{object}", bucket, "allowed/file.txt")
				.then()
				.statusCode(204);
	}

	@Test
	void siblingPrefixAndNoPrefixListAreForbidden() {
		upload(null, "allowed_sibling/file.txt", "sibling").statusCode(200);
		String authorization = bearer(mint("allowed/", READER, VIEWER, WRITER));

		given()
				.header("Authorization", authorization)
				.when().get("/storage/v1/b/{bucket}/o/{object}?alt=media", bucket, "allowed_sibling/file.txt")
				.then()
				.statusCode(403)
				.body("error.status", equalTo("PERMISSION_DENIED"));

		upload(authorization, "allowed_sibling/write.txt", "denied")
				.statusCode(403)
				.body("error.status", equalTo("PERMISSION_DENIED"));

		given()
				.header("Authorization", authorization)
				.queryParam("prefix", "allowed_sibling/")
				.when().get("/storage/v1/b/{bucket}/o", bucket)
				.then()
				.statusCode(403);

		given()
				.header("Authorization", authorization)
				.queryParam("prefix", "allowed")
				.when().get("/storage/v1/b/{bucket}/o", bucket)
				.then()
				.statusCode(403);

		given()
				.header("Authorization", authorization)
				.when().get("/storage/v1/b/{bucket}/o", bucket)
				.then()
				.statusCode(403);
	}

	@Test
	void wholeBucketRuleAllowsUnprefixedList() {
		upload(null, "first.txt", "first").statusCode(200);
		upload(null, "nested/second.txt", "second").statusCode(200);
		String authorization = bearer(mint("", VIEWER));

		given()
				.header("Authorization", authorization)
				.when().get("/storage/v1/b/{bucket}/o", bucket)
				.then()
				.statusCode(200)
				.body("items.name", org.hamcrest.Matchers.hasItems("first.txt", "nested/second.txt"));
	}

	@Test
	void resourceNameConditionsGrantObjectAccessButNotListing() {
		String objects = "resource.name.startsWith('projects/_/buckets/" + bucket + "/objects/t/')";
		String authorization = bearer(exchange(boundary(
				boundaryRule(READER, objects),
				boundaryRule(WRITER, objects))));

		upload(authorization, "t/data/file.txt", "data").statusCode(200);
		given()
				.header("Authorization", authorization)
				.when().get("/storage/v1/b/{bucket}/o/{object}?alt=media", bucket, "t/data/file.txt")
				.then()
				.statusCode(200)
				.body(equalTo("data"));

		given()
				.header("Authorization", authorization)
				.queryParam("prefix", "t/data/")
				.when().get("/storage/v1/b/{bucket}/o", bucket)
				.then()
				.statusCode(403)
				.body("error.status", equalTo("PERMISSION_DENIED"));
	}

	@Test
	void listPrefixConditionGrantsListingButNotObjectReads() {
		upload(null, "t/data/file.txt", "data").statusCode(200);
		String authorization = bearer(exchange(boundary(boundaryRule(VIEWER,
				"api.getAttribute('storage.googleapis.com/objectListPrefix', '').startsWith('t/')"))));

		given()
				.header("Authorization", authorization)
				.queryParam("prefix", "t/data/")
				.when().get("/storage/v1/b/{bucket}/o", bucket)
				.then()
				.statusCode(200)
				.body("items[0].name", equalTo("t/data/file.txt"));

		given()
				.header("Authorization", authorization)
				.when().get("/storage/v1/b/{bucket}/o/{object}?alt=media", bucket, "t/data/file.txt")
				.then()
				.statusCode(403)
				.body("error.status", equalTo("PERMISSION_DENIED"));
	}

	@Test
	void conditionAlternativesMayUseDifferentPrefixes() {
		upload(null, "a/file.txt", "a").statusCode(200);
		upload(null, "b/file.txt", "b").statusCode(200);
		upload(null, "c/file.txt", "c").statusCode(200);
		String objects = "projects/_/buckets/" + bucket + "/objects/";
		String authorization = bearer(exchange(boundary(boundaryRule(READER,
				"resource.name.startsWith('" + objects + "a/') || resource.name.startsWith('" + objects + "b/')"))));

		for (String allowed : List.of("a/file.txt", "b/file.txt")) {
			given()
					.header("Authorization", authorization)
					.when().get("/storage/v1/b/{bucket}/o/{object}?alt=media", bucket, allowed)
					.then()
					.statusCode(200);
		}
		given()
				.header("Authorization", authorization)
				.when().get("/storage/v1/b/{bucket}/o/{object}?alt=media", bucket, "c/file.txt")
				.then()
				.statusCode(403);
	}

	@Test
	void folderBoundaryWithObjectUserGrantsObjectsAndListingUnderTheFolder() {
		upload(null, "other/file.txt", "other").statusCode(200);
		String bucketName = "projects/_/buckets/" + bucket;
		String authorization = bearer(exchange(boundary(boundaryRule(USER,
				"resource.name.startsWith('" + bucketName + "/objects/folder/')"
						+ " || resource.name.startsWith('" + bucketName + "/folders/folder/')"
						+ " || api.getAttribute('storage.googleapis.com/objectListPrefix', '').startsWith('folder/')"))));

		upload(authorization, "folder/file.txt", "data").statusCode(200);
		given()
				.header("Authorization", authorization)
				.when().get("/storage/v1/b/{bucket}/o/{object}?alt=media", bucket, "folder/file.txt")
				.then()
				.statusCode(200)
				.body(equalTo("data"));
		given()
				.header("Authorization", authorization)
				.queryParam("prefix", "folder/")
				.when().get("/storage/v1/b/{bucket}/o", bucket)
				.then()
				.statusCode(200)
				.body("items.name", equalTo(List.of("folder/file.txt")));
		given()
				.header("Authorization", authorization)
				.when().delete("/storage/v1/b/{bucket}/o/{object}", bucket, "folder/file.txt")
				.then()
				.statusCode(204);

		given()
				.header("Authorization", authorization)
				.when().get("/storage/v1/b/{bucket}/o/{object}?alt=media", bucket, "other/file.txt")
				.then()
				.statusCode(403);
		given()
				.header("Authorization", authorization)
				.when().get("/storage/v1/b/{bucket}/o", bucket)
				.then()
				.statusCode(403);
	}

	@Test
	void restoreWithCopySourceAclRejectsDownscopedTokens() {
		bucket = "scoped-restore-" + System.nanoTime();
		given()
				.contentType("application/json")
				.queryParam("project", "test-project")
				.body(Map.of("name", bucket, "softDeletePolicy", Map.of("retentionDurationSeconds", "604800")))
				.when().post("/storage/v1/b")
				.then()
				.statusCode(200);
		String generation = upload(null, "folder/file.txt", "data").statusCode(200).extract().path("generation");
		given().when().delete("/storage/v1/b/{bucket}/o/{object}", bucket, "folder/file.txt").then().statusCode(204);
		String authorization = bearer(mint("folder/", USER));

		given()
				.header("Authorization", authorization)
				.queryParam("generation", generation)
				.queryParam("copySourceAcl", true)
				.when().post("/storage/v1/b/{bucket}/o/{object}/restore", bucket, "folder/file.txt")
				.then()
				.statusCode(403)
				.body("error.status", equalTo("PERMISSION_DENIED"));
		given()
				.header("Authorization", authorization)
				.queryParam("generation", generation)
				.when().post("/storage/v1/b/{bucket}/o/{object}/restore", bucket, "folder/file.txt")
				.then()
				.statusCode(200);
	}

	@Test
	void composeCopyAndRewriteRequireSourceReadAndDestinationWrite() {
		upload(null, "allowed/source.txt", "source").statusCode(200);
		upload(null, "allowed_sibling/source.txt", "source").statusCode(200);
		String authorization = bearer(mint("allowed/", READER, VIEWER, WRITER));

		given()
				.header("Authorization", authorization)
				.contentType("application/json")
				.body(Map.of("sourceObjects", List.of(Map.of("name", "allowed_sibling/source.txt"))))
				.when().post("/storage/v1/b/{bucket}/o/{object}/compose", bucket, "allowed/composed.txt")
				.then()
				.statusCode(403);

			given()
					.header("Authorization", authorization)
					.when().post("/storage/v1/b/{bucket}/o/{source}/copyTo/b/{destBucket}/o/{dest}",
							bucket, "allowed/source.txt", bucket, "allowed_sibling/copied.txt")
				.then()
				.statusCode(403);

			given()
					.header("Authorization", authorization)
					.when().post("/storage/v1/b/{bucket}/o/{source}/rewriteTo/b/{destBucket}/o/{dest}",
							bucket, "allowed_sibling/source.txt", bucket, "allowed/rewritten.txt")
				.then()
				.statusCode(403);
	}

	@Test
	void moveRequiresSourceReadAndDeleteAndDestinationWrite() {
		upload(null, "allowed/move-source.txt", "source").statusCode(200);
		String missingSourceDelete = bearer(mint(
				objectRule("allowed/move-source.txt", READER),
				objectRule("allowed/move-destination.txt", WRITER)));

		given()
				.header("Authorization", missingSourceDelete)
				.when().post("/storage/v1/b/{bucket}/o/{source}/moveTo/o/{destination}",
						bucket, "allowed/move-source.txt", "allowed/move-destination.txt")
				.then()
				.statusCode(403);

		String authorization = bearer(mint(
				objectRule("allowed/move-source.txt", READER, WRITER),
				objectRule("allowed/move-destination.txt", WRITER)));
		given()
				.header("Authorization", authorization)
				.when().post("/storage/v1/b/{bucket}/o/{source}/moveTo/o/{destination}",
						bucket, "allowed/move-source.txt", "allowed/move-destination.txt")
				.then()
				.statusCode(200);
	}

	@Test
	void resumableUploadSessionUriAuthorizesHeaderlessCompletion() {
		String location = given()
				.contentType("application/json")
				.queryParam("uploadType", "resumable")
				.queryParam("name", "allowed/resumable.txt")
				.body("{}")
				.when().post("/upload/storage/v1/b/{bucket}/o", bucket)
				.then()
				.statusCode(200)
				.header("Location", containsString("upload_id="))
				.extract().header("Location");

		String uploadId = location.substring(location.indexOf("upload_id=") + "upload_id=".length());
		given()
				.contentType("text/plain")
				.queryParam("upload_id", uploadId)
				.body("completed")
				.when().put("/upload/storage/v1/b/{bucket}/o", bucket)
				.then()
				.statusCode(200);
	}

	@Test
	void downscopedTokenCannotUseBucketAdminSurfaces() {
		String authorization = bearer(mint("allowed/", READER, VIEWER, WRITER));

		given()
				.header("Authorization", authorization)
				.when().get("/storage/v1/b/{bucket}", bucket)
				.then()
				.statusCode(403);

		given()
				.header("Authorization", authorization)
				.when().get("/storage/v1/b/{bucket}/notificationConfigs", bucket)
				.then()
				.statusCode(403);
	}

	@Test
	void batchRequestsEnforceOuterAndEmbeddedFlociTokens() {
		upload(null, "allowed_sibling/file.txt", "sibling").statusCode(200);
		String authorization = bearer(mint("allowed/", READER, VIEWER, WRITER));

		given()
					.header("Authorization", authorization)
					.contentType("multipart/mixed; boundary=batch_test")
					.body(batchRequest("/storage/v1/b/" + bucket + "/o/allowed_sibling/file.txt?alt=media", null)
							.getBytes(StandardCharsets.UTF_8))
				.when().post("/batch/storage/v1")
				.then()
				.statusCode(200)
				.body(startsWith("--batch_"))
				.body(containsString("HTTP/1.1 403 Forbidden"));

		given()
					.contentType("multipart/mixed; boundary=batch_test")
					.body(batchRequest("https://storage.googleapis.com/storage/v1/b/" + bucket
							+ "/o/allowed_sibling/file.txt?alt=media", authorization)
							.getBytes(StandardCharsets.UTF_8))
				.when().post("/batch/storage/v1")
				.then()
				.statusCode(200)
				.body(containsString("HTTP/1.1 403 Forbidden"));
	}

	private void createBucket(String bucketName) {
		given()
				.contentType("application/json")
				.queryParam("project", "test-project")
				.body(Map.of("name", bucketName))
				.when().post("/storage/v1/b")
				.then()
				.statusCode(200);
	}

	private io.restassured.response.ValidatableResponse upload(
			String authorization, String objectName, String content) {
		var request = given()
				.contentType("text/plain")
				.queryParam("uploadType", "media")
				.queryParam("name", objectName)
				.body(content.getBytes(StandardCharsets.UTF_8));
		if (authorization != null) {
			request.header("Authorization", authorization);
		}
		return request.when().post("/upload/storage/v1/b/{bucket}/o", bucket).then();
	}

	private String mint(String prefix, String... permissions) {
		if (prefix.isEmpty()) {
			return mint(new CredentialAccessBoundaryRule(bucket, List.of(permissions)));
		}
		return mint(new CredentialAccessBoundaryRule(bucket, List.of(permissions), List.of(
				CredentialAccessBoundaryCondition.objectName(bucket, prefix),
				CredentialAccessBoundaryCondition.listPrefix(prefix))));
	}

	private CredentialAccessBoundaryRule objectRule(String prefix, String... permissions) {
		return new CredentialAccessBoundaryRule(bucket, List.of(permissions),
				List.of(CredentialAccessBoundaryCondition.objectName(bucket, prefix)));
	}

	private String exchange(String options) {
		return given()
				.contentType("application/x-www-form-urlencoded")
				.formParam("grant_type", "urn:ietf:params:oauth:grant-type:token-exchange")
				.formParam("subject_token_type", "urn:ietf:params:oauth:token-type:access_token")
				.formParam("subject_token", "source-token")
				.formParam("requested_token_type", "urn:ietf:params:oauth:token-type:access_token")
				.formParam("options", options)
				.when().post("/v1/token")
				.then()
				.statusCode(200)
				.extract().path("access_token");
	}

	private String boundary(String... rules) {
		return """
				{"accessBoundary": {"accessBoundaryRules": [%s]}}
				""".formatted(String.join(",", rules));
	}

	private String boundaryRule(String permission, String expression) {
		return """
				{
				  "availableResource": "//storage.googleapis.com/projects/_/buckets/%s",
				  "availablePermissions": ["%s"],
				  "availabilityCondition": {"expression": "%s"}
				}
				""".formatted(bucket, permission, expression);
	}

	private String mint(CredentialAccessBoundaryRule... rules) {
		return tokenService.mintDownscopedToken("source-token", List.of(rules))
				.token().getTokenValue();
	}

	private static String bearer(String token) {
		return "Bearer " + token;
	}

	private static String batchRequest(String path, String authorization) {
		String authHeader = authorization == null ? "" : "Authorization: " + authorization + "\r\n";
		return """
				--batch_test\r
				Content-Type: application/http\r
				Content-ID: <item1>\r
				\r
				GET %s HTTP/1.1\r
				%s\r
				--batch_test--\r
				""".formatted(path, authHeader);
	}
}
