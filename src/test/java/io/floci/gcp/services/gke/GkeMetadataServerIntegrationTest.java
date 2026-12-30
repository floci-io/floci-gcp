package io.floci.gcp.services.gke;

import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.ProjectNumbers;
import io.floci.gcp.services.gke.model.StoredCluster;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** The metadata server as a GKE pod sees it, with IAM enforcement off as by default. */
@QuarkusTest
class GkeMetadataServerIntegrationTest extends GkeMetadataServerTestSupport {

    @Test
    void theMetadataHostsAnswerTheProbeOfTheClientLibraries() {
        for (String host : List.of("metadata.google.internal", "169.254.169.254")) {
            RestAssured.given().header("Host", host).get("/").then().statusCode(200)
                    .header("Metadata-Flavor", "Google");
            RestAssured.given().header("Host", host).get("/some-bucket").then().statusCode(404)
                    .header("Metadata-Flavor", "Google");
        }
        assertEquals(null, RestAssured.given().get("/").header("Metadata-Flavor"));
    }

    @Test
    void theDocumentedEntriesDescribeTheClusterAndItsProject() {
        String number = ProjectNumbers.of(project);
        assertEquals("cluster-location\ncluster-name\ncluster-uid\n", text(MD + "instance/attributes/"));
        assertEquals("md", text(MD + "instance/attributes/cluster-name"));
        assertEquals("us-central1", text(MD + "instance/attributes/cluster-location"));
        assertTrue(text(MD + "instance/attributes/cluster-uid").matches("[0-9a-f]{64}"));
        assertTrue(text(MD + "instance/id").matches("[0-9]+"));
        String zone = text(MD + "instance/zone");
        assertTrue(zone.matches("projects/" + number + "/zones/us-central1-[a-z]"), zone);
        assertTrue(text(MD + "instance/hostname").matches("node-1\\.us-central1-[a-z]\\.c\\." + project + "\\.internal"));
        assertEquals(project, text(MD + "project/project-id"));
        assertEquals(number, text(MD + "project/numeric-project-id"));
        md().get(MD + "instance/machine-type").then().statusCode(404);
        md().get(MD + "project/attributes/").then().statusCode(404);
    }

    @Test
    void theEmailFollowsTheAnnotationsOfTheServiceAccount() {
        assertEquals(pool, text(ACCOUNT + "email"));
        assertEquals("default/\n" + pool + "/\n", text(MD + "instance/service-accounts/"));

        pod("backup", "velero", Map.of(GkeMetadataServer.IAM_ACCOUNT_ANNOTATION, "velero@p.iam.gserviceaccount.com"));
        assertEquals("velero@p.iam.gserviceaccount.com", text(ACCOUNT + "email"));
        md().queryParam("recursive", "true").get(ACCOUNT).then().statusCode(200)
                .body("email", equalTo("velero@p.iam.gserviceaccount.com"))
                .body("aliases", equalTo(List.of("default")))
                .body("scopes", equalTo(List.of("https://www.googleapis.com/auth/cloud-platform")));

        pod("backup", "velero", Map.of(GkeMetadataServer.PRINCIPAL_AS_EMAIL_ANNOTATION, "true"));
        assertEquals("principal:" + poolPath + "/subject/ns/backup/sa/velero", text(ACCOUNT + "email"));
        assertEquals("default/\n", text(MD + "instance/service-accounts/"));
    }

    @Test
    void tokensComeInTheFormTheClientLibrariesRead() {
        md().get(ACCOUNT + "token").then().statusCode(200).contentType("application/json")
                .body("access_token", startsWith("floci-gcp-federated-")).body("token_type", equalTo("Bearer"))
                .body("expires_in", allOf(greaterThan(3500), lessThanOrEqualTo(3600)));

        pod("backup", "velero", Map.of(GkeMetadataServer.IAM_ACCOUNT_ANNOTATION, "velero@p.iam.gserviceaccount.com"));
        md().queryParam("scopes", "https://www.googleapis.com/auth/devstorage.read_only").get(ACCOUNT + "token")
                .then().statusCode(200).body("access_token", startsWith("floci-gcp-impersonated-"));
    }

    @Test
    void anIdTokenNeedsALinkedServiceAccountAndAnAudience() {
        md().queryParam("audience", "https://svc.example").get(ACCOUNT + "identity").then().statusCode(404);

        String email = iamAccount("velero-id");
        pod("backup", "velero", Map.of(GkeMetadataServer.IAM_ACCOUNT_ANNOTATION, email));
        md().get(ACCOUNT + "identity").then().statusCode(400);
        String claims = idTokenClaims("standard");
        assertTrue(claims.contains("\"aud\":\"https://svc.example\""), claims);
        assertTrue(claims.contains("\"email\":\"" + email + "\""), claims);
    }

