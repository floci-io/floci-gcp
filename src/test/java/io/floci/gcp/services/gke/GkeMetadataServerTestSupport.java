package io.floci.gcp.services.gke;

import io.floci.gcp.core.common.ProjectNumbers;
import io.floci.gcp.services.gke.model.StoredCluster;
import io.quarkus.test.InjectMock;
import io.restassured.RestAssured;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeEach;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;

/** A cluster with a workload pool whose pod sends the test's metadata requests; only the k3s node is mocked. */
abstract class GkeMetadataServerTestSupport {

    static final String MD = "/computeMetadata/v1/";
    static final String ACCOUNT = MD + "instance/service-accounts/default/";

    @InjectMock
    GkeClusterManager clusterManager;

    String project;
    String pool;
    String poolPath;

    @BeforeEach
    void cluster() {
        project = "gke-md-" + UUID.randomUUID().toString().substring(0, 8);
        pool = project + ".svc.id.goog";
        poolPath = "//iam.googleapis.com/projects/" + ProjectNumbers.of(project)
                + "/locations/global/workloadIdentityPools/" + pool;
        given().contentType("application/json")
                .body(Map.of("cluster", Map.of("name", "md",
                        "workloadIdentityConfig", Map.of("workloadPool", pool))))
                .post("/container/v1/projects/" + project + "/locations/us-central1/clusters")
                .then().statusCode(200);
        pod("backup", "velero", Map.of());
    }

    void pod(String namespace, String serviceAccount, Map<String, String> annotations) {
        doAnswer(call -> project.equals(call.<StoredCluster>getArgument(0).getProject())
                ? Optional.of(new GkePod("node-1", namespace, serviceAccount))
                : Optional.empty())
                .when(clusterManager).podBehind(any(), anyString(), anyInt(), anyString(), anyInt());
        doReturn(new GkeServiceAccount("uid-" + serviceAccount, annotations)).when(clusterManager)
                .serviceAccountOf(any(), eq(new GkePod("node-1", namespace, serviceAccount)));
    }

    static RequestSpecification md() {
        return RestAssured.given().header("Host", "metadata.google.internal").header("Metadata-Flavor", "Google");
    }

    static String text(String path) {
        return md().get(path).then().statusCode(200).extract().asString();
    }

    static String token() {
        return md().get(ACCOUNT + "token").then().statusCode(200).extract().path("access_token");
    }

    String iamAccount(String name) {
        return given().contentType("application/json").body(Map.of("accountId", name, "serviceAccount", Map.of()))
                .post("/v1/projects/" + project + "/serviceAccounts")
                .then().statusCode(200).extract().path("email");
    }
}
