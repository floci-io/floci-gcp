package io.floci.gcp.lifecycle.startup;

import io.floci.gcp.core.common.ProjectRegistry;
import io.floci.gcp.core.common.ServiceRegistry;
import io.floci.gcp.services.gcs.GcsService;
import io.floci.gcp.services.pubsub.PubSubService;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(StartupSeederDisabledServiceIntegrationTest.DisabledGcsProfile.class)
class StartupSeederDisabledServiceIntegrationTest {

    private static final String DISABLED_PROJECT = "disabled-gcs-startup-project";
    private static final String ENABLED_PROJECT = "enabled-pubsub-startup-project";
    private static final String TOPIC = "projects/" + ENABLED_PROJECT + "/topics/events";

    @Inject
    ServiceRegistry serviceRegistry;

    @Inject
    ProjectRegistry projects;

    @Inject
    GcsService gcsService;

    @Inject
    PubSubService pubSubService;

    @Test
    void bootSkipsDisabledGcsWithoutSideEffectsAndSeedsEnabledPubSub() {
        assertFalse(serviceRegistry.isEnabled("gcs"));
        assertTrue(serviceRegistry.isEnabled("pubsub"));
        assertTrue(projects.find(DISABLED_PROJECT).isEmpty());
        assertTrue(gcsService.listBuckets(DISABLED_PROJECT).isEmpty());
        assertTrue(projects.find(ENABLED_PROJECT).isPresent());
        assertEquals(TOPIC, pubSubService.getTopic(TOPIC).getName());
    }

    public static class DisabledGcsProfile implements QuarkusTestProfile {

        @Override
        public Map<String, String> getConfigOverrides() {
            Path path = Path.of("target", "startup-seeder-disabled-gcs-test.yaml");
            try {
                Files.createDirectories(path.getParent());
                Files.writeString(path, """
                        gcs:
                          - project: %s
                            name: gs://disabled-startup-bucket
                        pubsubTopics:
                          - project: %s
                            name: events
                        """.formatted(DISABLED_PROJECT, ENABLED_PROJECT));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return Map.of(
                    "floci-gcp.services.gcs.enabled", "false",
                    "floci-gcp.startup-config-path", path.toAbsolutePath().toString());
        }
    }
}
