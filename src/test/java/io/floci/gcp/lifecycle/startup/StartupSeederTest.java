package io.floci.gcp.lifecycle.startup;

import io.floci.core.storage.StorageFactory;
import io.floci.core.storage.StorageSettings;
import io.floci.core.storage.WalDialect;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.ProjectNumbers;
import io.floci.gcp.core.common.ProjectRecord;
import io.floci.gcp.core.common.ProjectRegistry;
import io.floci.gcp.core.common.ServiceDescriptor;
import io.floci.gcp.core.common.ServiceRegistry;
import io.floci.gcp.services.gcs.GcsService;
import io.floci.gcp.services.gcs.model.GcsBucket;
import io.floci.gcp.services.pubsub.PubSubService;
import io.floci.gcp.services.pubsub.model.StoredSubscription;
import io.floci.gcp.services.pubsub.model.StoredTopic;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class StartupSeederTest {

    @TempDir
    Path directory;

    @Test
    void rejectsDuplicateTopicAcrossDefaultProjectIdAndNumberBeforeAnySideEffects() throws IOException {
        String defaultProjectNumber = ProjectNumbers.of("test-project");
        Path file = writeStartup("""
                gcs:
                  - project: other-project
                    name: sample-bucket
                pubsubTopics:
                  - name: events
                  - project: "%s"
                    name: events
                """.formatted(defaultProjectNumber));
        ProjectRegistry projects = projectRegistry("test-project", false);
        Instance<GcsService> gcsInstance = mockInstance(mock(GcsService.class));
        Instance<PubSubService> pubsubInstance = mockInstance(mock(PubSubService.class));
        StartupSeeder seeder = new StartupSeeder(startupConfig(file, "test-project"), projects,
                serviceRegistry(true, true), gcsInstance, pubsubInstance);

        IllegalStateException failure = assertThrows(IllegalStateException.class, seeder::seed);

        assertTrue(failure.getMessage().contains(file.toString()));
        assertTrue(failure.getMessage().contains("projects/test-project/topics/events"));
        verifyNoInteractions(gcsInstance, pubsubInstance);
        assertTrue(projects.find("other-project").isEmpty());
    }

    @Test
    void rejectsDuplicateTopicAcrossRegisteredProjectNumberThenIdBeforeAnySideEffects() throws IOException {
        ProjectRegistry projects = projectRegistry("test-project", true);
        registerProject(projects, "alpha-project");
        String alphaNumber = ProjectNumbers.of("alpha-project");
        Path file = writeStartup("""
                gcs:
                  - project: test-project
                    name: sample-bucket
                pubsubTopics:
                  - project: "%s"
                    name: events
                  - project: alpha-project
                    name: events
                """.formatted(alphaNumber));
        Instance<GcsService> gcsInstance = mockInstance(mock(GcsService.class));
        Instance<PubSubService> pubsubInstance = mockInstance(mock(PubSubService.class));
        StartupSeeder seeder = new StartupSeeder(startupConfig(file, "test-project"), projects,
                serviceRegistry(true, true), gcsInstance, pubsubInstance);

        IllegalStateException failure = assertThrows(IllegalStateException.class, seeder::seed);

        assertTrue(failure.getMessage().contains(file.toString()));
        assertTrue(failure.getMessage().contains("projects/alpha-project/topics/events"));
        verifyNoInteractions(gcsInstance, pubsubInstance);
    }

    @Test
    void rejectsSameSubscriptionOnDifferentTopicsAcrossProjectIdAndNumberBeforeAnySideEffects() throws IOException {
        String defaultProjectNumber = ProjectNumbers.of("test-project");
        Path file = writeStartup("""
                gcs:
                  - project: untouched-project
                    name: sample-bucket
                pubsubTopics:
                  - project: test-project
                    name: topic-a
                    subscriptions:
                      - name: shared-worker
                  - project: "%s"
                    name: topic-b
                    subscriptions:
                      - name: shared-worker
                """.formatted(defaultProjectNumber));
        ProjectRegistry projects = projectRegistry("test-project", false);
        Instance<GcsService> gcsInstance = mockInstance(mock(GcsService.class));
        Instance<PubSubService> pubsubInstance = mockInstance(mock(PubSubService.class));
        StartupSeeder seeder = new StartupSeeder(startupConfig(file, "test-project"), projects,
                serviceRegistry(true, true), gcsInstance, pubsubInstance);

        IllegalStateException failure = assertThrows(IllegalStateException.class, seeder::seed);

        assertTrue(failure.getMessage().contains(file.toString()));
        assertTrue(failure.getMessage().contains("projects/test-project/subscriptions/shared-worker"));
        verifyNoInteractions(gcsInstance, pubsubInstance);
        assertTrue(projects.find("untouched-project").isEmpty());
    }

    @Test
    void rejectsDuplicateSubscriptionForNewlyDeclaredProjectAndItsNumberBeforeAnySideEffects() throws IOException {
        String freshNumber = ProjectNumbers.of("fresh-project");
        Path file = writeStartup("""
                gcs:
                  - project: fresh-project
                    name: fresh-bucket
                pubsubTopics:
                  - project: fresh-project
                    name: topic-a
                    subscriptions:
                      - name: worker
                  - project: "%s"
                    name: topic-b
                    subscriptions:
                      - name: worker
                """.formatted(freshNumber));
        ProjectRegistry projects = projectRegistry("test-project", false);
        Instance<GcsService> gcsInstance = mockInstance(mock(GcsService.class));
        Instance<PubSubService> pubsubInstance = mockInstance(mock(PubSubService.class));
        StartupSeeder seeder = new StartupSeeder(startupConfig(file, "test-project"), projects,
                serviceRegistry(true, true), gcsInstance, pubsubInstance);

        IllegalStateException failure = assertThrows(IllegalStateException.class, seeder::seed);

        assertTrue(failure.getMessage().contains(file.toString()));
        assertTrue(failure.getMessage().contains("projects/fresh-project/subscriptions/worker"));
        verifyNoInteractions(gcsInstance, pubsubInstance);
        assertTrue(projects.find("fresh-project").isEmpty());
    }

    @Test
    void allowsSameTopicAndSubscriptionNamesAcrossDistinctProjects() throws IOException {
        ProjectRegistry projects = projectRegistry("test-project", false);
        registerProject(projects, "alpha-project");
        registerProject(projects, "beta-project");
        String betaNumber = ProjectNumbers.of("beta-project");
        Path file = writeStartup("""
                pubsubTopics:
                  - project: alpha-project
                    name: events
                    subscriptions:
                      - name: worker
                  - project: "%s"
                    name: events
                    subscriptions:
                      - name: worker
                """.formatted(betaNumber));
        GcsService gcsService = mock(GcsService.class);
        PubSubService pubsubService = mock(PubSubService.class);
        StartupSeeder seeder = new StartupSeeder(startupConfig(file, "test-project"), projects,
                serviceRegistry(true, true), mockInstance(gcsService), mockInstance(pubsubService));

        seeder.seed();

        verify(pubsubService).createTopic("projects/alpha-project/topics/events", Map.of(), null);
        verify(pubsubService).createSubscription("projects/alpha-project/subscriptions/worker",
                "projects/alpha-project/topics/events", 0, Map.of(), false,
                null, null, null, null, null, null, null, 0, false, false);
        verify(pubsubService).createTopic("projects/beta-project/topics/events", Map.of(), null);
        verify(pubsubService).createSubscription("projects/beta-project/subscriptions/worker",
                "projects/beta-project/topics/events", 0, Map.of(), false,
                null, null, null, null, null, null, null, 0, false, false);
        verifyNoInteractions(gcsService);
    }

    @Test
    void allowsDistinctTopicsAndSubscriptionsForSameProjectAcrossIdAndNumber() throws IOException {
        String defaultProjectNumber = ProjectNumbers.of("test-project");
        Path file = writeStartup("""
                pubsubTopics:
                  - project: test-project
                    name: topic-a
                    subscriptions:
                      - name: sub-a
                  - project: "%s"
                    name: topic-b
                    subscriptions:
                      - name: sub-b
                """.formatted(defaultProjectNumber));
        ProjectRegistry projects = projectRegistry("test-project", false);
        GcsService gcsService = mock(GcsService.class);
        PubSubService pubsubService = mock(PubSubService.class);
        StartupSeeder seeder = new StartupSeeder(startupConfig(file, "test-project"), projects,
                serviceRegistry(true, true), mockInstance(gcsService), mockInstance(pubsubService));

        seeder.seed();

        verify(pubsubService).createTopic("projects/test-project/topics/topic-a", Map.of(), null);
        verify(pubsubService).createSubscription("projects/test-project/subscriptions/sub-a",
                "projects/test-project/topics/topic-a", 0, Map.of(), false,
                null, null, null, null, null, null, null, 0, false, false);
        verify(pubsubService).createTopic("projects/test-project/topics/topic-b", Map.of(), null);
        verify(pubsubService).createSubscription("projects/test-project/subscriptions/sub-b",
                "projects/test-project/topics/topic-b", 0, Map.of(), false,
                null, null, null, null, null, null, null, 0, false, false);
        verifyNoInteractions(gcsService);
    }

    @Test
    void preservesStrictUnknownProjectRejectionForUnknownIdAndNumber() throws IOException {
        String unknownNumber = ProjectNumbers.of("unknown-project");
        Path file = writeStartup("""
                pubsubTopics:
                  - project: unknown-project
                    name: events
                  - project: "%s"
                    name: events
                """.formatted(unknownNumber));
        ProjectRegistry projects = projectRegistry("test-project", true);
        Instance<GcsService> gcsInstance = mockInstance(mock(GcsService.class));
        Instance<PubSubService> pubsubInstance = mockInstance(mock(PubSubService.class));
        StartupSeeder seeder = new StartupSeeder(startupConfig(file, "test-project"), projects,
                serviceRegistry(true, true), gcsInstance, pubsubInstance);

        IllegalStateException failure = assertThrows(IllegalStateException.class, seeder::seed);

        assertTrue(failure.getMessage().contains(file.toString()));
        assertTrue(failure.getMessage().contains("unknown-project"));
        assertTrue(failure.getMessage().contains("strict project mode"));
        verifyNoInteractions(gcsInstance, pubsubInstance);
    }

    @Test
    void preservesStrictUnknownProjectRejectionForUnknownProjectNumber() throws IOException {
        Path file = writeStartup("""
                pubsubTopics:
                  - project: "999999999999"
                    name: events
                """);
        ProjectRegistry projects = projectRegistry("test-project", true);
        Instance<GcsService> gcsInstance = mockInstance(mock(GcsService.class));
        Instance<PubSubService> pubsubInstance = mockInstance(mock(PubSubService.class));
        StartupSeeder seeder = new StartupSeeder(startupConfig(file, "test-project"), projects,
                serviceRegistry(true, true), gcsInstance, pubsubInstance);

        IllegalStateException failure = assertThrows(IllegalStateException.class, seeder::seed);

        assertTrue(failure.getMessage().contains(file.toString()));
        assertTrue(failure.getMessage().contains("999999999999"));
        assertTrue(failure.getMessage().contains("strict project mode"));
        verifyNoInteractions(gcsInstance, pubsubInstance);
    }

    @Test
    void preservesNonStrictUnknownProjectNumberAlongsideKnownProject() throws IOException {
        Path file = writeStartup("""
                pubsubTopics:
                  - project: test-project
                    name: events
                    subscriptions:
                      - name: worker
                  - project: "999999999999"
                    name: events
                    subscriptions:
                      - name: worker
                """);
        ProjectRegistry projects = projectRegistry("test-project", false);
        GcsService gcsService = mock(GcsService.class);
        PubSubService pubsubService = mock(PubSubService.class);
        StartupSeeder seeder = new StartupSeeder(startupConfig(file, "test-project"), projects,
                serviceRegistry(true, true), mockInstance(gcsService), mockInstance(pubsubService));

        seeder.seed();

        verify(pubsubService).createTopic("projects/test-project/topics/events", Map.of(), null);
        verify(pubsubService).createSubscription("projects/test-project/subscriptions/worker",
                "projects/test-project/topics/events", 0, Map.of(), false,
                null, null, null, null, null, null, null, 0, false, false);
        verify(pubsubService).createTopic("projects/999999999999/topics/events", Map.of(), null);
        verify(pubsubService).createSubscription("projects/999999999999/subscriptions/worker",
                "projects/999999999999/topics/events", 0, Map.of(), false,
                null, null, null, null, null, null, null, 0, false, false);
        assertTrue(projects.find("999999999999").isEmpty());
        verifyNoInteractions(gcsService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   \n  \n", "# comment only\n", "---\n# comment\n"})
    void emptyOrCommentOnlyStartupFileIsNoOpWithoutSideEffects(String yaml) throws IOException {
        Path file = writeStartup(yaml);
        ProjectRegistry projects = mock(ProjectRegistry.class);
        ServiceRegistry services = mock(ServiceRegistry.class);
        Instance<GcsService> gcsInstance = mockInstance(mock(GcsService.class));
        Instance<PubSubService> pubsubInstance = mockInstance(mock(PubSubService.class));
        StartupSeeder seeder = new StartupSeeder(startupConfig(file, "test-project"), projects,
                services, gcsInstance, pubsubInstance);

        seeder.seed();

        verifyNoInteractions(projects, services, gcsInstance, pubsubInstance);
    }

    @Test
    void skipsDisabledGcsWithoutProjectOrServiceSideEffectsWhileSeedingEnabledPubSub() throws IOException {
        Path file = writeStartup("""
                gcs:
                  - project: disabled-gcs-project
                    name: disabled-bucket
                pubsubTopics:
                  - project: pubsub-project
                    name: events
                    subscriptions:
                      - name: worker
                """);
        ProjectRegistry projects = projectRegistry("test-project", false);
        Instance<GcsService> gcsInstance = mockInstance(mock(GcsService.class));
        PubSubService pubsubService = mock(PubSubService.class);
        StartupSeeder seeder = new StartupSeeder(startupConfig(file, "test-project"), projects,
                serviceRegistry(false, true), gcsInstance, mockInstance(pubsubService));

        seeder.seed();

        verifyNoInteractions(gcsInstance);
        assertTrue(projects.find("disabled-gcs-project").isEmpty());
        assertTrue(projects.find("pubsub-project").isPresent());
        verify(pubsubService).createTopic("projects/pubsub-project/topics/events", Map.of(), null);
        verify(pubsubService).createSubscription("projects/pubsub-project/subscriptions/worker",
                "projects/pubsub-project/topics/events", 0, Map.of(), false,
                null, null, null, null, null, null, null, 0, false, false);
    }

    @Test
    void skipsDisabledPubSubWithoutProjectOrServiceSideEffectsWhileSeedingEnabledGcs() throws IOException {
        String defaultProjectNumber = ProjectNumbers.of("test-project");
        Path file = writeStartup("""
                gcs:
                  - project: gcs-project
                    name: sample-bucket
                pubsubTopics:
                  - project: disabled-pubsub-project
                    name: events
                  - project: test-project
                    name: duplicate-when-enabled
                  - project: "%s"
                    name: duplicate-when-enabled
                """.formatted(defaultProjectNumber));
        ProjectRegistry projects = projectRegistry("test-project", false);
        GcsService gcsService = mock(GcsService.class);
        Instance<PubSubService> pubsubInstance = mockInstance(mock(PubSubService.class));
        StartupSeeder seeder = new StartupSeeder(startupConfig(file, "test-project"), projects,
                serviceRegistry(true, false), mockInstance(gcsService), pubsubInstance);

        seeder.seed();

        verifyNoInteractions(pubsubInstance);
        assertTrue(projects.find("disabled-pubsub-project").isEmpty());
        assertTrue(projects.find("gcs-project").isPresent());
        verify(gcsService).createBucket("sample-bucket", "gcs-project", "http://localhost:4588", Map.of());
    }

    @Test
    void skipsBothServicesWhenBothDisabledWithoutProjectOrServiceSideEffects() throws IOException {
        Path file = writeStartup("""
                gcs:
                  - project: disabled-gcs-project
                    name: sample-bucket
                pubsubTopics:
                  - project: disabled-pubsub-project
                    name: events
                """);
        ProjectRegistry projects = mock(ProjectRegistry.class);
        Instance<GcsService> gcsInstance = mockInstance(mock(GcsService.class));
        Instance<PubSubService> pubsubInstance = mockInstance(mock(PubSubService.class));
        StartupSeeder seeder = new StartupSeeder(startupConfig(file, "test-project"), projects,
                serviceRegistry(false, false), gcsInstance, pubsubInstance);

        seeder.seed();

        verifyNoInteractions(projects, gcsInstance, pubsubInstance);
    }

    @Test
    void ignoresUnknownProjectForDisabledGcsInStrictProjectMode() throws IOException {
        Path file = writeStartup("""
                gcs:
                  - project: unknown-gcs-project
                    name: disabled-bucket
                pubsubTopics:
                  - project: test-project
                    name: events
                """);
        ProjectRegistry projects = projectRegistry("test-project", true);
        Instance<GcsService> gcsInstance = mockInstance(mock(GcsService.class));
        PubSubService pubsubService = mock(PubSubService.class);
        StartupSeeder seeder = new StartupSeeder(startupConfig(file, "test-project"), projects,
                serviceRegistry(false, true), gcsInstance, mockInstance(pubsubService));

        seeder.seed();

        verifyNoInteractions(gcsInstance);
        verify(pubsubService).createTopic("projects/test-project/topics/events", Map.of(), null);
    }

    @Test
    void ignoresUnknownProjectForDisabledPubSubInStrictProjectMode() throws IOException {
        Path file = writeStartup("""
                gcs:
                  - project: test-project
                    name: sample-bucket
                pubsubTopics:
                  - project: unknown-pubsub-project
                    name: events
                """);
        ProjectRegistry projects = projectRegistry("test-project", true);
        GcsService gcsService = mock(GcsService.class);
        Instance<PubSubService> pubsubInstance = mockInstance(mock(PubSubService.class));
        StartupSeeder seeder = new StartupSeeder(startupConfig(file, "test-project"), projects,
                serviceRegistry(true, false), mockInstance(gcsService), pubsubInstance);

        seeder.seed();

        verifyNoInteractions(pubsubInstance);
        verify(gcsService).createBucket("sample-bucket", "test-project", "http://localhost:4588", Map.of());
    }

    @Test
    void preservesCanonicalDuplicateValidationForEnabledPubSubWhenGcsDisabledBeforeWrites() throws IOException {
        String freshNumber = ProjectNumbers.of("fresh-project");
        Path file = writeStartup("""
                gcs:
                  - project: disabled-gcs-project
                    name: disabled-bucket
                pubsubTopics:
                  - project: fresh-project
                    name: topic-a
                    subscriptions:
                      - name: worker
                  - project: "%s"
                    name: topic-b
                    subscriptions:
                      - name: worker
                """.formatted(freshNumber));
        ProjectRegistry projects = projectRegistry("test-project", false);
        Instance<GcsService> gcsInstance = mockInstance(mock(GcsService.class));
        Instance<PubSubService> pubsubInstance = mockInstance(mock(PubSubService.class));
        StartupSeeder seeder = new StartupSeeder(startupConfig(file, "test-project"), projects,
                serviceRegistry(false, true), gcsInstance, pubsubInstance);

        IllegalStateException failure = assertThrows(IllegalStateException.class, seeder::seed);

        assertTrue(failure.getMessage().contains(file.toString()));
        assertTrue(failure.getMessage().contains("projects/fresh-project/subscriptions/worker"));
        verifyNoInteractions(gcsInstance, pubsubInstance);
        assertTrue(projects.find("disabled-gcs-project").isEmpty());
        assertTrue(projects.find("fresh-project").isEmpty());
    }

    @Test
    void disabledGcsBucketDoesNotCreateImplicitProjectAliasForEnabledPubSub() throws IOException {
        String disabledGcsNumber = ProjectNumbers.of("disabled-gcs-project");
        Path file = writeStartup("""
                gcs:
                  - project: disabled-gcs-project
                    name: disabled-bucket
                pubsubTopics:
                  - project: "%s"
                    name: events
                """.formatted(disabledGcsNumber));
        ProjectRegistry projects = projectRegistry("test-project", false);
        Instance<GcsService> gcsInstance = mockInstance(mock(GcsService.class));
        PubSubService pubsubService = mock(PubSubService.class);
        StartupSeeder seeder = new StartupSeeder(startupConfig(file, "test-project"), projects,
                serviceRegistry(false, true), gcsInstance, mockInstance(pubsubService));

        seeder.seed();

        verifyNoInteractions(gcsInstance);
        verify(pubsubService).createTopic("projects/" + disabledGcsNumber + "/topics/events", Map.of(), null);
        assertTrue(projects.find("disabled-gcs-project").isEmpty());
    }

    @Test
    void preservesExistingBucketWithMatchingProjectAndDifferingMutableSettings() throws IOException {
        Path file = writeStartup("""
                gcs:
                  - project: alpha-project
                    name: sample-bucket
                    labels: {env: dev}
                    location: EU
                    storageClass: NEARLINE
                """);
        ProjectRegistry projects = projectRegistry("test-project", false);
        registerProject(projects, "alpha-project");
        GcsService gcsService = mock(GcsService.class);
        when(gcsService.getBucket("sample-bucket")).thenReturn(bucket("sample-bucket", "alpha-project"));
        Instance<PubSubService> pubsubInstance = mockInstance(mock(PubSubService.class));
        StartupSeeder seeder = new StartupSeeder(startupConfig(file, "test-project"), projects,
                serviceRegistry(true, true), mockInstance(gcsService), pubsubInstance);

        seeder.seed();

        verify(gcsService, never()).createBucket(anyString(), anyString(), anyString(), any());
        verifyNoInteractions(pubsubInstance);
    }

    @Test
    void preservesExistingBucketsAcrossProjectIdAndProjectNumberCanonicalization() throws IOException {
        ProjectRegistry projects = projectRegistry("test-project", false);
        registerProject(projects, "alpha-project");
        registerProject(projects, "beta-project");
        String alphaNumber = ProjectNumbers.of("alpha-project");
        String betaNumber = ProjectNumbers.of("beta-project");
        String defaultNumber = ProjectNumbers.of("test-project");
        Path file = writeStartup("""
                gcs:
                  - project: "%s"
                    name: alpha-bucket
                    labels: {env: updated}
                  - project: beta-project
                    name: beta-bucket
                    labels: {env: updated}
                  - project: "%s"
                    name: default-bucket
                """.formatted(alphaNumber, defaultNumber));
        GcsService gcsService = mock(GcsService.class);
        when(gcsService.getBucket("alpha-bucket")).thenReturn(bucket("alpha-bucket", "alpha-project"));
        when(gcsService.getBucket("beta-bucket")).thenReturn(bucket("beta-bucket", betaNumber));
        when(gcsService.getBucket("default-bucket")).thenReturn(bucket("default-bucket", "test-project"));
        Instance<PubSubService> pubsubInstance = mockInstance(mock(PubSubService.class));
        StartupSeeder seeder = new StartupSeeder(startupConfig(file, "test-project"), projects,
                serviceRegistry(true, true), mockInstance(gcsService), pubsubInstance);

        seeder.seed();

        verify(gcsService, never()).createBucket(anyString(), anyString(), anyString(), any());
        verifyNoInteractions(pubsubInstance);
    }

    @Test
    void rejectsExistingBucketFromAnotherProjectBeforeAnyMutations() throws IOException {
        Path file = writeStartup("""
                gcs:
                  - project: untouched-project
                    name: fresh-bucket
                  - project: beta-project
                    name: shared-bucket
                pubsubTopics:
                  - project: untouched-project
                    name: events
                    subscriptions:
                      - name: worker
                """);
        ProjectRegistry projects = projectRegistry("test-project", false);
        registerProject(projects, "alpha-project");
        GcsService gcsService = mock(GcsService.class);
        when(gcsService.getBucket("fresh-bucket")).thenThrow(GcpException.notFound("Bucket not found"));
        when(gcsService.getBucket("shared-bucket")).thenReturn(bucket("shared-bucket", "alpha-project"));
        PubSubService pubsubService = mock(PubSubService.class);
        StartupSeeder seeder = new StartupSeeder(startupConfig(file, "test-project"), projects,
                serviceRegistry(true, true), mockInstance(gcsService), mockInstance(pubsubService));

        IllegalStateException failure = assertThrows(IllegalStateException.class, seeder::seed);

        assertTrue(failure.getMessage().contains(file.toString()));
        assertTrue(failure.getMessage().contains("gs://shared-bucket"));
        assertTrue(failure.getMessage().contains("beta-project"));
        assertTrue(failure.getMessage().contains("alpha-project"));
        verify(gcsService, never()).createBucket(anyString(), anyString(), anyString(), any());
        verifyNoInteractions(pubsubService);
        assertTrue(projects.find("untouched-project").isEmpty());
        assertTrue(projects.find("beta-project").isEmpty());
    }

    @Test
    void rejectsExistingBucketFromAnotherProjectAcrossProjectNumbersBeforeAnyMutations() throws IOException {
        ProjectRegistry projects = projectRegistry("test-project", false);
        registerProject(projects, "alpha-project");
        registerProject(projects, "beta-project");
        String alphaNumber = ProjectNumbers.of("alpha-project");
        String betaNumber = ProjectNumbers.of("beta-project");
        Path file = writeStartup("""
                gcs:
                  - project: untouched-project
                    name: fresh-bucket
                  - project: "%s"
                    name: shared-bucket
                """.formatted(betaNumber));
        GcsService gcsService = mock(GcsService.class);
        when(gcsService.getBucket("fresh-bucket")).thenThrow(GcpException.notFound("Bucket not found"));
        when(gcsService.getBucket("shared-bucket")).thenReturn(bucket("shared-bucket", alphaNumber));
        Instance<PubSubService> pubsubInstance = mockInstance(mock(PubSubService.class));
        StartupSeeder seeder = new StartupSeeder(startupConfig(file, "test-project"), projects,
                serviceRegistry(true, true), mockInstance(gcsService), pubsubInstance);

        IllegalStateException failure = assertThrows(IllegalStateException.class, seeder::seed);

        assertTrue(failure.getMessage().contains(file.toString()));
        assertTrue(failure.getMessage().contains("gs://shared-bucket"));
        assertTrue(failure.getMessage().contains("beta-project"));
        assertTrue(failure.getMessage().contains("alpha-project"));
        verify(gcsService, never()).createBucket(anyString(), anyString(), anyString(), any());
        verifyNoInteractions(pubsubInstance);
        assertTrue(projects.find("untouched-project").isEmpty());
    }

    @Test
    void preservesExistingTopicAndSubscriptionWithDifferingLabelsAndDeadlines() throws IOException {
        ProjectRegistry projects = projectRegistry("test-project", false);
        registerProject(projects, "alpha-project");
        String alphaNumber = ProjectNumbers.of("alpha-project");
        Path file = writeStartup("""
                pubsubTopics:
                  - project: "%s"
                    name: events
                    labels: {env: updated}
                    subscriptions:
                      - name: worker
                        ackDeadline: 60s
                        retentionDeadline: 2h
                        labels: {team: updated}
                """.formatted(alphaNumber));
        GcsService gcsService = mock(GcsService.class);
        PubSubService pubsubService = mock(PubSubService.class);
        StoredTopic existingTopic = new StoredTopic("projects/alpha-project/topics/events");
        existingTopic.setLabels(Map.of("env", "prod"));
        StoredSubscription existingSub = new StoredSubscription(
                "projects/alpha-project/subscriptions/worker",
                "projects/" + alphaNumber + "/topics/events", 20);
        existingSub.setMessageRetentionDuration("1800s");
        existingSub.setLabels(Map.of("team", "core"));
        when(pubsubService.getTopic("projects/alpha-project/topics/events")).thenReturn(existingTopic);
        when(pubsubService.getSubscription("projects/alpha-project/subscriptions/worker")).thenReturn(existingSub);
        StartupSeeder seeder = new StartupSeeder(startupConfig(file, "test-project"), projects,
                serviceRegistry(true, true), mockInstance(gcsService), mockInstance(pubsubService));

        seeder.seed();

        verifyNoInteractions(gcsService);
        verify(pubsubService, never()).createTopic(anyString(), any(), any());
        verify(pubsubService, never()).createSubscription(anyString(), anyString(), anyInt(), any(), anyBoolean(),
                any(), any(), any(), any(), any(), any(), any(), anyInt(), anyBoolean(), anyBoolean());
    }

    @Test
    void keepsStoredTopicAndSubscriptionWithNamesThatPubSubDoesNotAllow() throws IOException {
        Path file = writeStartup("""
                pubsubTopics:
                  - project: test-project
                    name: t1
                    subscriptions:
                      - name: s1
                """);
        String topic = "projects/test-project/topics/t1";
        String subscription = "projects/test-project/subscriptions/s1";
        PubSubService pubsubService = mock(PubSubService.class);
        when(pubsubService.getTopic(topic)).thenReturn(new StoredTopic(topic));
        when(pubsubService.getSubscription(subscription)).thenReturn(new StoredSubscription(subscription, topic, 10));
        StartupSeeder seeder = new StartupSeeder(startupConfig(file, "test-project"),
                projectRegistry("test-project", false), serviceRegistry(true, true),
                mockInstance(mock(GcsService.class)), mockInstance(pubsubService));

        seeder.seed();

        verify(pubsubService).requireTopicName(topic);
        verify(pubsubService).requireSubscriptionName(subscription);
        verify(pubsubService, never()).createTopic(anyString(), any(), any());
    }

    @Test
    void rejectsExistingSubscriptionAttachedToDifferentTopicBeforeAnyMutations() throws IOException {
        ProjectRegistry projects = projectRegistry("test-project", false);
        registerProject(projects, "alpha-project");
        String alphaNumber = ProjectNumbers.of("alpha-project");
        Path file = writeStartup("""
                gcs:
                  - project: untouched-project
                    name: fresh-bucket
                pubsubTopics:
                  - project: "%s"
                    name: topic-b
                    subscriptions:
                      - name: worker
                """.formatted(alphaNumber));
        GcsService gcsService = mock(GcsService.class);
        when(gcsService.getBucket("fresh-bucket")).thenThrow(GcpException.notFound("Bucket not found"));
        PubSubService pubsubService = mock(PubSubService.class);
        StoredSubscription existingSub = new StoredSubscription(
                "projects/alpha-project/subscriptions/worker",
                "projects/alpha-project/topics/topic-a", 30);
        when(pubsubService.getSubscription("projects/alpha-project/subscriptions/worker")).thenReturn(existingSub);
        StartupSeeder seeder = new StartupSeeder(startupConfig(file, "test-project"), projects,
                serviceRegistry(true, true), mockInstance(gcsService), mockInstance(pubsubService));

        IllegalStateException failure = assertThrows(IllegalStateException.class, seeder::seed);

        assertTrue(failure.getMessage().contains(file.toString()));
        assertTrue(failure.getMessage().contains("projects/alpha-project/subscriptions/worker"));
        assertTrue(failure.getMessage().contains("projects/alpha-project/topics/topic-b"));
        assertTrue(failure.getMessage().contains("projects/alpha-project/topics/topic-a"));
        verify(gcsService, never()).createBucket(anyString(), anyString(), anyString(), any());
        verify(pubsubService, never()).createTopic(anyString(), any(), any());
        verify(pubsubService, never()).createSubscription(anyString(), anyString(), anyInt(), any(), anyBoolean(),
                any(), any(), any(), any(), any(), any(), any(), anyInt(), anyBoolean(), anyBoolean());
        assertTrue(projects.find("untouched-project").isEmpty());
    }

    @Test
    void rejectsExistingSubscriptionAttachedToCrossProjectTopicWithSameShortNameBeforeAnyMutations() throws IOException {
        ProjectRegistry projects = projectRegistry("test-project", false);
        registerProject(projects, "alpha-project");
        registerProject(projects, "beta-project");
        String betaNumber = ProjectNumbers.of("beta-project");
        Path file = writeStartup("""
                pubsubTopics:
                  - project: alpha-project
                    name: events
                    subscriptions:
                      - name: worker
                """);
        GcsService gcsService = mock(GcsService.class);
        PubSubService pubsubService = mock(PubSubService.class);
        StoredSubscription existingSub = new StoredSubscription(
                "projects/alpha-project/subscriptions/worker",
                "projects/" + betaNumber + "/topics/events", 10);
        when(pubsubService.getSubscription("projects/alpha-project/subscriptions/worker")).thenReturn(existingSub);
        StartupSeeder seeder = new StartupSeeder(startupConfig(file, "test-project"), projects,
                serviceRegistry(true, true), mockInstance(gcsService), mockInstance(pubsubService));

        IllegalStateException failure = assertThrows(IllegalStateException.class, seeder::seed);

        assertTrue(failure.getMessage().contains("projects/alpha-project/subscriptions/worker"));
        assertTrue(failure.getMessage().contains("projects/alpha-project/topics/events"));
        assertTrue(failure.getMessage().contains("projects/beta-project/topics/events"));
        verifyNoInteractions(gcsService);
        verify(pubsubService, never()).createTopic(anyString(), any(), any());
        verify(pubsubService, never()).createSubscription(anyString(), anyString(), anyInt(), any(), anyBoolean(),
                any(), any(), any(), any(), any(), any(), any(), anyInt(), anyBoolean(), anyBoolean());
    }

    @Test
    void rejectsDetachedExistingSubscriptionBeforeAnyMutations() throws IOException {
        ProjectRegistry projects = projectRegistry("test-project", false);
        Path file = writeStartup("""
                gcs:
                  - project: untouched-project
                    name: fresh-bucket
                pubsubTopics:
                  - project: test-project
                    name: events
                    subscriptions:
                      - name: worker
                """);
        GcsService gcsService = mock(GcsService.class);
        when(gcsService.getBucket("fresh-bucket")).thenThrow(GcpException.notFound("Bucket not found"));
        PubSubService pubsubService = mock(PubSubService.class);
        StoredSubscription existingSub = new StoredSubscription(
                "projects/test-project/subscriptions/worker",
                "projects/test-project/topics/events", 10);
        existingSub.setDetached(true);
        when(pubsubService.getSubscription("projects/test-project/subscriptions/worker")).thenReturn(existingSub);
        StartupSeeder seeder = new StartupSeeder(startupConfig(file, "test-project"), projects,
                serviceRegistry(true, true), mockInstance(gcsService), mockInstance(pubsubService));

        IllegalStateException failure = assertThrows(IllegalStateException.class, seeder::seed);

        assertTrue(failure.getMessage().contains("projects/test-project/subscriptions/worker"));
        assertTrue(failure.getMessage().contains("detached"));
        verify(gcsService, never()).createBucket(anyString(), anyString(), anyString(), any());
        verify(pubsubService, never()).createTopic(anyString(), any(), any());
        verify(pubsubService, never()).createSubscription(anyString(), anyString(), anyInt(), any(), anyBoolean(),
                any(), any(), any(), any(), any(), any(), any(), anyInt(), anyBoolean(), anyBoolean());
        assertTrue(projects.find("untouched-project").isEmpty());
    }

    @Test
    void rejectsExistingSubscriptionOfADeletedTopicBeforeAnyMutations() throws IOException {
        ProjectRegistry projects = projectRegistry("test-project", false);
        Path file = writeStartup("""
                gcs:
                  - project: untouched-project
                    name: fresh-bucket
                pubsubTopics:
                  - project: test-project
                    name: events
                    subscriptions:
                      - name: worker
                """);
        GcsService gcsService = mock(GcsService.class);
        when(gcsService.getBucket("fresh-bucket")).thenThrow(GcpException.notFound("Bucket not found"));
        PubSubService pubsubService = mock(PubSubService.class);
        StoredSubscription existingSub = new StoredSubscription(
                "projects/test-project/subscriptions/worker",
                "projects/test-project/topics/events", 10);
        when(pubsubService.getSubscription("projects/test-project/subscriptions/worker")).thenReturn(existingSub);
        when(pubsubService.servedTopic(existingSub)).thenReturn(PubSubService.DELETED_TOPIC);
        StartupSeeder seeder = new StartupSeeder(startupConfig(file, "test-project"), projects,
                serviceRegistry(true, true), mockInstance(gcsService), mockInstance(pubsubService));

        IllegalStateException failure = assertThrows(IllegalStateException.class, seeder::seed);

        assertTrue(failure.getMessage().contains("projects/test-project/subscriptions/worker"));
        assertTrue(failure.getMessage().contains("the topic of the existing subscription was deleted"));
        verify(gcsService, never()).createBucket(anyString(), anyString(), anyString(), any());
        verify(pubsubService, never()).createTopic(anyString(), any(), any());
        verify(pubsubService, never()).createSubscription(anyString(), anyString(), anyInt(), any(), anyBoolean(),
                any(), any(), any(), any(), any(), any(), any(), anyInt(), anyBoolean(), anyBoolean());
        assertTrue(projects.find("untouched-project").isEmpty());
    }

    @Test
    void rejectsAlreadyExistsRaceForBucketFromAnotherProjectAndAcceptsMatchingProject() throws IOException {
        Path file = writeStartup("""
                gcs:
                  - project: alpha-project
                    name: raced-bucket
                """);
        ProjectRegistry projects = projectRegistry("test-project", false);
        registerProject(projects, "alpha-project");
        registerProject(projects, "beta-project");
        GcsService gcsService = mock(GcsService.class);
        when(gcsService.getBucket("raced-bucket"))
                .thenThrow(GcpException.notFound("Bucket not found"))
                .thenReturn(bucket("raced-bucket", "beta-project"));
        when(gcsService.createBucket("raced-bucket", "alpha-project", "http://localhost:4588", Map.of()))
                .thenThrow(GcpException.alreadyExists("Bucket exists"));
        StartupSeeder seeder = new StartupSeeder(startupConfig(file, "test-project"), projects,
                serviceRegistry(true, true), mockInstance(gcsService), mockInstance(mock(PubSubService.class)));

        IllegalStateException failure = assertThrows(IllegalStateException.class, seeder::seed);

        assertTrue(failure.getMessage().contains("gs://raced-bucket"));
        assertTrue(failure.getMessage().contains("alpha-project"));
        assertTrue(failure.getMessage().contains("beta-project"));

        GcsService matchingGcs = mock(GcsService.class);
        when(matchingGcs.getBucket("raced-bucket"))
                .thenThrow(GcpException.notFound("Bucket not found"))
                .thenReturn(bucket("raced-bucket", ProjectNumbers.of("alpha-project")));
        when(matchingGcs.createBucket("raced-bucket", "alpha-project", "http://localhost:4588", Map.of()))
                .thenThrow(GcpException.alreadyExists("Bucket exists"));
        StartupSeeder matchingSeeder = new StartupSeeder(startupConfig(file, "test-project"), projects,
                serviceRegistry(true, true), mockInstance(matchingGcs), mockInstance(mock(PubSubService.class)));

        matchingSeeder.seed();
    }

    @Test
    void rejectsAlreadyExistsRaceForSubscriptionOnDifferentTopicAndAcceptsMatchingTopic() throws IOException {
        Path file = writeStartup("""
                pubsubTopics:
                  - project: test-project
                    name: topic-b
                    subscriptions:
                      - name: worker
                """);
        ProjectRegistry projects = projectRegistry("test-project", false);
        PubSubService conflictingPubSub = mock(PubSubService.class);
        when(conflictingPubSub.getSubscription("projects/test-project/subscriptions/worker"))
                .thenThrow(GcpException.notFound("Subscription not found"))
                .thenReturn(new StoredSubscription(
                        "projects/test-project/subscriptions/worker",
                        "projects/test-project/topics/topic-a", 10));
        when(conflictingPubSub.createSubscription("projects/test-project/subscriptions/worker",
                "projects/test-project/topics/topic-b", 0, Map.of(), false,
                null, null, null, null, null, null, null, 0, false, false))
                .thenThrow(GcpException.alreadyExists("Subscription exists"));
        StartupSeeder conflictingSeeder = new StartupSeeder(startupConfig(file, "test-project"), projects,
                serviceRegistry(true, true), mockInstance(mock(GcsService.class)), mockInstance(conflictingPubSub));

        IllegalStateException failure = assertThrows(IllegalStateException.class, conflictingSeeder::seed);

        assertTrue(failure.getMessage().contains("projects/test-project/subscriptions/worker"));
        assertTrue(failure.getMessage().contains("projects/test-project/topics/topic-b"));
        assertTrue(failure.getMessage().contains("projects/test-project/topics/topic-a"));

        PubSubService matchingPubSub = mock(PubSubService.class);
        when(matchingPubSub.getSubscription("projects/test-project/subscriptions/worker"))
                .thenThrow(GcpException.notFound("Subscription not found"))
                .thenReturn(new StoredSubscription(
                        "projects/test-project/subscriptions/worker",
                        "projects/" + ProjectNumbers.of("test-project") + "/topics/topic-b", 10));
        when(matchingPubSub.createSubscription("projects/test-project/subscriptions/worker",
                "projects/test-project/topics/topic-b", 0, Map.of(), false,
                null, null, null, null, null, null, null, 0, false, false))
                .thenThrow(GcpException.alreadyExists("Subscription exists"));
        StartupSeeder matchingSeeder = new StartupSeeder(startupConfig(file, "test-project"), projects,
                serviceRegistry(true, true), mockInstance(mock(GcsService.class)), mockInstance(matchingPubSub));

        matchingSeeder.seed();
    }

    @Test
    void canonicalizesProjectNumberDeclaredBeforeImplicitProjectIdInSameStartupFile() throws IOException {
        String freshNumber = ProjectNumbers.of("fresh-project");
        Path file = writeStartup("""
                gcs:
                  - project: "%s"
                    name: fresh-bucket
                pubsubTopics:
                  - project: fresh-project
                    name: events
                """.formatted(freshNumber));
        ProjectRegistry projects = projectRegistry("test-project", false);
        GcsService gcsService = mock(GcsService.class);
        PubSubService pubsubService = mock(PubSubService.class);
        StartupSeeder seeder = new StartupSeeder(startupConfig(file, "test-project"), projects,
                serviceRegistry(true, true), mockInstance(gcsService), mockInstance(pubsubService));

        seeder.seed();

        verify(gcsService).createBucket("fresh-bucket", "fresh-project", "http://localhost:4588", Map.of());
        verify(pubsubService).createTopic("projects/fresh-project/topics/events", Map.of(), null);
        assertTrue(projects.find("fresh-project").isPresent());
    }

    private static GcsBucket bucket(String name, String projectId) {
        GcsBucket bucket = new GcsBucket();
        bucket.setName(name);
        bucket.setProjectId(projectId);
        return bucket;
    }

    private static ServiceRegistry serviceRegistry(boolean gcsEnabled, boolean pubsubEnabled) {
        ServiceRegistry registry = new ServiceRegistry();
        registry.register(ServiceDescriptor.builder("gcs").enabled(gcsEnabled).build());
        registry.register(ServiceDescriptor.builder("pubsub").enabled(pubsubEnabled).build());
        return registry;
    }

    private Path writeStartup(String yaml) throws IOException {
        return Files.writeString(directory.resolve("startup.yaml"), yaml);
    }

    private static EmulatorConfig startupConfig(Path file, String defaultProjectId) {
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.startupConfigPath()).thenReturn(file.toString());
        when(config.defaultProjectId()).thenReturn(defaultProjectId);
        when(config.effectiveBaseUrl()).thenReturn("http://localhost:4588");
        return config;
    }

    private static ProjectRegistry projectRegistry(String defaultProjectId, boolean strict) {
        StorageFactory storageFactory = new StorageFactory(new StorageSettings() {
            @Override
            public String persistentPath() {
                return "";
            }

            @Override
            public String mode() {
                return "memory";
            }

            @Override
            public long walCompactionIntervalMs() {
                return 60_000L;
            }

            @Override
            public WalDialect walDialect() {
                return WalDialect.PUT_DELETE;
            }

            @Override
            public String configPrefix() {
                return "floci-gcp";
            }
        });
        EmulatorConfig registryConfig = mock(EmulatorConfig.class);
        EmulatorConfig.ProjectsConfig projectsConfig = mock(EmulatorConfig.ProjectsConfig.class);
        when(registryConfig.defaultProjectId()).thenReturn(defaultProjectId);
        when(registryConfig.projects()).thenReturn(projectsConfig);
        when(projectsConfig.strict()).thenReturn(strict);
        return new ProjectRegistry(storageFactory, registryConfig);
    }

    private static void registerProject(ProjectRegistry projects, String projectId) {
        ProjectRecord record = new ProjectRecord();
        record.setProjectId(projectId);
        record.setName(projectId);
        projects.createOrAdopt(record);
    }

    @SuppressWarnings("unchecked")
    private static <T> Instance<T> mockInstance(T value) {
        Instance<T> instance = mock(Instance.class);
        when(instance.get()).thenReturn(value);
        return instance;
    }
}