    /** "Those ID tokens always use the standard format", which has no claims about the instance. */
    @Test
    void idTokensOfALinkedServiceAccountHaveNoFullFormat() {
        pod("backup", "velero", Map.of(GkeMetadataServer.IAM_ACCOUNT_ANNOTATION, iamAccount("velero-full")));

        String claims = idTokenClaims("full");

        assertFalse(claims.contains("\"google\""), claims);
        assertFalse(claims.contains("license"), claims);
    }

    private static String idTokenClaims(String format) {
        String jwt = md().queryParam("audience", "https://svc.example").queryParam("format", format)
                .queryParam("licenses", "TRUE")
                .get(ACCOUNT + "identity").then().statusCode(200).extract().asString();
        return new String(Base64.getUrlDecoder().decode(jwt.split("\\.")[1]), StandardCharsets.UTF_8);
    }

    @Test
    void thePodOfAConnectionIsLookedUpOnceAndItsServiceAccountEveryTime() throws Exception {
        try (HttpClient client = client()) {
            assertEquals(pool, email(client));
            pod("backup", "velero", Map.of(GkeMetadataServer.IAM_ACCOUNT_ANNOTATION, "velero@p.iam.gserviceaccount.com"));
            assertEquals("velero@p.iam.gserviceaccount.com", email(client));
            pod("backup", "velero", Map.of());
            assertEquals(pool, email(client));
        }

        verify(clusterManager, times(1)).podBehind(ownCluster(), anyString(), anyInt(), anyString(), anyInt());
        verify(clusterManager, times(3)).serviceAccountOf(ownCluster(), any());
    }

    @Test
    void aNewConnectionFromTheSameAddressDoesNotInheritThePodOfAnotherOne() throws Exception {
        try (HttpClient first = client(); HttpClient second = client()) {
            pod("backup", "velero", Map.of(GkeMetadataServer.PRINCIPAL_AS_EMAIL_ANNOTATION, "true"));
            assertEquals("principal:" + poolPath + "/subject/ns/backup/sa/velero", email(first));
            pod("web", "front", Map.of(GkeMetadataServer.PRINCIPAL_AS_EMAIL_ANNOTATION, "true"));
            assertEquals("principal:" + poolPath + "/subject/ns/web/sa/front", email(second));
            assertEquals("principal:" + poolPath + "/subject/ns/backup/sa/velero", email(first));
        }
    }

    @Test
    void aWaitForAChangeLooksThePodUpOnce() {
        String etag = md().get(MD + "project/project-id").header("ETag");
        clearInvocations(clusterManager);

        md().queryParam("wait_for_change", "true").queryParam("last_etag", etag).queryParam("timeout_sec", "1")
                .get(MD + "project/project-id").then().statusCode(200).body(equalTo(project))
                .time(greaterThan(900L));

        verify(clusterManager, times(1)).podBehind(ownCluster(), anyString(), anyInt(), anyString(), anyInt());
        verify(clusterManager, times(1)).serviceAccountOf(ownCluster(), any());
    }

    private StoredCluster ownCluster() {
        return argThat(cluster -> cluster != null && project.equals(cluster.getProject()));
    }

    /** Sends its requests over one HTTP/1.1 connection, unlike RestAssured, which opens one for each. */
    private static HttpClient client() {
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    }

    private static String email(HttpClient client) throws Exception {
        HttpResponse<String> response = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + RestAssured.port + ACCOUNT + "email"))
                        .header("Metadata-Flavor", "Google").build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
        return response.body();
    }

    @Test
    void thePodIsFoundByTheConnectionAndNotByForwardingHeaders() {
        md().header("Forwarded", "for=10.0.0.1").header("X-Real-IP", "10.0.0.1").get(ACCOUNT + "email")
                .then().statusCode(200);

        ArgumentCaptor<Integer> clientPort = ArgumentCaptor.forClass(Integer.class);
        verify(clusterManager, atLeastOnce()).podBehind(any(), eq("127.0.0.1"), clientPort.capture(), eq("127.0.0.1"),
                eq(RestAssured.port));
        assertTrue(clientPort.getValue() > 0);
        assertNotEquals(RestAssured.port, clientPort.getValue());
        md().header("X-Forwarded-For", "10.0.0.1").get(ACCOUNT + "email").then().statusCode(403);
    }

    @Test
    void callersThatAreNoPodAreRefusedAndLookupFailuresCanBeRetried() {
        doReturn(Optional.empty()).when(clusterManager)
                .podBehind(any(), anyString(), anyInt(), anyString(), anyInt());
        md().get(ACCOUNT + "token").then().statusCode(404).header("Metadata-Flavor", "Google");

        doThrow(GcpException.internal("connection refused")).when(clusterManager)
                .podBehind(any(), anyString(), anyInt(), anyString(), anyInt());
        md().get(ACCOUNT + "token").then().statusCode(500).header("Metadata-Flavor", "Google")
                .body(containsString("connection refused"));
    }
}
