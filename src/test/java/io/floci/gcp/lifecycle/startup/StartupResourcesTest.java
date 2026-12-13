package io.floci.gcp.lifecycle.startup;

import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.ProjectRegistry;
import io.floci.gcp.core.common.ServiceRegistry;
import io.grpc.Status;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class StartupResourcesTest {

    @TempDir
    Path directory;

    private StartupResources read(String yaml) throws IOException {
        Path file = Files.writeString(directory.resolve("startup.yaml"), yaml);
        return StartupResources.read(file, "test-project");
    }

    @Test
    void resolvesBucketsTopicsAndSubscriptions() throws IOException {
        StartupResources resources = read("""
                gcs:
                  - project: floci-gcp
                    name: gs://my-test-bucket
                    labels: ["foo: bar"]

                pubsubTopics:
                  - project: floci-gcp
                    name: my-topic
                    subscriptions:
                      - project: floci-gcp
                        name: my-subscription
                        ackDeadline: 30s
                        retentionDeadline: 1h
                """);

        StartupResources.Bucket bucket = resources.buckets().getFirst();
        assertEquals("floci-gcp", bucket.project());
        assertEquals("my-test-bucket", bucket.name());
        assertEquals(Map.of("foo", "bar"), bucket.labels());
        StartupResources.Topic topic = resources.topics().getFirst();
        assertEquals("projects/floci-gcp/topics/my-topic", topic.name());
        StartupResources.Subscription sub = topic.subscriptions().getFirst();
        assertEquals("projects/floci-gcp/subscriptions/my-subscription", sub.name());
        assertEquals(30, sub.ackDeadlineSeconds());
        assertEquals("3600s", sub.messageRetentionDuration());
    }

    @Test
    void supportsAliasesAndProjectDefaults() throws IOException {
        StartupResources resources = read("""
                GCS:
                  - name: gcs://sample-bucket
                    storage-class: STANDARD
                    location: EU
                    labels: {team_id: data}
                pubsub_topics:
                  - name: events
                    subscriptions:
                      - name: worker
                        ack-deadline-seconds: PT30S
                        message_retention_duration: 90m
                """);
        assertEquals(new StartupResources.Bucket("test-project", "sample-bucket",
                Map.of("team_id", "data"), "EU", "STANDARD"), resources.buckets().getFirst());
        StartupResources.Topic topic = resources.topics().getFirst();
        assertEquals("projects/test-project/topics/events", topic.name());
        assertEquals(new StartupResources.Subscription("projects/test-project/subscriptions/worker",
                30, "5400s", Map.of()), topic.subscriptions().getFirst());
    }

    @Test
    void missingFileDeclaresNothing() {
        StartupResources resources = StartupResources.read(directory.resolve("missing.yaml"), "test-project");
        assertTrue(resources.buckets().isEmpty());
        assertTrue(resources.topics().isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "   \n  \r\n  ",
            "# startup resources\n",
            "# comment one\n\n  # comment two\n",
            "# comment\twith tab\n",
            "\uFEFF# comment with UTF-8 BOM\n",
            "---\n",
            "---\n# commented out\n",
            "---\n# commented out\n...\n",
            "{}"
    })
    void emptyOrCommentOnlyYamlDeclaresNothing(String yaml) throws IOException {
        StartupResources resources = read(yaml);
        assertTrue(resources.buckets().isEmpty());
        assertTrue(resources.topics().isEmpty());
    }

    @Test
    void strictProjectFailureIdentifiesFileAndProjectBeforeCreatingResources() throws IOException {
        Path file = Files.writeString(directory.resolve("startup.yaml"),
                "gcs: [{project: unknown-project, name: sample-bucket}]");
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.startupConfigPath()).thenReturn(file.toString());
        ProjectRegistry projects = mock(ProjectRegistry.class);
        when(projects.observe("unknown-project")).thenThrow(GcpException.permissionDenied("Denied"));
        StartupSeeder seeder = new StartupSeeder(config, projects, new ServiceRegistry(), null, null);

        IllegalStateException failure = assertThrows(IllegalStateException.class, seeder::seed);
        assertTrue(failure.getMessage().contains(file.toString()));
        assertTrue(failure.getMessage().contains("unknown-project"));
    }

    @Test
    void absentAckDeadlinePreservesPubSubDefault() throws IOException {
        StartupResources resources = read("""
                pubsubTopics:
                  - name: events
                    subscriptions:
                      - name: worker
                """);

        StartupResources.Subscription sub = resources.topics().getFirst().subscriptions().getFirst();
        assertEquals(0, sub.ackDeadlineSeconds());
    }

    @ParameterizedTest
    @CsvSource({
            "10, 10",
            "10s, 10",
            "PT10S, 10",
            "600, 600",
            "600s, 600",
            "10m, 600",
            "PT10M, 600",
            "PT600S, 600"
    })
    void acceptsAckDeadlineBounds(String raw, int expectedSeconds) throws IOException {
        StartupResources resources = read("pubsubTopics: [{name: events, subscriptions: [{name: sub, ackDeadline: "
                + raw + "}]}]");

        StartupResources.Subscription sub = resources.topics().getFirst().subscriptions().getFirst();
        assertEquals(expectedSeconds, sub.ackDeadlineSeconds());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "1s",
            "9",
            "9s",
            "PT9S",
            "601",
            "601s",
            "11m",
            "1h",
            "PT601S",
            "P1D",
            "2147483648",
            "3000000000s",
            "1000000h",
            "9223372036854775807"
    })
    void rejectsOutOfBoundsAndOversizedAckDeadlineBeforeIntConversion(String raw) {
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> read("pubsubTopics: [{name: events, subscriptions: [{name: sub, ackDeadline: " + raw + "}]}]"));

        assertTrue(failure.getMessage().contains("startup.yaml"));
        assertTrue(failure.getMessage().contains("projects/test-project/subscriptions/sub.ackDeadline"));
        assertTrue(failure.getMessage().contains("between 10 and 600 seconds"));
        assertFalse(failure.getMessage().contains("integer overflow"));
        IllegalArgumentException cause = assertInstanceOf(IllegalArgumentException.class, failure.getCause());
        GcpException pubsubError = assertInstanceOf(GcpException.class, cause.getCause());
        assertEquals(Status.Code.INVALID_ARGUMENT, pubsubError.getGrpcCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "99999999999999999999",
            "99999999999999999999s",
            "9999999999999999999h"
    })
    void rejectsAckDeadlineOverflowingLongDuration(String raw) {
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> read("pubsubTopics: [{name: events, subscriptions: [{name: sub, ackDeadline: " + raw + "}]}]"));

        assertTrue(failure.getMessage().contains("startup.yaml"));
        assertTrue(failure.getMessage().contains("projects/test-project/subscriptions/sub.ackDeadline"));
        assertTrue(failure.getMessage().contains("has invalid duration"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"9s", "601s", "3000000000s"})
    void rejectsInvalidAckDeadlineBeforeSeedingAnyResource(String raw) throws IOException {
        Path file = Files.writeString(directory.resolve("startup.yaml"), """
                gcs:
                  - name: sample-bucket
                pubsubTopics:
                  - name: events
                    subscriptions:
                      - name: worker
                        ackDeadline: %s
                """.formatted(raw));
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.startupConfigPath()).thenReturn(file.toString());
        when(config.defaultProjectId()).thenReturn("test-project");
        ProjectRegistry projects = mock(ProjectRegistry.class);
        StartupSeeder seeder = new StartupSeeder(config, projects, new ServiceRegistry(), null, null);

        IllegalStateException failure = assertThrows(IllegalStateException.class, seeder::seed);
        assertTrue(failure.getMessage().contains(file.toString()));
        assertTrue(failure.getMessage().contains("projects/test-project/subscriptions/worker.ackDeadline"));
        assertTrue(failure.getMessage().contains("between 10 and 600 seconds"));
        verifyNoInteractions(projects);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "null",
            "~",
            "Null",
            "NULL",
            "---\nnull\n",
            "---\n~\n",
            "!!null",
            "!!null ''",
            "''",
            "\"\"",
            "&anchor",
            "[]",
            "just a string",
            "123",
            "---\n---\n",
            "---\n# comment\n---\n",
            "gcs: []\n---\n",
            "# comment\ngcs: [",
            "%YAML 1.1\ngcs: []\n",
            "%YAML 9.9\n---\n",
            ": invalid",
            "\t\n",
            "\tbad: indent",
            "gcs: [",
            "gcs: {}",
            "gcs: []\ngcs: []",
            "gcs: []\nGCS: []",
            "buckets: []",
            "gcs: [{name: bucket, label: value}]",
            "gcs: [{name: bucket, labels: [broken]}]",
            "gcs: [{name: bucket}, {name: 'gs://bucket', project: other}]",
            "pubsubTopics: [{name: events}, {name: projects/test-project/topics/events}]",
            "pubsubTopics: [{name: a, subscriptions: [{name: sub}]}, {name: b, subscriptions: [{name: sub}]}]",
            "pubsubTopics: [{name: events, subscriptions: [{name: sub, project: other}]}]",
            "pubsubTopics: [{name: events, subscriptions: [{name: projects/other/subscriptions/sub}]}]",
            "pubsubTopics: [{name: events, subscriptions: [{name: sub, ackDeadline: later}]}]",
            "pubsubTopics: [{name: events, subscriptions: [{name: sub, ackDeadline: 0}]}]",
            "pubsubTopics: [{name: events, subscriptions: [{name: sub, ackDeadline: 0s}]}]",
            "pubsubTopics: [{name: events, subscriptions: [{name: sub, ackDeadline: PT0S}]}]",
            "pubsubTopics: [{name: events, subscriptions: [{name: sub, ackDeadline: -10s}]}]",
            "pubsubTopics: [{name: events, subscriptions: [{name: sub, ackDeadline: -PT10S}]}]",
            "pubsubTopics: [{name: events, subscriptions: [{name: sub, ackDeadline: PT0.5S}]}]",
            "pubsubTopics: [{name: events, subscriptions: [{name: sub, retentionDeadline: -1h}]}]",
            "pubsubTopics: [{name: events, subscriptions: [{name: sub, ackDeadline: 30s, ackDeadlineSeconds: 20}]}]"
    })
    void rejectsInvalidStartupFile(String yaml) {
        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> read(yaml));
        assertTrue(failure.getMessage().contains("startup.yaml"));
    }
}
