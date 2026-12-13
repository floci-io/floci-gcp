package io.floci.gcp.lifecycle.startup;

import io.floci.core.storage.StorageFactory;
import io.floci.core.storage.StorageSettings;
import io.floci.core.storage.WalDialect;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.ProjectNumbers;
import io.floci.gcp.core.common.ProjectRecord;
import io.floci.gcp.core.common.ProjectRegistry;
import io.floci.gcp.core.common.ServiceDescriptor;
import io.floci.gcp.core.common.ServiceRegistry;
import io.floci.gcp.services.gcs.GcsService;
import io.floci.gcp.services.pubsub.PubSubService;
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
import static org.mockito.Mockito.mock;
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
