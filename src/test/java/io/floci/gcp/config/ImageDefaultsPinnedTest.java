package io.floci.gcp.config;

import io.smallrye.config.WithDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every Docker image floci-gcp launches by default must name an exact tag. The image cache never
 * re-pulls a tag it already has, so a moving tag ({@code latest}, {@code 2025-latest}, no tag at
 * all, a channel such as {@code stable}) leaves each machine on whatever that tag pointed to on its
 * first pull.
 */
class ImageDefaultsPinnedTest {

    private static final Path APPLICATION_YML = Path.of("src/main/resources/application.yml");

    /**
     * Channel names that registries move between releases. A tag must also carry a version number,
     * which rules out bare channels such as {@code alpine} or {@code bookworm}; this list catches a
     * channel combined with a number, as in {@code 2025-latest} or {@code nightly-20260101}.
     */
    private static final Set<String> MOVING_TAG_WORDS = Set.of(
            "latest", "stable", "edge", "nightly", "main", "master", "dev", "develop", "rolling",
            "current", "beta", "canary", "snapshot", "unstable", "next");

    @Test
    void applicationYmlImageDefaultsArePinned() throws IOException {
        Map<String, String> images = new TreeMap<>();
        // Read from the source tree: the test classpath has its own application.yml first.
        try (InputStream in = Files.newInputStream(APPLICATION_YML)) {
            Object root = new Yaml().load(in);
            collectImages("", root, images);
        }
        assertImagesFound(images, "floci-gcp.services.gke.default-image",
                "floci-gcp.services.kafka.default-image", "floci-gcp.services.bigquery.duck.default-image");
        assertAllPinned(images);
    }

    @Test
    void withDefaultImageDefaultsArePinned() {
        Map<String, String> images = new TreeMap<>();
        collectImages(EmulatorConfig.class, images, new HashSet<>());
        assertImagesFound(images, "GkeServiceConfig.defaultImage", "KafkaServiceConfig.defaultImage",
                "BigQueryDuckConfig.defaultImage");
        assertAllPinned(images);
    }

    @ParameterizedTest
    @ValueSource(strings = {"rancher/k3s:latest", "rancher/k3s", "mcr.microsoft.com/mssql/server:2025-latest",
            "container-registry.oracle.com/database/free:latest-26ai", "localhost:5000/app", "floci/floci-duck:LATEST",
            "rancher/k3s:stable", "alpine:edge", "redpandadata/redpanda:nightly", "app:main", "app:dev",
            "app:rolling", "postgres:alpine", "app:nightly-20260101", "app:v2-beta", "app:latest2", "rancher/k3s:"})
    void movingTagsAreRejected(String image) {
        assertFalse(isPinned(image), image);
    }

    @ParameterizedTest
    @ValueSource(strings = {"rancher/k3s:v1.37.2-k3s1", "postgres:16.14-alpine", "localhost:5000/app:1.2.3",
            "floci/floci-duck:0.4.3", "debian:12", "busybox@sha256:0123456789abcdef",
            "redpandadata/redpanda:v26.3.1", "mysql:8.4.11"})
    void exactTagsAreAccepted(String image) {
        assertTrue(isPinned(image), image);
    }

    private static boolean isPinned(String image) {
        if (image.contains("@sha256:")) {
            return true;
        }
        int slash = image.lastIndexOf('/');
        int colon = image.lastIndexOf(':');
        if (colon <= slash) {
            return false;
        }
        String tag = image.substring(colon + 1).toLowerCase(Locale.ROOT);
        if (tag.contains("latest") || !tag.matches(".*\\d.*")) {
            return false;
        }
        for (String part : tag.split("[-._]")) {
            if (MOVING_TAG_WORDS.contains(part)) {
                return false;
            }
        }
        return true;
    }

    private static void assertAllPinned(Map<String, String> images) {
        List<String> moving = new ArrayList<>();
        images.forEach((key, image) -> {
            if (!isPinned(image)) {
                moving.add(key + " = " + image);
            }
        });
        assertEquals(List.of(), moving, "image defaults must name an exact version tag");
    }

    private static void assertImagesFound(Map<String, String> images, String... expected) {
        for (String key : expected) {
            assertTrue(images.containsKey(key), "no image default found for " + key + " in " + images.keySet());
        }
    }

    @SuppressWarnings("unchecked")
    private static void collectImages(String path, Object node, Map<String, String> images) {
        if (!(node instanceof Map<?, ?> map)) {
            return;
        }
        for (Map.Entry<String, Object> entry : ((Map<String, Object>) map).entrySet()) {
            String key = path.isEmpty() ? entry.getKey() : path + "." + entry.getKey();
            Object value = entry.getValue();
            if (value instanceof String image && entry.getKey().endsWith("image")) {
                images.put(key, image);
            } else {
                collectImages(key, value, images);
            }
        }
    }

    private static void collectImages(Class<?> type, Map<String, String> images, Set<Class<?>> seen) {
        if (!seen.add(type)) {
            return;
        }
        for (Method method : type.getDeclaredMethods()) {
            WithDefault def = method.getAnnotation(WithDefault.class);
            if (def != null && method.getName().endsWith("Image")) {
                images.put(type.getSimpleName() + "." + method.getName(), def.value());
            }
            Class<?> returned = method.getReturnType();
            if (returned.isInterface() && returned.getEnclosingClass() == EmulatorConfig.class) {
                collectImages(returned, images, seen);
            }
        }
        for (Class<?> nested : type.getDeclaredClasses()) {
            if (nested.isInterface()) {
                collectImages(nested, images, seen);
            }
        }
    }
}
