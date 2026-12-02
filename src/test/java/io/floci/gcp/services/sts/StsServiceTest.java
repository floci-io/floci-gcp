package io.floci.gcp.services.sts;

import io.floci.gcp.core.common.JacksonConfig;
import tools.jackson.databind.ObjectMapper;
import io.floci.gcp.core.storage.InMemoryStorage;
import io.floci.gcp.services.credentials.CredentialAccessBoundaryParser;
import io.floci.gcp.services.credentials.StoredCredentialToken;
import io.floci.gcp.services.credentials.CredentialTokenService;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StsServiceTest {

	private final InMemoryStorage<String, StoredCredentialToken> store = new InMemoryStorage<>();
	private final CredentialTokenService tokenService =
			new CredentialTokenService(store, Clock.fixed(Instant.parse("2026-07-15T12:00:00Z"), ZoneOffset.UTC));
	private final StsService service = new StsService(
			new CredentialAccessBoundaryParser(JacksonConfig.jsonMapper()),
			tokenService);

	@Test
	void exchangesSupportedCabForStoredDownscopedToken() {
		Map<String, Object> response = validExchange();

		String accessToken = (String) response.get("access_token");
		assertTrue(accessToken.startsWith(CredentialTokenService.DOWNSCOPED_TOKEN_PREFIX));
		assertEquals(StsService.ACCESS_TOKEN_TYPE, response.get("issued_token_type"));
		assertEquals(StsService.BEARER_TOKEN_TYPE, response.get("token_type"));
		assertEquals(CredentialTokenService.DEFAULT_LIFETIME_SECONDS, response.get("expires_in"));
		assertTrue(store.get(accessToken).isPresent());
	}

	@Test
	void rejectsWrongGrantTypeAsInvalidRequest() {
		StsException ex = assertThrows(StsException.class,
				() -> service.exchangeToken("bad", StsService.ACCESS_TOKEN_TYPE, "source-token",
						StsService.ACCESS_TOKEN_TYPE, cab()));

		assertEquals("invalid_request", ex.error());
	}

	@Test
	void rejectsUnsupportedCabAsInvalidGrant() {
		StsException ex = assertThrows(StsException.class,
				() -> service.exchangeToken(StsService.TOKEN_EXCHANGE_GRANT_TYPE, StsService.ACCESS_TOKEN_TYPE,
						"source-token", StsService.ACCESS_TOKEN_TYPE, cab().replace(
								"inRole:roles/storage.legacyObjectReader", "inRole:roles/storage.admin")));

		assertEquals("invalid_grant", ex.error());
	}

	@Test
	void inheritsExpiryFromStoredImpersonatedSubjectToken() {
		StoredCredentialToken source = tokenService.mintImpersonatedToken(
				"test@test-project.iam.gserviceaccount.com",
				Instant.parse("2026-07-15T12:20:00Z"));

		Map<String, Object> response = service.exchangeToken(
				StsService.TOKEN_EXCHANGE_GRANT_TYPE,
				StsService.ACCESS_TOKEN_TYPE,
				source.getTokenValue(),
				StsService.ACCESS_TOKEN_TYPE,
				cab());

		assertEquals(1200L, response.get("expires_in"));
		StoredCredentialToken downscoped = store.get((String) response.get("access_token")).orElseThrow();
		assertEquals(source.getExpireTime(), downscoped.getExpireTime());
	}

	@Test
	void returnsStoredSourceLifetimeBeyondDefaultLifetime() {
		StoredCredentialToken source = tokenService.mintImpersonatedToken(
				"test@test-project.iam.gserviceaccount.com",
				Instant.parse("2026-07-15T14:00:00Z"));

		Map<String, Object> response = service.exchangeToken(
				StsService.TOKEN_EXCHANGE_GRANT_TYPE,
				StsService.ACCESS_TOKEN_TYPE,
				source.getTokenValue(),
				StsService.ACCESS_TOKEN_TYPE,
				cab());

		assertEquals(7200L, response.get("expires_in"));
		StoredCredentialToken downscoped = store.get((String) response.get("access_token")).orElseThrow();
		assertEquals(source.getExpireTime(), downscoped.getExpireTime());
	}

	@Test
	void rejectsUnknownFlociSubjectTokenAsInvalidGrant() {
		StsException ex = assertThrows(StsException.class,
				() -> service.exchangeToken(
						StsService.TOKEN_EXCHANGE_GRANT_TYPE,
						StsService.ACCESS_TOKEN_TYPE,
						CredentialTokenService.IMPERSONATED_TOKEN_PREFIX + "missing",
						StsService.ACCESS_TOKEN_TYPE,
						cab()));

		assertEquals("invalid_grant", ex.error());
	}

    @Test
    void rejectsExpiredFlociSubjectTokenAsInvalidGrantOnEveryAttempt() {
        StoredCredentialToken expired = new StoredCredentialToken(
                CredentialTokenService.IMPERSONATED_TOKEN_PREFIX + "expired",
                StoredCredentialToken.TokenKind.IMPERSONATED,
                Instant.parse("2026-07-15T11:59:59Z"),
                null,
                "test@test-project.iam.gserviceaccount.com",
                List.of());
        store.put(expired.getTokenValue(), expired);

        for (int attempt = 0; attempt < 2; attempt++) {
            StsException error = assertThrows(StsException.class,
                    () -> service.exchangeToken(
                            StsService.TOKEN_EXCHANGE_GRANT_TYPE,
                            StsService.ACCESS_TOKEN_TYPE,
                            expired.getTokenValue(),
                            StsService.ACCESS_TOKEN_TYPE,
                            cab()));

            assertEquals("invalid_grant", error.error());
            assertEquals(CredentialTokenService.EXPIRED_TOKEN_MESSAGE, error.getMessage());
            assertTrue(store.get(expired.getTokenValue()).isPresent());
            assertEquals(1, store.keys().size());
        }
    }

	private Map<String, Object> validExchange() {
		return service.exchangeToken(
				StsService.TOKEN_EXCHANGE_GRANT_TYPE,
				StsService.ACCESS_TOKEN_TYPE,
				"source-token",
				StsService.ACCESS_TOKEN_TYPE,
				cab());
	}

	static String cab() {
		return """
				{
				  "accessBoundary": {
					"accessBoundaryRules": [
					  {
						"availableResource": "//storage.googleapis.com/projects/_/buckets/bucket",
						"availablePermissions": ["%s"],
						"availabilityCondition": {
						  "expression": "resource.name.startsWith('projects/_/buckets/bucket/objects/data/')"
						}
					  }
					]
				  }
				}
				""".formatted("inRole:roles/storage.legacyObjectReader");
	}
}
