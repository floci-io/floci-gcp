package io.floci.gcp.services.artifactregistry;

import io.floci.gcp.core.common.docker.ContainerLifecycleManager;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.Random;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;

/**
 * Pushes and pulls through the real {@code registry:2} container, with the requests Docker sends. Needs Docker;
 * skipped when no Docker daemon is reachable or {@code -Dfloci.skip-docker-tests=true} is set.
 */
@QuarkusTest
@TestProfile(DockerRegistryIntegrationTest.RegistryProfile.class)
@EnabledIf("dockerAvailable")
class DockerRegistryIntegrationTest {

    private static final String REPOSITORIES = "/v1/projects/ar-docker/locations/us-central1/repositories";
    private static final String MANIFEST_TYPE = "application/vnd.oci.image.manifest.v1+json";
    private static final String INDEX_TYPE = "application/vnd.oci.image.index.v1+json";

    public static class RegistryProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of(
                    "floci-gcp.services.artifactregistry.mock", "false",
                    // Layers are not held to the limit of the other requests, in megabytes.
                    "floci-gcp.max-request-size", "1",
                    "floci-gcp.docker.resource-namespace", "ar-docker-it");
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
    DockerRegistry registry;

    @Test
    void imagesArePushedPulledAndGoneWithTheirRepository() throws Exception {
        String image = "/v2/us-central1-docker.pkg.dev/ar-docker/app/team/web/";
        createRepository();
        byte[] layer = new byte[3 * 1024 * 1024];
        new Random(1).nextBytes(layer);
        String manifest = """
                {"schemaVersion":2,"mediaType":"%s",
                 "config":{"mediaType":"application/vnd.oci.image.config.v1+json","digest":"%s","size":2},
                 "layers":[{"mediaType":"application/vnd.oci.image.layer.v1.tar","digest":"%s","size":%d}]}"""
                .formatted(MANIFEST_TYPE, pushBlob(image, "{}".getBytes(StandardCharsets.UTF_8)),
                        pushBlob(image, layer), layer.length);

        String digest = digest(manifest.getBytes(StandardCharsets.UTF_8));
        given().contentType(MANIFEST_TYPE).body(manifest.getBytes(StandardCharsets.UTF_8))
                .when().put(image + "manifests/v1")
                .then().statusCode(201).header("Docker-Content-Digest", equalTo(digest));

        given().accept(MANIFEST_TYPE).when().get(image + "manifests/v1")
                .then().statusCode(200).header("Docker-Content-Digest", equalTo(digest));
        assertArrayEquals(layer, given().when().get(image + "blobs/" + digest(layer))
                .then().statusCode(200).extract().asByteArray());
        given().when().get(image + "tags/list").then().statusCode(200).body("tags", contains("v1"));
        given().when().get(REPOSITORIES + "/app/dockerImages")
                .then().statusCode(200)
                .body("dockerImages.uri", contains("us-central1-docker.pkg.dev/ar-docker/app/team/web@" + digest))
                .body("dockerImages[0].imageSizeBytes", equalTo(String.valueOf(layer.length + 2)));
        given().urlEncodingEnabled(false)
                .when().get(REPOSITORIES + "/app/dockerImages/team%2Fweb@" + digest)
                .then().statusCode(200).body("tags", contains("v1"));

        // The container itself refuses everyone else.
        given().when().get(registry.ensureReady() + "/v2/").then().statusCode(401);

        // A container that is gone is started again, with the images it had.
        containers.removeIfExists("floci-gcp-ar-docker-it-artifact-registry");
        // The first request may still trust the container's last answer. Docker tries again.
        given().when().get(image + "manifests/v1");
        given().accept(MANIFEST_TYPE).when().get(image + "manifests/v1").then().statusCode(200);

        // The registry knows an immutable tag, whether or not it was pushed as an index.
        given().contentType("application/json").queryParam("updateMask", "dockerConfig")
                .body("{\"dockerConfig\":{\"immutableTags\":true}}")
                .when().patch(REPOSITORIES + "/app").then().statusCode(200);
        String index = "{\"schemaVersion\":2,\"mediaType\":\"" + INDEX_TYPE + "\",\"manifests\":[]}";
        pushIndex(image, "v1", index).statusCode(400).body("errors[0].code", equalTo("MANIFEST_INVALID"));
        pushIndex(image, "v2", index).statusCode(201);
        pushIndex(image, "v2", index).statusCode(201);
        pushIndex(image, "v2", index + "\n").statusCode(400);

        given().when().delete(REPOSITORIES + "/app").then().statusCode(200);
        given().when().get(image + "manifests/v1").then().statusCode(404)
                .body("errors[0].message", equalTo("Repository \"app\" not found"));
        createRepository();
        given().when().get(image + "manifests/v1").then().statusCode(404)
                .body("errors[0].code", equalTo("MANIFEST_UNKNOWN"));
        given().when().get(REPOSITORIES + "/app/dockerImages").then().statusCode(200).body("dockerImages", nullValue());
    }

    private static ValidatableResponse pushIndex(String image, String tag, String index) {
        return given().contentType(INDEX_TYPE).body(index.getBytes(StandardCharsets.UTF_8))
                .when().put(image + "manifests/" + tag).then();
    }

    private static void createRepository() {
        given().contentType("application/json").queryParam("repositoryId", "app").body("{\"format\":\"DOCKER\"}")
                .when().post(REPOSITORIES).then().statusCode(200);
    }

    private static String pushBlob(String image, byte[] blob) throws Exception {
        Response upload = given().when().post(image + "blobs/uploads/");
        upload.then().statusCode(202);
        String digest = digest(blob);
        given().urlEncodingEnabled(false).contentType("application/octet-stream").body(blob)
                .when().put(upload.header("Location") + "&digest=" + digest).then().statusCode(201);
        return digest;
    }

    private static String digest(byte[] content) throws Exception {
        return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
    }
}
