package io.floci.gcp.services.artifactregistry;

import com.google.devtools.artifactregistry.v1.ListRepositoriesResponse;
import com.google.devtools.artifactregistry.v1.Repository;
import com.google.devtools.artifactregistry.v1.Repository.VulnerabilityScanningConfig.EnablementConfig;
import com.google.devtools.artifactregistry.v1.Repository.VulnerabilityScanningConfig.EnablementState;
import com.google.iam.v1.Binding;
import com.google.iam.v1.Policy;
import com.google.iam.v1.SetIamPolicyRequest;
import com.google.longrunning.Operation;
import com.google.protobuf.Any;
import com.google.protobuf.Message;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.LocationCatalog;
import io.floci.gcp.services.iam.IamPolicyCodec;
import io.floci.gcp.services.iam.IamService;
import io.floci.gcp.services.iam.IamServices;
import io.floci.gcp.services.iam.model.StoredPolicy;
import io.floci.gcp.services.operations.LongRunningOperationsService;
import io.floci.gcp.testing.Gate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ArtifactRegistryServiceTest {

    private static final String PARENT = "projects/p1/locations/us-central1";
    private static final String APP = PARENT + "/repositories/app";
    private static final String DOCKER = """
            {"format":"DOCKER","description":"one","labels":{"env":"test"},"dockerConfig":{"immutableTags":true},
             "kmsKeyName":"projects/p1/locations/us-central1/keyRings/r/cryptoKeys/k"}""";

    private static final SetIamPolicyRequest READER = SetIamPolicyRequest.newBuilder()
            .setPolicy(Policy.newBuilder().addBindings(Binding.newBuilder()
                    .setRole("roles/artifactregistry.reader").addMembers("user:a@example.com")))
            .build();

    private ArtifactRegistryService service;

    @BeforeEach
    void setUp() {
        service = service(new InMemoryStorage<>());
    }

    @Test
    void createSetsTheModeAndOutputOnlyFieldsWhateverTheRequestSends() {
        service.createRepository("p1", "us-central1", "app", """
                {"name":"other","format":"DOCKER","registryUri":"mine","sizeBytes":"5",
                 "createTime":"2001-01-01T00:00:00Z",
                 "vulnerabilityScanningConfig":{"enablementConfig":"INHERITED",
                                                "enablementState":"SCANNING_ACTIVE"}}""");

        Repository repository = service.getRepository(APP);
        assertEquals(APP, repository.getName());
        assertEquals(Repository.Mode.STANDARD_REPOSITORY, repository.getMode());
        assertEquals("us-central1-docker.pkg.dev/p1/app", repository.getRegistryUri());
        assertEquals(0, repository.getSizeBytes());
        assertTrue(repository.getCreateTime().getSeconds() > 1_700_000_000);
        assertEquals(EnablementConfig.INHERITED, repository.getVulnerabilityScanningConfig().getEnablementConfig());
        assertEquals(EnablementState.SCANNING_DISABLED,
                repository.getVulnerabilityScanningConfig().getEnablementState());
    }

    @Test
    void updateChangesOnlyTheMaskedFields() {
        service.createRepository("p1", "us-central1", "app", DOCKER);
        Repository before = service.getRepository(APP);

        Repository answered = service.updateRepository(APP, """
                {"description":"ignored","dockerConfig":{"immutableTags":false},
                 "vulnerabilityScanningConfig":{"enablementConfig":"DISABLED","enablementState":"SCANNING_ACTIVE"}}""",
                "dockerConfig.immutableTags,vulnerabilityScanningConfig,labels");

        assertEquals("", answered.getRegistryUri());
        Repository after = service.getRepository(APP);
        assertEquals("one", after.getDescription());
        assertEquals(Map.of(), after.getLabelsMap());
        assertFalse(after.getDockerConfig().getImmutableTags());
        assertEquals(EnablementConfig.DISABLED, after.getVulnerabilityScanningConfig().getEnablementConfig());
        assertEquals(EnablementState.SCANNING_DISABLED, after.getVulnerabilityScanningConfig().getEnablementState());
        assertEquals(before.getCreateTime(), after.getCreateTime());
        assertEquals(before.getRegistryUri(), after.getRegistryUri());
    }

    @Test
    void theFieldsFixedAtCreationCannotChange() {
        service.createRepository("p1", "us-central1", "app", DOCKER);
        Repository before = service.getRepository(APP);

        assertStatus("INVALID_ARGUMENT", () -> service.updateRepository(APP, "{\"format\":\"NPM\"}", "format"));
        assertStatus("INVALID_ARGUMENT",
                () -> service.updateRepository(APP, "{\"mode\":\"REMOTE_REPOSITORY\"}", null));
        assertStatus("INVALID_ARGUMENT", () -> service.updateRepository(APP, "{\"kmsKeyName\":\"other\"}", "*"));
        // Values Google has and the published proto classes do not.
        assertStatus("INVALID_ARGUMENT", () -> service.updateRepository(APP, "{\"format\":\"CONDA\"}", "format"));
        assertStatus("INVALID_ARGUMENT",
                () -> service.updateRepository(APP, "{\"mode\":\"AOSS_REPOSITORY\"}", null));
        assertEquals(before, service.getRepository(APP));

        // A client may send back what it read, and a full replacement may leave these fields out.
        service.updateRepository(APP, "{\"format\":\"DOCKER\",\"mode\":\"STANDARD_REPOSITORY\"}", null);
        service.updateRepository(APP, "{\"description\":\"two\"}", "*");
        Repository after = service.getRepository(APP);
        assertEquals("two", after.getDescription());
        assertEquals(Map.of(), after.getLabelsMap());
        assertEquals(before.getFormat(), after.getFormat());
        assertEquals(before.getMode(), after.getMode());
        assertEquals(before.getKmsKeyName(), after.getKmsKeyName());
    }

    @Test
    void anUpdateCannotAddSettingsOfAnotherModeOrFormat() {
        service.createRepository("p1", "us-central1", "app", DOCKER);
        Repository before = service.getRepository(APP);

        for (String setting : List.of("remoteRepositoryConfig", "virtualRepositoryConfig", "mavenConfig")) {
            assertStatus("INVALID_ARGUMENT",
                    () -> service.updateRepository(APP, "{\"" + setting + "\":{}}", setting));
        }
        assertEquals(before, service.getRepository(APP));
    }

    @Test
    void anUnknownMaskPathIsRefused() {
        service.createRepository("p1", "us-central1", "app", DOCKER);
        assertStatus("INVALID_ARGUMENT", () -> service.updateRepository(APP, "{}", "noSuchField"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "{\"format\":\"MAVEN\"}|UNIMPLEMENTED",
            "{\"format\":\"DOCKER\",\"mode\":\"REMOTE_REPOSITORY\"}|UNIMPLEMENTED",
            "{\"format\":\"DOCKER\",\"mode\":\"VIRTUAL_REPOSITORY\"}|UNIMPLEMENTED",
            "{\"format\":\"CONDA\"}|UNIMPLEMENTED",
            "{\"format\":\"DOCKER\",\"mode\":\"AOSS_REPOSITORY\"}|UNIMPLEMENTED",
            "{\"format\":\"DOCKER\",\"mode\":\"VIRTUAL\"}|UNIMPLEMENTED",
            "{}|INVALID_ARGUMENT",
            "{\"format\":\"DOCKER\",\"disallowUnspecifiedMode\":true}|INVALID_ARGUMENT",
            "{\"format\":\"DOCKER\",\"remoteRepositoryConfig\":{\"description\":\"hub\"}}|INVALID_ARGUMENT",
            "{\"format\":\"DOCKER\",\"virtualRepositoryConfig\":{}}|INVALID_ARGUMENT",
            "{\"format\":\"DOCKER\",\"mavenConfig\":{\"versionPolicy\":\"RELEASE\"}}|INVALID_ARGUMENT",
            "{\"format\":\"DOCKER\",\"labels\":{\"Upper\":\"x\"}}|INVALID_ARGUMENT",
            "{\"format\":\"DOCKER\",\"labels\":{\"key\":\"has space\"}}|INVALID_ARGUMENT"})
    void unsupportedAndInvalidRepositoriesAreRefused(String body, String status) {
        assertStatus(status, () -> service.createRepository("p1", "us-central1", "app", body));
        assertStatus("NOT_FOUND", () -> service.getRepository(APP));
    }

    @Test
    void labelsAndCleanupPoliciesHaveLimits() {
        assertStatus("INVALID_ARGUMENT", () -> create("app", "labels", 65, "\"v\""));
        assertStatus("INVALID_ARGUMENT", () -> create("app", "cleanupPolicies", 11, "{\"action\":\"KEEP\"}"));
        assertStatus("INVALID_ARGUMENT", () -> service.createRepository("p1", "us-central1", "app",
                "{\"format\":\"DOCKER\",\"cleanupPolicies\":{\"" + "k".repeat(128) + "\":{}}}"));
        create("labels", "labels", 64, "\"v\"");
        create("policies", "cleanupPolicies", 10, "{\"action\":\"KEEP\"}");
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "App", "1app", "app-", "my_app", "my.app", "gcr.io"})
    void invalidRepositoryIdsAreRefused(String id) {
        assertStatus("INVALID_ARGUMENT", () -> service.createRepository("p1", "us-central1", id, DOCKER));
    }

    @Test
    void repositoryIdsHaveAtMost63Characters() {
        service.createRepository("p1", "us-central1", "a".repeat(63), DOCKER);
        assertStatus("INVALID_ARGUMENT",
                () -> service.createRepository("p1", "us-central1", "a".repeat(64), DOCKER));
    }

    @Test
    void gcrRepositoriesAreAllowedInTheirMultiRegion() {
        service.createRepository("p1", "us", "gcr.io", DOCKER);
        service.createRepository("p1", "europe", "eu.gcr.io", DOCKER);

        assertEquals("us-docker.pkg.dev/p1/gcr.io",
                service.getRepository("projects/p1/locations/us/repositories/gcr.io").getRegistryUri());
        assertStatus("INVALID_ARGUMENT", () -> service.createRepository("p1", "us", "eu.gcr.io", DOCKER));
    }

    @Test
    void theRegistryUriOfADomainScopedProjectHasNoColon() {
        service.createRepository("example.com:p1", "us-central1", "app", DOCKER);

        assertEquals("us-central1-docker.pkg.dev/example.com/p1/app",
                service.getRepository("projects/example.com:p1/locations/us-central1/repositories/app")
                        .getRegistryUri());
    }

    @Test
    void listsStayInTheirProjectAndLocationAndPageInOrder() {
        for (String id : List.of("c", "a", "b")) {
            service.createRepository("p1", "us-central1", id, DOCKER);
        }
        service.createRepository("p1", "us-central2", "other", DOCKER);
        service.createRepository("p12", "us-central1", "other", DOCKER);

        ListRepositoriesResponse first = service.listRepositories("p1", "us-central1", 2, null, null, null);
        assertEquals(List.of("a", "b"), ids(first));
        assertEquals("us-central1-docker.pkg.dev/p1/a", first.getRepositories(0).getRegistryUri());
        ListRepositoriesResponse second =
                service.listRepositories("p1", "us-central1", 2, first.getNextPageToken(), null, "name");
        assertEquals(List.of("c"), ids(second));
        assertEquals("", second.getNextPageToken());
    }

    @Test
    void listsFilterByNameAndRefuseWhatTheyCannotApply() {
        for (String id : List.of("my-app", "my-lib", "web")) {
            service.createRepository("p1", "us-central1", id, DOCKER);
        }

        assertEquals(List.of("web"), filtered("name=\"" + PARENT + "/repositories/web\""));
        assertEquals(List.of("my-app", "my-lib"), filtered("name = \"" + PARENT + "/repositories/MY-*\""));
        assertEquals(List.of("my-lib"), filtered("name=\"*lib\""));
        assertEquals(List.of(), filtered("name=\"web\""));
        // A pattern character of the filter is matched as itself.
        assertEquals(List.of(), filtered("name=\"" + PARENT + "/repositories/we.\""));
        // The parts around a wildcard cannot share characters.
        assertEquals(List.of("my-app"), filtered("name=\"*/my*-*app\""));
        assertEquals(List.of(), filtered("name=\"*/my-app*app\""));
        assertStatus("INVALID_ARGUMENT", () -> filtered("format=DOCKER"));
        assertStatus("INVALID_ARGUMENT",
                () -> service.listRepositories("p1", "us-central1", 0, null, null, "create_time"));
    }

    @Test
    void aFilterWithManyWildcardsCannotStallTheRequest() {
        service.createRepository("p1", "us-central1", "a".repeat(63), DOCKER);
        String wildcards = "*a".repeat(30);

        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
            assertEquals(List.of("a".repeat(63)), filtered("name=\"" + wildcards + "*\""));
            assertEquals(List.of(), filtered("name=\"" + wildcards + "*b\""));
        });
    }

    @Test
    void ofTwoConcurrentCreatesOneFails() throws Exception {
        Gate gate = new Gate();
        service = service(new InMemoryStorage<>() {
            @Override
            public void put(String key, String value) {
                gate.pass();
                super.put(key, value);
            }
        });

        FutureTask<Operation> first =
                new FutureTask<>(() -> service.createRepository("p1", "us-central1", "app", DOCKER));
        FutureTask<Operation> second =
                new FutureTask<>(() -> service.createRepository("p1", "us-central1", "app", "{\"format\":\"DOCKER\"}"));
        gate.runSecondWhileFirstIsInside(first, second);

        first.get(10, TimeUnit.SECONDS);
        assertFailed("ALREADY_EXISTS", second);
        assertEquals("one", service.getRepository(APP).getDescription());
    }

    @Test
    void anUpdateCannotBringBackARepositoryBeingDeleted() throws Exception {
        Gate gate = new Gate();
        StorageBackend<String, String> repositories = new InMemoryStorage<>() {
            @Override
            public void delete(String key) {
                gate.pass();
                super.delete(key);
            }
        };
        service = service(repositories);
        service.createRepository("p1", "us-central1", "app", DOCKER);

        FutureTask<Operation> delete = new FutureTask<>(() -> service.deleteRepository(APP));
        FutureTask<Repository> update =
                new FutureTask<>(() -> service.updateRepository(APP, "{\"description\":\"two\"}", "description"));
        gate.runSecondWhileFirstIsInside(delete, update);

        delete.get(10, TimeUnit.SECONDS);
        assertFailed("NOT_FOUND", update);
        assertTrue(repositories.isEmpty());
    }

    @Test
    void aPolicyCannotBeSetOnARepositoryBeingDeleted() throws Exception {
        Gate gate = new Gate();
        StorageBackend<String, StoredPolicy> policies = new InMemoryStorage<>();
        service = service(new InMemoryStorage<>() {
            @Override
            public void delete(String key) {
                gate.pass();
                super.delete(key);
            }
        }, policies);
        service.createRepository("p1", "us-central1", "app", DOCKER);

        FutureTask<Operation> delete = new FutureTask<>(() -> service.deleteRepository(APP));
        FutureTask<Policy> write = new FutureTask<>(() -> service.setIamPolicy(APP, READER));
        gate.runSecondWhileFirstIsInside(delete, write);

        delete.get(10, TimeUnit.SECONDS);
        assertFailed("NOT_FOUND", write);
        assertTrue(policies.isEmpty());
    }

    @Test
    void aDeleteRemovesThePolicyBeingSet() throws Exception {
        Gate gate = new Gate();
        StorageBackend<String, StoredPolicy> policies = new InMemoryStorage<>() {
            @Override
            public void put(String key, StoredPolicy value) {
                gate.pass();
                super.put(key, value);
            }
        };
        service = service(new InMemoryStorage<>(), policies);
        service.createRepository("p1", "us-central1", "app", DOCKER);

        FutureTask<Policy> write = new FutureTask<>(() -> service.setIamPolicy(APP, READER));
        FutureTask<Operation> delete = new FutureTask<>(() -> service.deleteRepository(APP));
        gate.runSecondWhileFirstIsInside(write, delete);

        assertEquals(1, write.get(10, TimeUnit.SECONDS).getBindingsCount());
        delete.get(10, TimeUnit.SECONDS);
        assertTrue(policies.isEmpty());
    }

    @Test
    void aNewRepositoryDoesNotGetAPolicyLeftUnderItsName() {
        IamService iam = IamServices.inMemory();
        // As a version without Artifact Registry stored it, with nothing to check the resource.
        iam.setPolicy(APP, IamPolicyCodec.toStoredPolicy(READER.getPolicy()));
        service = service(new InMemoryStorage<>(), iam);

        service.createRepository("p1", "us-central1", "app", DOCKER);

        assertEquals(0, service.getIamPolicy(APP).getBindingsCount());
    }

    private void create(String id, String mapField, int entries, String value) {
        String map = IntStream.range(0, entries).mapToObj(i -> "\"k" + i + "\":" + value)
                .collect(Collectors.joining(",", "{", "}"));
        service.createRepository("p1", "us-central1", id, "{\"format\":\"DOCKER\",\"" + mapField + "\":" + map + "}");
    }

    private List<String> filtered(String filter) {
        return ids(service.listRepositories("p1", "us-central1", 0, null, filter, null));
    }

    private static List<String> ids(ListRepositoriesResponse response) {
        return response.getRepositoriesList().stream()
                .map(repository -> repository.getName().substring(repository.getName().lastIndexOf('/') + 1))
                .toList();
    }

    private static ArtifactRegistryService service(StorageBackend<String, String> repositories) {
        return service(repositories, IamServices.inMemory());
    }

    private static ArtifactRegistryService service(StorageBackend<String, String> repositories,
                                                   StorageBackend<String, StoredPolicy> policies) {
        return service(repositories,
                IamServices.withStores(new InMemoryStorage<>(), new InMemoryStorage<>(), policies));
    }

    private static ArtifactRegistryService service(StorageBackend<String, String> repositories, IamService iam) {
        LongRunningOperationsService operations = mock(LongRunningOperationsService.class);
        when(operations.done(anyString(), any(Message.class), any(Message.class)))
                .thenAnswer(call -> Operation.newBuilder()
                        .setDone(true)
                        .setResponse(Any.pack(call.getArgument(1, Message.class)))
                        .build());
        ArtifactRegistryService service =
                new ArtifactRegistryService(repositories, new InMemoryStorage<>(), mock(DockerRegistry.class),
                        null, operations, iam, LocationCatalog.lenient(), null, null);
        service.registerPolicyResolver();
        return service;
    }

    private static void assertStatus(String status, Executable call) {
        assertEquals(status, assertThrows(GcpException.class, call).getGcpStatus());
    }

    private static void assertFailed(String status, FutureTask<?> task) {
        ExecutionException e = assertThrows(ExecutionException.class, () -> task.get(10, TimeUnit.SECONDS));
        assertEquals(status, assertInstanceOf(GcpException.class, e.getCause()).getGcpStatus());
    }
}
