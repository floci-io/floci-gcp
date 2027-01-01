package io.floci.gcp.services.cloudrun;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.model.AuthConfig;
import com.github.dockerjava.api.model.Image;
import io.floci.gcp.core.common.docker.ContainerLifecycleManager;
import io.floci.gcp.core.common.docker.ImageCacheService;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;

/**
 * Runs images on Cloud Run that Docker pushed to a local Artifact Registry repository. Needs Docker; skipped when no
 * Docker daemon is reachable or {@code -Dfloci.skip-docker-tests=true} is set.
 */
@QuarkusTest
@TestProfile(CloudRunArtifactRegistryIntegrationTest.RegistryProfile.class)
@EnabledIf("dockerAvailable")
class CloudRunArtifactRegistryIntegrationTest {

    private static final String LOCATION = "projects/ar-run/locations/us-central1";
    private static final String SERVICE = LOCATION + "/services/web";
    private static final String INSTANCE = LOCATION + "/instances/web-instance";
    private static final String IMAGE = "us-central1-docker.pkg.dev/ar-run/app/web";
    /** Fixed, because the names of the pushed images contain it. */
    private static final String PORT = "18593";
    private static final String LOCAL_IMAGE = "localhost:" + PORT + "/" + IMAGE;

    public static class RegistryProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of(
                    "quarkus.http.test-port", PORT,
                    "floci-gcp.port", PORT,
                    "floci-gcp.services.artifactregistry.mock", "false",
                    "floci-gcp.services.cloudrun.mock", "false",
                    "floci-gcp.docker.resource-namespace", "cloudrun-ar-it");
        }
    }

    static boolean dockerAvailable() {
        if (Boolean.getBoolean("floci.skip-docker-tests")) {
            return false;
        }
        return System.getenv("DOCKER_HOST") != null || Files.exists(Path.of("/var/run/docker.sock"));
    }

    @Inject
    ContainerLifecycleManager containers;

    @Inject
    ImageCacheService images;

    @AfterEach
    void cleanUp() {
        for (String name : new String[] {SERVICE, INSTANCE}) {
            Response deleted = given().when().delete("/v2/" + name);
            if (deleted.statusCode() == 200) {
                await(deleted);
            }
        }
        DockerClient docker = containers.getDockerClient();
        for (Image image : docker.listImagesCmd().withImageNameFilter(LOCAL_IMAGE).exec()) {
            for (String digest : image.getRepoDigests()) {
                if (digest.startsWith(LOCAL_IMAGE + "@")) {
                    docker.removeImageCmd(digest).withForce(true).exec();
                }
            }
        }
    }

    @Test
    void servicesAndInstancesRunTheImageTheirTagNamesNow() throws Exception {
        given().contentType("application/json").queryParam("repositoryId", "app").body("{\"format\":\"DOCKER\"}")
                .when().post("/v1/" + LOCATION + "/repositories").then().statusCode(200);
        push("busybox:1.36");

        await(given().contentType("application/json").queryParam("serviceId", "web").body(service("v1"))
                .when().post("/v2/" + LOCATION + "/services"))
                .body("error", nullValue())
                .body("response.template.containers[0].image", equalTo(IMAGE + ":v1"));
        assertServiceRuns("BusyBox v1.36");

        push("busybox:1.37");
        await(update("v1")).body("error", nullValue());
        assertServiceRuns("BusyBox v1.37");

        // Not pulled from Google, and the service keeps running.
        await(update("missing")).body("error.message", equalTo("Image '" + IMAGE + ":missing' not found."));
        assertServiceRuns("BusyBox v1.37");

        await(given().contentType("application/json").queryParam("instanceId", "web-instance").body(template("v1"))
                .when().post("/v2/" + LOCATION + "/instances"))
                .body("error", nullValue())
                .body("response.containerStatuses[0].imageDigest", startsWith(IMAGE + "@sha256:"));
    }

    /** Leaves nothing of the pushed name with Docker, so that Cloud Run has to pull it. */
    private void push(String source) throws InterruptedException {
        images.ensureImageExists(source);
        DockerClient docker = containers.getDockerClient();
        docker.tagImageCmd(source, LOCAL_IMAGE, "v1").exec();
        docker.pushImageCmd(LOCAL_IMAGE).withTag("v1").withAuthConfig(new AuthConfig())
                .exec(new ResultCallback.Adapter<>()).awaitCompletion();
        docker.removeImageCmd(LOCAL_IMAGE + ":v1").exec();
    }

    private static Response update(String tag) {
        return given().contentType("application/json").queryParam("updateMask", "template").body(service(tag))
                .when().patch("/v2/" + SERVICE);
    }

    private static String service(String tag) {
        return "{\"template\":" + template(tag) + "}";
    }

    private static String template(String tag) {
        return """
                {"containers":[{"image":"%s:%s","command":["sh","-c"],
                 "args":["mkdir /www && busybox | head -1 > /www/index.html && httpd -f -p 8080 -h /www"]}]}"""
                .formatted(IMAGE, tag);
    }

    private static void assertServiceRuns(String version) {
        given().when().get("/run/v2/" + SERVICE + "/").then().statusCode(200).body(containsString(version));
    }

    private static ValidatableResponse await(Response operation) {
        operation.then().statusCode(200);
        return given().urlEncodingEnabled(false).contentType("application/json").body("{\"timeout\":\"120s\"}")
                .when().post("/v2/" + operation.path("name") + ":wait")
                .then().statusCode(200).body("done", equalTo(true));
    }
}
