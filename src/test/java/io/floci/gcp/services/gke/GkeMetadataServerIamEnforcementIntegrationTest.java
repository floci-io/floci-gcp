package io.floci.gcp.services.gke;

import io.floci.gcp.testing.IamEnforceProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.startsWith;

/** The trust chain of Workload Identity Federation for GKE: which pod gets a token, and what the token may do. */
@QuarkusTest
@TestProfile(IamEnforceProfile.class)
class GkeMetadataServerIamEnforcementIntegrationTest extends GkeMetadataServerTestSupport {

    private static final String IMPERSONATE = "roles/iam.workloadIdentityUser";

    @Test
    void aLinkedServiceAccountIsImpersonatedOnlyWithTheBindingOfThatPod() {
        String email = iamAccount("velero");
        Map<String, String> link = Map.of(GkeMetadataServer.IAM_ACCOUNT_ANNOTATION, email);
        pod("backup", "velero", link);
        refused(email);

        bindAccount(email, "serviceAccount:" + pool + "[backup/velero]");
        md().get(ACCOUNT + "token").then().statusCode(200)
                .body("access_token", startsWith("floci-gcp-impersonated-"));
        md().queryParam("audience", "https://svc.example").get(ACCOUNT + "identity").then().statusCode(200);

        pod("backup", "other", link);
        refused(email);
        pod("default", "velero", link);
        refused(email);
    }

    @Test
    void theImpersonatedTokenActsAsTheIamServiceAccount() {
        String email = iamAccount("reader");
        bindAccount(email, "principal:" + poolPath + "/subject/ns/backup/sa/velero");
        pod("backup", "velero", Map.of(GkeMetadataServer.IAM_ACCOUNT_ANNOTATION, email));
        String token = token();

        readProject(token, 403);
        bindProject("serviceAccount:" + email);
        readProject(token, 200);
    }

    @Test
    void aLinkToAMissingServiceAccountIsRefusedLikeAMissingBinding() {
        String email = "nobody@" + project + ".iam.gserviceaccount.com";
        pod("backup", "velero", Map.of(GkeMetadataServer.IAM_ACCOUNT_ANNOTATION, email));
        refused(email);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "principal:{pool}/subject/ns/backup/sa/velero",
            "principal:{pool}/kubernetes.serviceaccount.uid/uid-velero",
            "principalSet:{pool}/namespace/backup",
            "principalSet:{pool}/kubernetes.cluster/https://container.googleapis.com/v1/projects/{project}"
                    + "/locations/us-central1/clusters/md"})
    void theFederatedTokenHoldsTheRolesOfEveryDocumentedPrincipal(String member) {
        String token = token();
        readProject(token, 403);

        bindProject(member.replace("{pool}", poolPath).replace("{project}", project));

        readProject(token, 200);
    }

    @Test
    void aBindingForOnePodGivesAnotherNothing() {
        bindProject("principal:" + poolPath + "/subject/ns/backup/sa/velero");
        readProject(token(), 200);

        pod("backup", "other", Map.of());
        readProject(token(), 403);
        pod("default", "velero", Map.of());
        readProject(token(), 403);
    }

    private void refused(String email) {
        md().get(ACCOUNT + "token").then().statusCode(403).body(equalTo("generic::permission_denied: loading: "
                + "GenerateAccessToken(\"" + email + "\", \"\"): googleapi: Error 403: Permission "
                + "'iam.serviceAccounts.getAccessToken' denied on resource (or it may not exist)."));
        md().queryParam("audience", "https://svc.example").get(ACCOUNT + "identity").then().statusCode(403);
    }

    private void readProject(String token, int status) {
        given().header("Authorization", "Bearer " + token).get("/v1/projects/" + project).then().statusCode(status);
    }

    private void bindProject(String member) {
        setPolicy("/v1/projects/" + project, "roles/browser", member);
    }

    private void bindAccount(String email, String member) {
        setPolicy("/v1/projects/" + project + "/serviceAccounts/" + email, IMPERSONATE, member);
    }

    private static void setPolicy(String resource, String role, String member) {
        given().urlEncodingEnabled(false).contentType("application/json")
                .body(Map.of("policy", Map.of("bindings", List.of(Map.of("role", role, "members", List.of(member))))))
                .post(resource + ":setIamPolicy").then().statusCode(200);
    }
}
