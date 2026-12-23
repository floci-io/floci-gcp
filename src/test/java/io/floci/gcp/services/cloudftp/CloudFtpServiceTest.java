package io.floci.gcp.services.cloudftp;

import com.google.cloud.ftp.v1.ListServersResponse;
import com.google.cloud.ftp.v1.ListUsersResponse;
import com.google.cloud.ftp.v1.Server;
import com.google.cloud.ftp.v1.StorageDirectoryMapping;
import com.google.cloud.ftp.v1.User;
import com.google.longrunning.Operation;
import com.google.protobuf.Any;
import com.google.protobuf.Message;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.LocationCatalog;
import io.floci.gcp.services.operations.LongRunningOperationsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CloudFtpServiceTest {

    private static final String SERVER = "projects/p1/locations/us-west1/servers/s1";
    private static final String USER = SERVER + "/users/alice";
    private static final String EXTERNAL = """
            {"accessType":"EXTERNAL","displayName":"one","labels":{"env":"test"},
             "externalConfig":{"allowedCidrBlocks":["10.0.0.0/8","192.168.1.5"]}}""";
    private static final String INTERNAL = """
            {"accessType":"INTERNAL","internalConfig":{
             "consumerAcceptList":[{"project":"projects/p1","connectionLimit":10}],
             "consumerRejectList":[{"project":"projects/123"}]}}""";
    private static final String ALICE = """
            {"customerServiceAccount":"sa@p1.iam.gserviceaccount.com",
             "userCredentials":[{"credentialName":"k","credentialType":"PUBLIC_KEY","sshPublicKeyBody":"ssh-ed25519 AAAA"}],
             "storageDirectoryMappings":[{"bucket":"b","directory":"/in","permission":"READ_ONLY"}]}""";

    private LongRunningOperationsService operations;
    private CloudFtpService service;

    @BeforeEach
    void setUp() {
        operations = mock(LongRunningOperationsService.class);
        when(operations.done(anyString(), any(Message.class), any(Message.class)))
                .thenAnswer(call -> Operation.newBuilder()
                        .setName(call.getArgument(0, String.class) + "/operations/op")
                        .setDone(true)
                        .setResponse(Any.pack(call.getArgument(1, Message.class)))
                        .setMetadata(Any.pack(call.getArgument(2, Message.class)))
                        .build());
        service = service(new InMemoryStorage<>(), new InMemoryStorage<>());
    }

    @Test
    void createSetsOutputOnlyFieldsWhateverTheRequestSends() {
        service.createServer("p1", "us-west1", "s1", """
                {"name":"other","state":"ERROR","serviceAgent":"mine","accessType":"EXTERNAL",
                 "externalConfig":{"allowedCidrBlocks":["10.0.0.0/8"],"ipAddress":"1.2.3.4"}}""");

        Server server = service.getServer(SERVER, true);
        assertEquals(SERVER, server.getName());
        assertEquals(Server.State.ACTIVE, server.getState());
        assertTrue(server.getServiceAgent().matches("p-\\d+-[0-9a-f]{8}@gcp-sa-ftp\\.iam\\.gserviceaccount\\.com"));
        assertTrue(server.getExternalConfig().getIpAddress().startsWith("203.0.113."));
    }

    @Test
    void updateKeepsOutputOnlyFieldsAndUnmaskedFields() {
        service.createServer("p1", "us-west1", "s1", EXTERNAL);
        Server before = service.getServer(SERVER, true);

        service.updateServer(SERVER, """
                {"displayName":"ignored","externalConfig":{"allowedCidrBlocks":["172.16.0.0/12"],"ipAddress":"1.2.3.4"}}""",
                "externalConfig,labels");

        Server after = service.getServer(SERVER, true);
        assertEquals("one", after.getDisplayName());
        assertEquals(Map.of(), after.getLabelsMap());
        assertEquals(List.of("172.16.0.0/12"), after.getExternalConfig().getAllowedCidrBlocksList());
        assertEquals(before.getExternalConfig().getIpAddress(), after.getExternalConfig().getIpAddress());
        assertEquals(before.getCreateTime(), after.getCreateTime());
    }

    @Test
    void updateWithoutAMaskOverwritesOnlyTheFieldsSent() {
        service.createServer("p1", "us-west1", "s1", EXTERNAL);

        service.updateServer(SERVER, "{\"displayName\":\"two\"}", null);

        Server after = service.getServer(SERVER, true);
        assertEquals("two", after.getDisplayName());
        assertEquals(Map.of("env", "test"), after.getLabelsMap());
        assertEquals(2, after.getExternalConfig().getAllowedCidrBlocksCount());
    }

    @Test
    void aStarMaskReplacesTheWholeResource() {
        service.createServer("p1", "us-west1", "s1", EXTERNAL);
        service.stopServer(SERVER);
        Server before = service.getServer(SERVER, true);

        service.updateServer(SERVER, """
                {"accessType":"EXTERNAL","externalConfig":{"allowedCidrBlocks":["172.16.0.0/12"]}}""", "*");

        Server after = service.getServer(SERVER, true);
        assertEquals("", after.getDisplayName());
        assertEquals(Map.of(), after.getLabelsMap());
        assertEquals(List.of("172.16.0.0/12"), after.getExternalConfig().getAllowedCidrBlocksList());
        assertEquals(before.getExternalConfig().getIpAddress(), after.getExternalConfig().getIpAddress());
        assertEquals(before.getCreateTime(), after.getCreateTime());
        assertEquals(Server.State.STOPPED, after.getState());

        // A replacement without the required fields is refused, not applied in part.
        assertStatus("INVALID_ARGUMENT", () -> service.updateServer(SERVER, "{\"displayName\":\"two\"}", "*"));
        assertEquals(after, service.getServer(SERVER, true));
    }

    @Test
    void updateReachesANestedField() {
        service.createServer("p1", "us-west1", "s1", INTERNAL);

        service.updateServer(SERVER, "{\"internalConfig\":{}}", "internalConfig.consumerRejectList");

        Server after = service.getServer(SERVER, true);
        assertEquals(0, after.getInternalConfig().getConsumerRejectListCount());
        assertEquals(10, after.getInternalConfig().getConsumerAcceptList(0).getConnectionLimit());
        assertEquals("projects/p1/regions/us-west1/serviceAttachments/s1",
                after.getInternalConfig().getServiceAttachment());
    }

    @Test
    void rejectedUpdatesLeaveTheServerAsItWas() {
        service.createServer("p1", "us-west1", "s1", EXTERNAL);
        Server before = service.getServer(SERVER, true);

        assertStatus("INVALID_ARGUMENT", () -> service.updateServer(SERVER, INTERNAL, "accessType,internalConfig"));
        assertStatus("INVALID_ARGUMENT", () -> service.updateServer(SERVER, INTERNAL, "internalConfig"));
        assertStatus("INVALID_ARGUMENT", () -> service.updateServer(SERVER, "{}", "externalConfig"));
        assertStatus("INVALID_ARGUMENT", () -> service.updateServer(SERVER, "{}", "noSuchField"));

        assertEquals(before, service.getServer(SERVER, true));
    }

    @Test
    void stoppedServerStaysStoppedThroughAnUpdate() {
        service.createServer("p1", "us-west1", "s1", EXTERNAL);
        service.stopServer(SERVER);
        service.updateServer(SERVER, "{\"displayName\":\"two\"}", "displayName");
        assertEquals(Server.State.STOPPED, service.getServer(SERVER, true).getState());

        service.startServer(SERVER);
        assertEquals(Server.State.ACTIVE, service.getServer(SERVER, true).getState());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "S1", "1s", "s1-", "goog-files", "my-google", "my-g00gle",
            "a234567890123456789012345678901"})
    void invalidServerIdsAreRejected(String id) {
        assertStatus("INVALID_ARGUMENT", () -> service.createServer("p1", "us-west1", id, EXTERNAL));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{}",
            "{\"accessType\":\"EXTERNAL\"}",
            "{\"accessType\":\"EXTERNAL\",\"externalConfig\":{\"allowedCidrBlocks\":[\"10.0.0.0/33\"]}}",
            "{\"accessType\":\"EXTERNAL\",\"externalConfig\":{\"allowedCidrBlocks\":[\"2001:db8::/32\"]}}",
            "{\"accessType\":\"INTERNAL\",\"externalConfig\":{\"allowedCidrBlocks\":[\"10.0.0.0/8\"]}}",
            "{\"accessType\":\"INTERNAL\",\"internalConfig\":{\"consumerAcceptList\":[{\"project\":\"p1\",\"connectionLimit\":1}]}}",
            "{\"accessType\":\"INTERNAL\",\"internalConfig\":{\"consumerAcceptList\":[{\"project\":\"projects/p1\"}]}}",
            "{\"accessType\":\"INTERNAL\",\"internalConfig\":{\"consumerAcceptList\":[{\"project\":\"projects/p1\",\"connectionLimit\":251}]}}"
    })
    void invalidServersAreRejected(String body) {
        assertStatus("INVALID_ARGUMENT", () -> service.createServer("p1", "us-west1", "s1", body));
    }

    @Test
    void invalidUsersAreRejected() {
        service.createServer("p1", "us-west1", "s1", EXTERNAL);
        for (String body : List.of("{}",
                ALICE.replace("sa@p1.iam.gserviceaccount.com", ""),
                ALICE.replace("PUBLIC_KEY", "PASSWORD"),
                ALICE.replace("READ_ONLY", "WRITE_ONLY"),
                ALICE.replace("\"bucket\":\"b\",", ""))) {
            assertStatus("INVALID_ARGUMENT", () -> service.createUser(SERVER, "alice", body));
        }
        assertStatus("INVALID_ARGUMENT", () -> service.createUser(SERVER, "Alice", ALICE));
        assertStatus("NOT_FOUND", () -> service.createUser(SERVER + "x", "alice", ALICE));
    }

    @Test
    void updateUserReplacesRepeatedFields() {
        service.createServer("p1", "us-west1", "s1", EXTERNAL);
        service.createUser(SERVER, "alice", ALICE);

        service.updateUser(USER, """
                {"storageDirectoryMappings":[{"bucket":"b2","directory":"/out","permission":"READ_WRITE"}]}""",
                "storageDirectoryMappings");

        User user = service.getUser(USER, true);
        assertEquals("alice", user.getUsername());
        assertEquals(1, user.getUserCredentialsCount());
        assertEquals(1, user.getStorageDirectoryMappingsCount());
        assertEquals(StorageDirectoryMapping.Permission.READ_WRITE, user.getStorageDirectoryMappings(0).getPermission());
    }

    @Test
    void userListsDefaultToFiftyAPage() {
        service.createServer("p1", "us-west1", "s1", EXTERNAL);
        for (int i = 0; i < 51; i++) {
            service.createUser(SERVER, "u" + i, ALICE);
        }

        ListUsersResponse first = service.listUsers(SERVER, 0, null, false);
        assertEquals(50, first.getUsersCount());
        assertEquals(1, service.listUsers(SERVER, 0, first.getNextPageToken(), false).getUsersCount());
    }

    @Test
    void theLargestPageSizeReturnsTheRestOfTheList() {
        service.createServer("p1", "us-west1", "s1", EXTERNAL);
        service.createServer("p1", "us-west1", "s2", EXTERNAL);
        String second = service.listServers("p1", "us-west1", 1, null, false).getNextPageToken();

        ListServersResponse rest = service.listServers("p1", "us-west1", Integer.MAX_VALUE, second, false);

        assertEquals(1, rest.getServersCount());
        assertEquals("", rest.getNextPageToken());
    }

    @Test
    void serverListsStayInTheirProjectAndLocation() {
        service.createServer("p1", "us-west1", "s1", EXTERNAL);
        service.createServer("p1", "europe-west1", "s2", EXTERNAL);
        service.createServer("p2", "us-west1", "s3", EXTERNAL);

        assertEquals(1, service.listServers("p1", "us-west1", 0, null, false).getServersCount());
        assertEquals(2, service.listServers("p1", "-", 0, null, false).getServersCount());
    }

    @Test
    void aProjectHoldsAtMost1024ServersOverAllLocations() {
        fillProject(service, 1024);

        assertStatus("RESOURCE_EXHAUSTED", () -> service.createServer("p1", "us-east1", "extra", EXTERNAL));
        assertStatus("ALREADY_EXISTS", () -> service.createServer("p1", "us-west1", "s0", EXTERNAL));
        service.createServer("p2", "us-west1", "s0", EXTERNAL);
        service.deleteServer("projects/p1/locations/us-west1/servers/s0");
        service.createServer("p1", "us-east1", "extra", EXTERNAL);
    }

    @Test
    void concurrentCreatesCannotBothTakeTheLastServerOfAProject() throws Exception {
        Gate gate = new Gate();
        StorageBackend<String, String> servers = new InMemoryStorage<>() {
            @Override
            public void put(String key, String value) {
                if (key.endsWith("/last")) {
                    gate.pass();
                }
                super.put(key, value);
            }
        };
        service = service(servers, new InMemoryStorage<>());
        fillProject(service, 1023);

        FutureTask<Operation> last = new FutureTask<>(() -> service.createServer("p1", "us-west1", "last", EXTERNAL));
        FutureTask<Operation> extra = new FutureTask<>(() -> service.createServer("p1", "us-east1", "extra", EXTERNAL));
        gate.runSecondWhileFirstIsInside(last, extra);

        last.get(10, TimeUnit.SECONDS);
        assertFailed("RESOURCE_EXHAUSTED", extra);
        assertEquals(1024, servers.keys().size());
    }

    @Test
    void aServerWithUsersCannotBeDeleted() {
        service.createServer("p1", "us-west1", "s1", EXTERNAL);
        // A sibling whose name starts with this server's must not count as its user.
        service.createServer("p1", "us-west1", "s12", EXTERNAL);
        service.createUser(SERVER + "2", "bob", ALICE);
        service.createUser(SERVER, "alice", ALICE);

        assertStatus("FAILED_PRECONDITION", () -> service.deleteServer(SERVER));
        service.deleteUser(USER);
        service.deleteServer(SERVER);

        assertStatus("NOT_FOUND", () -> service.getServer(SERVER, true));
    }

    @Test
    void aUserBeingCreatedMakesAConcurrentServerDeleteFail() throws Exception {
        Gate gate = new Gate();
        StorageBackend<String, String> users = new InMemoryStorage<>() {
            @Override
            public void put(String key, String value) {
                gate.pass();
                super.put(key, value);
            }
        };
        service = service(new InMemoryStorage<>(), users);
        service.createServer("p1", "us-west1", "s1", EXTERNAL);

        FutureTask<Operation> create = new FutureTask<>(() -> service.createUser(SERVER, "alice", ALICE));
        FutureTask<Operation> delete = new FutureTask<>(() -> service.deleteServer(SERVER));
        gate.runSecondWhileFirstIsInside(create, delete);

        create.get(10, TimeUnit.SECONDS);
        assertFailed("FAILED_PRECONDITION", delete);
        assertEquals("alice", service.getUser(USER, true).getUsername());
        service.getServer(SERVER, true);
    }

    @Test
    void aServerBeingDeletedMakesEveryConcurrentMutationFail() throws Exception {
        for (Mutation mutation : List.<Mutation>of(
                ftp -> ftp.createUser(SERVER, "alice", ALICE),
                ftp -> ftp.updateServer(SERVER, "{\"displayName\":\"two\"}", "displayName"),
                ftp -> ftp.startServer(SERVER),
                ftp -> ftp.stopServer(SERVER))) {
            Gate gate = new Gate();
            StorageBackend<String, String> servers = new InMemoryStorage<>() {
                @Override
                public void delete(String key) {
                    gate.pass();
                    super.delete(key);
                }
            };
            StorageBackend<String, String> users = new InMemoryStorage<>();
            service = service(servers, users);
            service.createServer("p1", "us-west1", "s1", EXTERNAL);

            FutureTask<Operation> delete = new FutureTask<>(() -> service.deleteServer(SERVER));
            FutureTask<Operation> competing = new FutureTask<>(() -> mutation.apply(service));
            gate.runSecondWhileFirstIsInside(delete, competing);

            delete.get(10, TimeUnit.SECONDS);
            assertFailed("NOT_FOUND", competing);
            assertTrue(servers.isEmpty());
            assertTrue(users.isEmpty());
        }
    }

    private static void fillProject(CloudFtpService service, int count) {
        for (int i = 0; i < count; i++) {
            service.createServer("p1", i % 2 == 0 ? "us-west1" : "europe-west1", "s" + i, EXTERNAL);
        }
    }

    private CloudFtpService service(StorageBackend<String, String> servers, StorageBackend<String, String> users) {
        return new CloudFtpService(servers, users, operations, LocationCatalog.lenient(), null, null);
    }

    private static void assertStatus(String status, Executable call) {
        assertEquals(status, assertThrows(GcpException.class, call).getGcpStatus());
    }

    private static void assertFailed(String status, FutureTask<Operation> task) {
        ExecutionException e = assertThrows(ExecutionException.class, () -> task.get(10, TimeUnit.SECONDS));
        assertEquals(status, assertInstanceOf(GcpException.class, e.getCause()).getGcpStatus());
    }

    private interface Mutation {
        Operation apply(CloudFtpService service);
    }

    /** Holds the first task inside a storage write until the second is blocked on the service's monitor. */
    private static final class Gate {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);

        void pass() {
            entered.countDown();
            try {
                assertTrue(release.await(10, TimeUnit.SECONDS), "the gate was never released");
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        }

        void runSecondWhileFirstIsInside(FutureTask<?> first, FutureTask<?> second) throws InterruptedException {
            new Thread(first, "first").start();
            assertTrue(entered.await(10, TimeUnit.SECONDS), "the first task never reached its write");
            Thread waiting = new Thread(second, "second");
            waiting.start();
            try {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (waiting.getState() != Thread.State.BLOCKED && !second.isDone() && System.nanoTime() < deadline) {
                    Thread.onSpinWait();
                }
                assertFalse(second.isDone(), "the second task ran while the first held the lock");
                assertEquals(Thread.State.BLOCKED, waiting.getState());
            } finally {
                release.countDown();
            }
        }
    }
}
