package io.floci.gcp.lifecycle.startup;

import io.quarkus.test.junit.QuarkusTestProfile;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

public class StartupSeederTestProfile implements QuarkusTestProfile {
    @Override
    public Map<String, String> getConfigOverrides() {
        Path path = Path.of("target", "startup-seeder-test.yaml");
        try {
            Files.createDirectories(path.getParent());
            Files.writeString(path, """
                    gcs:
                      - name: gs://startup-bucket
                        labels: ["foo: bar"]
                        location: EU
                        storageClass: NEARLINE
                    pubsubTopics:
                      - project: startup-project
                        name: events
                        labels: {env: local}
                        subscriptions:
                          - name: worker
                            ackDeadline: 30s
                            retentionDeadline: 1h
                            labels: {team: data}
                          - name: default-worker
                    """);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return Map.of("floci-gcp.startup-config-path", path.toAbsolutePath().toString());
    }
}
