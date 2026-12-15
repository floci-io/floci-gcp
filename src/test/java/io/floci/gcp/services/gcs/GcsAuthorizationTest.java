package io.floci.gcp.services.gcs;

import io.floci.core.storage.InMemoryStorage;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.credentials.CredentialAccessBoundaryCondition;
import io.floci.gcp.services.credentials.CredentialAccessBoundaryRule;
import io.floci.gcp.services.credentials.CredentialTokenService;
import io.floci.gcp.services.credentials.GcsAuthorizationService;
import io.floci.gcp.services.credentials.StoredCredentialToken;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GcsAuthorizationTest {

	private static final Instant NOW = Instant.parse("2026-07-15T12:00:00Z");
	private static final String READER = "inRole:roles/storage.legacyObjectReader";
	private static final String VIEWER = "inRole:roles/storage.objectViewer";
	private static final String WRITER = "inRole:roles/storage.legacyBucketWriter";
	private static final String USER = "inRole:roles/storage.objectUser";

	private final InMemoryStorage<String, StoredCredentialToken> store = new InMemoryStorage<>();
	private final CredentialTokenService tokenService =
			new CredentialTokenService(store, Clock.fixed(NOW, ZoneOffset.UTC));
	private final GcsAuthorizationService authorizationService = new GcsAuthorizationService(tokenService);

	@Test
	void missingAndUnmanagedBearerTokensBypassAuthorization() {
		assertTrue(authorizationService.isBypassed(null));
		assertTrue(authorizationService.isBypassed("Bearer external-token"));
		assertTrue(authorizationService.isBypassed("Bearer floci-gcp-oauth-token"));

		assertDoesNotThrow(() -> authorizationService.requireObjectRead(null, "bucket", "outside/file.txt"));
		assertDoesNotThrow(() -> authorizationService.requireObjectWrite(
				"Bearer external-token", "bucket", "outside/file.txt"));
		assertDoesNotThrow(() -> authorizationService.rejectDownscopedToken(
				"Bearer floci-gcp-oauth-token"));
	}

	@Test
	void storedImpersonatedTokenBypassesDownscopedCabChecks() {
		String token = tokenService.mintImpersonatedToken(
				"test@test-project.iam.gserviceaccount.com", NOW.plusSeconds(1200)).getTokenValue();

		assertDoesNotThrow(() -> authorizationService.requireObjectWrite(
				bearer(token), "bucket", "outside/file.txt"));
	}

	@Test
	void unknownFlociTokenIsUnauthenticated() {
		GcpException ex = assertThrows(GcpException.class,
				() -> authorizationService.requireObjectRead(
						"Bearer floci-gcp-downscoped-missing", "bucket", "allowed/file.txt"));

		assertEquals("UNAUTHENTICATED", ex.getGcpStatus());
	}

    @Test
    void expiredFlociTokenIsUnauthenticated() {
        StoredCredentialToken expired = new StoredCredentialToken(
                CredentialTokenService.DOWNSCOPED_TOKEN_PREFIX + "expired",
                StoredCredentialToken.TokenKind.DOWNSCOPED,
                NOW.minusSeconds(1),
                "source-token",
                null,
                List.of(rule("bucket", "allowed/", READER)));
        store.put(expired.getTokenValue(), expired);

        GcpException ex = assertThrows(GcpException.class,
                () -> authorizationService.requireObjectRead(
                        "Bearer " + expired.getTokenValue(), "bucket", "allowed/file.txt"));

        assertEquals("UNAUTHENTICATED", ex.getGcpStatus());
        assertTrue(store.get(expired.getTokenValue()).isPresent());
    }

	@Test
	void allowedPrefixAndPermissionsSucceed() {
		String token = mint("bucket", "allowed/", READER, VIEWER, WRITER);

		assertDoesNotThrow(() -> authorizationService.requireObjectRead(
				bearer(token), "bucket", "allowed/file.txt"));
		assertDoesNotThrow(() -> authorizationService.requireObjectList(
				bearer(token), "bucket", "allowed/nested/"));
		assertDoesNotThrow(() -> authorizationService.requireObjectWrite(
				bearer(token), "bucket", "allowed/file.txt"));
		assertDoesNotThrow(() -> authorizationService.requireObjectDelete(
				bearer(token), "bucket", "allowed/file.txt"));
	}

	@Test
	void siblingPrefixAndNoPrefixListAreForbidden() {
		String token = mint("bucket", "allowed/", READER, VIEWER, WRITER);

		assertPermissionDenied(() -> authorizationService.requireObjectRead(
				bearer(token), "bucket", "allowed_sibling/file.txt"));
		assertPermissionDenied(() -> authorizationService.requireObjectWrite(
				bearer(token), "bucket", "allowed_sibling/file.txt"));
		assertPermissionDenied(() -> authorizationService.requireObjectList(
				bearer(token), "bucket", "allowed_sibling/"));
		assertPermissionDenied(() -> authorizationService.requireObjectList(
				bearer(token), "bucket", "allowed"));
		assertPermissionDenied(() -> authorizationService.requireObjectList(
				bearer(token), "bucket", null));
	}

	@Test
	void wholeBucketRuleAllowsUnprefixedList() {
		String token = mint("bucket", "", VIEWER);

		assertDoesNotThrow(() -> authorizationService.requireObjectList(
				bearer(token), "bucket", null));
		assertDoesNotThrow(() -> authorizationService.requireObjectList(
				bearer(token), "bucket", ""));
	}

	@Test
	void resourceNameConditionOnObjectsDoesNotGrantListing() {
		CredentialAccessBoundaryCondition objects = CredentialAccessBoundaryCondition.objectName("bucket", "t/");
		String token = mint(
				conditioned("bucket", List.of(READER), objects),
				conditioned("bucket", List.of(WRITER), objects));

		assertDoesNotThrow(() -> authorizationService.requireObjectRead(bearer(token), "bucket", "t/data/file"));
		assertDoesNotThrow(() -> authorizationService.requireObjectWrite(bearer(token), "bucket", "t/data/file"));
		assertPermissionDenied(() -> authorizationService.requireObjectList(bearer(token), "bucket", "t/data/"));
		assertPermissionDenied(() -> authorizationService.requireObjectList(bearer(token), "bucket", null));
	}

	@Test
	void listPrefixConditionDoesNotGrantObjectAccess() {
		String token = mint(conditioned("bucket", List.of(VIEWER, WRITER),
				CredentialAccessBoundaryCondition.listPrefix("t/")));

		assertDoesNotThrow(() -> authorizationService.requireObjectList(bearer(token), "bucket", "t/data/"));
		assertPermissionDenied(() -> authorizationService.requireObjectList(bearer(token), "bucket", "u/"));
		assertPermissionDenied(() -> authorizationService.requireObjectRead(bearer(token), "bucket", "t/data/file"));
		assertPermissionDenied(() -> authorizationService.requireObjectWrite(bearer(token), "bucket", "t/data/file"));
	}

	@Test
	void emptyListPrefixConditionHoldsForEveryRequest() {
		String token = mint(conditioned("bucket", List.of(VIEWER),
				CredentialAccessBoundaryCondition.listPrefix("")));

		assertDoesNotThrow(() -> authorizationService.requireObjectList(bearer(token), "bucket", null));
		assertDoesNotThrow(() -> authorizationService.requireObjectRead(bearer(token), "bucket", "any/file"));
	}

	@Test
	void bucketResourceNameConditionGrantsListingAndObjects() {
		String token = mint(conditioned("bucket", List.of(VIEWER),
				CredentialAccessBoundaryCondition.resourceName("projects/_/buckets/bucket")));

		assertDoesNotThrow(() -> authorizationService.requireObjectList(bearer(token), "bucket", null));
		assertDoesNotThrow(() -> authorizationService.requireObjectRead(bearer(token), "bucket", "any/file"));
	}

	@Test
	void prefixesMatchAsPlainStrings() {
		String token = mint(conditioned("bucket", List.of(VIEWER),
				CredentialAccessBoundaryCondition.objectName("bucket", "data"),
				CredentialAccessBoundaryCondition.listPrefix("data")));

		assertDoesNotThrow(() -> authorizationService.requireObjectRead(bearer(token), "bucket", "data1/file"));
		assertDoesNotThrow(() -> authorizationService.requireObjectList(bearer(token), "bucket", "data"));
		assertPermissionDenied(() -> authorizationService.requireObjectList(bearer(token), "bucket", "dat"));
	}

	@Test
	void conditionAlternativesMayUseDifferentPrefixes() {
		String token = mint(conditioned("bucket", List.of(READER),
				CredentialAccessBoundaryCondition.objectName("bucket", "a/"),
				CredentialAccessBoundaryCondition.objectName("bucket", "b/")));

		assertDoesNotThrow(() -> authorizationService.requireObjectRead(bearer(token), "bucket", "a/file"));
		assertDoesNotThrow(() -> authorizationService.requireObjectRead(bearer(token), "bucket", "b/file"));
		assertPermissionDenied(() -> authorizationService.requireObjectRead(bearer(token), "bucket", "c/file"));
	}

	@Test
	void objectUserGrantsObjectReadWriteAndListing() {
		String token = mint("bucket", "t/", USER);

		assertDoesNotThrow(() -> authorizationService.requireObjectRead(bearer(token), "bucket", "t/file"));
		assertDoesNotThrow(() -> authorizationService.requireObjectWrite(bearer(token), "bucket", "t/file"));
		assertDoesNotThrow(() -> authorizationService.requireObjectDelete(bearer(token), "bucket", "t/file"));
		assertDoesNotThrow(() -> authorizationService.requireObjectList(bearer(token), "bucket", "t/"));
		assertPermissionDenied(() -> authorizationService.requireObjectRead(bearer(token), "bucket", "u/file"));
		assertPermissionDenied(() -> authorizationService.requireObjectList(bearer(token), "bucket", null));
	}

	@Test
	void folderConditionGrantsNoObjectAccessOrListing() {
		String token = mint(conditioned("bucket", List.of(USER),
				CredentialAccessBoundaryCondition.resourceName("projects/_/buckets/bucket/folders/t/")));

		assertPermissionDenied(() -> authorizationService.requireObjectRead(bearer(token), "bucket", "t/file"));
		assertPermissionDenied(() -> authorizationService.requireObjectWrite(bearer(token), "bucket", "t/file"));
		assertPermissionDenied(() -> authorizationService.requireObjectList(bearer(token), "bucket", "t/"));
		assertPermissionDenied(() -> authorizationService.requireObjectList(bearer(token), "bucket", null));
	}

	@Test
	void ruleStoredWithLegacyObjectPrefixKeepsItsPreviousMeaning() {
		CredentialAccessBoundaryRule legacy = new CredentialAccessBoundaryRule();
		legacy.setBucket("bucket");
		legacy.setObjectPrefix("allowed/");
		legacy.setAvailablePermissions(List.of(READER, WRITER));
		String token = mint(legacy);

		assertDoesNotThrow(() -> authorizationService.requireObjectRead(bearer(token), "bucket", "allowed/file"));
		assertDoesNotThrow(() -> authorizationService.requireObjectList(bearer(token), "bucket", "allowed/"));
		assertPermissionDenied(() -> authorizationService.requireObjectRead(bearer(token), "bucket", "other/file"));
		assertPermissionDenied(() -> authorizationService.requireObjectList(bearer(token), "bucket", null));
	}

	@Test
	void adminSurfaceRejectsDownscopedToken() {
		String token = mint("bucket", "allowed/", READER, VIEWER, WRITER);

		assertPermissionDenied(() -> authorizationService.rejectDownscopedToken(bearer(token)));
		assertDoesNotThrow(() -> authorizationService.rejectDownscopedToken("Bearer external-token"));
	}

	private String mint(String bucket, String prefix, String... permissions) {
		return mint(rule(bucket, prefix, permissions));
	}

	private String mint(CredentialAccessBoundaryRule... rules) {
		return tokenService.mintDownscopedToken("source-token", List.of(rules)).token().getTokenValue();
	}

	private static CredentialAccessBoundaryRule rule(String bucket, String prefix, String... permissions) {
		if (prefix.isEmpty()) {
			return new CredentialAccessBoundaryRule(bucket, List.of(permissions));
		}
		return conditioned(bucket, List.of(permissions),
				CredentialAccessBoundaryCondition.objectName(bucket, prefix),
				CredentialAccessBoundaryCondition.listPrefix(prefix));
	}

	private static CredentialAccessBoundaryRule conditioned(String bucket, List<String> permissions,
			CredentialAccessBoundaryCondition... conditions) {
		return new CredentialAccessBoundaryRule(bucket, permissions, List.of(conditions));
	}

	private static String bearer(String token) {
		return "Bearer " + token;
	}

	private static void assertPermissionDenied(ThrowingRunnable runnable) {
		GcpException ex = assertThrows(GcpException.class, runnable::run);
		assertEquals("PERMISSION_DENIED", ex.getGcpStatus());
	}

	@FunctionalInterface
	private interface ThrowingRunnable {
		void run();
	}
}
