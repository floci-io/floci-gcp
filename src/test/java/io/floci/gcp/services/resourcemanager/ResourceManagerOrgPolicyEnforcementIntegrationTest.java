package io.floci.gcp.services.resourcemanager;

import io.floci.gcp.services.credentials.CredentialTokenService;
import io.floci.gcp.testing.IamEnforceProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static io.restassured.RestAssured.given;

@QuarkusTest
@TestProfile(IamEnforceProfile.class)
class ResourceManagerOrgPolicyEnforcementIntegrationTest {

    @Inject
    CredentialTokenService tokens;

    @Test
    void aCredentialedGetOfAnOrgPolicyMethodIsMethodNotAllowed() {
        String authorization = "Bearer " + tokens.mintImpersonatedToken(
                "caller@crm-orgpolicy-enforce.iam.gserviceaccount.com",
                Instant.now().plusSeconds(300)).getTokenValue();

        for (String method : List.of("setOrgPolicy", "getOrgPolicy", "listOrgPolicies", "clearOrgPolicy")) {
            given().urlEncodingEnabled(false).header("Authorization", authorization)
                    .when().get("/v1/projects/crm-orgpolicy-enforce:" + method)
                    .then().statusCode(405);
        }
    }
}
