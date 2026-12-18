package io.floci.gcp.services.secretmanager;

import com.google.cloud.secretmanager.v1.AccessSecretVersionRequest;
import com.google.cloud.secretmanager.v1.AccessSecretVersionResponse;
import com.google.cloud.secretmanager.v1.AddSecretVersionRequest;
import com.google.cloud.secretmanager.v1.CreateSecretRequest;
import com.google.cloud.secretmanager.v1.DestroySecretVersionRequest;
import com.google.cloud.secretmanager.v1.DisableSecretVersionRequest;
import com.google.cloud.secretmanager.v1.EnableSecretVersionRequest;
import com.google.cloud.secretmanager.v1.GetSecretRequest;
import com.google.cloud.secretmanager.v1.GetSecretVersionRequest;
import com.google.cloud.secretmanager.v1.ListSecretVersionsRequest;
import com.google.cloud.secretmanager.v1.ListSecretsRequest;
import com.google.cloud.secretmanager.v1.Replication;
import com.google.cloud.secretmanager.v1.Secret;
import com.google.cloud.secretmanager.v1.SecretManagerServiceGrpc;
import com.google.cloud.secretmanager.v1.SecretPayload;
import com.google.cloud.secretmanager.v1.SecretVersion;
import com.google.cloud.secretmanager.v1.UpdateSecretRequest;
import com.google.iam.v1.GetIamPolicyRequest;
import com.google.protobuf.ByteString;
import com.google.protobuf.Duration;
import com.google.protobuf.FieldMask;
import com.google.protobuf.Timestamp;
import com.google.protobuf.util.Durations;
import com.google.protobuf.util.Timestamps;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class SecretManagerGrpcIntegrationTest {

    private static final long HELLO_CRC32C = 2_591_144_780L;
    private static final String REGIONAL_MESSAGE =
            "Regional secrets (projects/*/locations/*) are not supported by the floci Secret Manager emulator";

    @TestHTTPResource
    URI endpoint;

    private ManagedChannel channel;
    private SecretManagerServiceGrpc.SecretManagerServiceBlockingStub stub;

    @BeforeEach
    void setUp() {
        channel = ManagedChannelBuilder.forAddress(endpoint.getHost(), endpoint.getPort())
                .usePlaintext()
                .build();
        stub = SecretManagerServiceGrpc.newBlockingStub(channel);
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }

    @Test
    void createWithRegionalParentIsUnimplementedAndStoresNothing() {
        String project = "grpc-regional-project";

        StatusRuntimeException ex = assertStatus(Status.Code.UNIMPLEMENTED,
                () -> stub.createSecret(createRequest("projects/" + project + "/locations/us-central1", "regional")));
        assertTrue(ex.getStatus().getDescription().contains(REGIONAL_MESSAGE));

        assertEquals(0, stub.listSecrets(ListSecretsRequest.newBuilder()
                .setParent("projects/" + project).build()).getSecretsCount());
        assertStatus(Status.Code.UNIMPLEMENTED, () -> stub.listSecrets(ListSecretsRequest.newBuilder()
                .setParent("projects/" + project + "/locations/us-central1").build()));
    }

    @Test
    void regionalSecretAndVersionNamesAreUnimplemented() {
        String secret = "projects/p/locations/us-central1/secrets/s";

        assertStatus(Status.Code.UNIMPLEMENTED,
                () -> stub.getSecret(GetSecretRequest.newBuilder().setName(secret).build()));
        assertStatus(Status.Code.UNIMPLEMENTED, () -> stub.addSecretVersion(AddSecretVersionRequest.newBuilder()
                .setParent(secret)
                .setPayload(SecretPayload.newBuilder().setData(ByteString.copyFromUtf8("v")))
                .build()));
        assertStatus(Status.Code.UNIMPLEMENTED, () -> stub.accessSecretVersion(AccessSecretVersionRequest.newBuilder()
                .setName(secret + "/versions/latest").build()));
        assertStatus(Status.Code.UNIMPLEMENTED, () -> stub.getIamPolicy(GetIamPolicyRequest.newBuilder()
                .setResource(secret).build()));
    }

    @Test
    void incompleteRegionalNamesAreInvalidArgument() {
        assertStatus(Status.Code.INVALID_ARGUMENT, () -> stub.createSecret(createRequest("projects/p/locations", "s")));
        assertStatus(Status.Code.INVALID_ARGUMENT, () -> stub.listSecrets(ListSecretsRequest.newBuilder()
                .setParent("projects/p/locations/").build()));
        assertStatus(Status.Code.INVALID_ARGUMENT,
                () -> stub.getSecret(GetSecretRequest.newBuilder().setName("projects/p/locations/l").build()));
        assertStatus(Status.Code.INVALID_ARGUMENT,
                () -> stub.getSecret(GetSecretRequest.newBuilder().setName("projects/p/locations/l/secrets").build()));
        assertStatus(Status.Code.INVALID_ARGUMENT,
                () -> stub.getSecret(GetSecretRequest.newBuilder().setName("projects/p/locations/l/topics/t").build()));
        assertStatus(Status.Code.INVALID_ARGUMENT, () -> stub.accessSecretVersion(AccessSecretVersionRequest.newBuilder()
                .setName("projects/p/locations/l/secrets/s").build()));
    }

    @Test
    void malformedNamesAreInvalidArgument() {
        assertStatus(Status.Code.INVALID_ARGUMENT, () -> stub.createSecret(createRequest("p", "s")));
        assertStatus(Status.Code.INVALID_ARGUMENT, () -> stub.createSecret(createRequest("projects/p/secrets", "s")));
        assertStatus(Status.Code.INVALID_ARGUMENT, () -> stub.createSecret(createRequest("projects/", "s")));
        assertStatus(Status.Code.INVALID_ARGUMENT,
                () -> stub.getSecret(GetSecretRequest.newBuilder().setName("projects/p/topics/t").build()));
        assertStatus(Status.Code.INVALID_ARGUMENT, () -> stub.accessSecretVersion(AccessSecretVersionRequest.newBuilder()
                .setName("projects/p/secrets/s").build()));
    }

    @Test
    void globalSecretFlowIsUnchanged() {
        String project = "grpc-global-project";
        String secretName = "projects/" + project + "/secrets/db-password";

        Secret created = stub.createSecret(createRequest("projects/" + project, "db-password"));
        assertEquals(secretName, created.getName());

        SecretVersion version = stub.addSecretVersion(AddSecretVersionRequest.newBuilder()
                .setParent(secretName)
                .setPayload(SecretPayload.newBuilder().setData(ByteString.copyFromUtf8("hunter2")))
                .build());
        assertEquals(secretName + "/versions/1", version.getName());

        AccessSecretVersionResponse accessed = stub.accessSecretVersion(AccessSecretVersionRequest.newBuilder()
                .setName(secretName + "/versions/latest").build());
        assertEquals("hunter2", accessed.getPayload().getData().toString(StandardCharsets.UTF_8));

        assertEquals(1, stub.listSecretVersions(ListSecretVersionsRequest.newBuilder()
                .setParent(secretName).build()).getVersionsCount());
        assertEquals(1, stub.listSecrets(ListSecretsRequest.newBuilder()
                .setParent("projects/" + project).build()).getSecretsCount());
        stub.getIamPolicy(GetIamPolicyRequest.newBuilder().setResource(secretName).build());
    }

    @Test
    void payloadChecksumIsVerifiedAndReturned() {
        String parent = "projects/grpc-checksum-project";
        String secret = parent + "/secrets/checked";
        stub.createSecret(createRequest(parent, "checked"));
        SecretPayload hello = SecretPayload.newBuilder().setData(ByteString.copyFromUtf8("hello")).build();

        for (long wrong : new long[]{0, 1, HELLO_CRC32C - (1L << 32)}) {
            StatusRuntimeException refused = assertStatus(Status.Code.INVALID_ARGUMENT,
                    () -> addVersion(secret, hello.toBuilder().setDataCrc32C(wrong).build()));
            assertEquals("Provided SecretPayload.data crc32c does not match calculated crc32c.",
                    refused.getStatus().getDescription());
        }
        assertStatus(Status.Code.NOT_FOUND,
                () -> addVersion(parent + "/secrets/missing", hello.toBuilder().setDataCrc32C(1).build()));

        SecretVersion checked = addVersion(secret, hello.toBuilder().setDataCrc32C(HELLO_CRC32C).build());
        assertEquals(secret + "/versions/1", checked.getName());
        assertTrue(checked.getClientSpecifiedPayloadChecksum());
        assertFalse(addVersion(secret, hello).getClientSpecifiedPayloadChecksum());
        for (int number = 1; number <= 2; number++) {
            String name = secret + "/versions/" + number;
            assertEquals(HELLO_CRC32C, stub.accessSecretVersion(
                    AccessSecretVersionRequest.newBuilder().setName(name).build()).getPayload().getDataCrc32C());
            assertEquals(number == 1, stub.destroySecretVersion(
                    DestroySecretVersionRequest.newBuilder().setName(name).build())
                    .getClientSpecifiedPayloadChecksum());
        }
    }

    @Test
    void payloadThatIsMissingOrEmptyOrTooLongIsRefusedBeforeTheSecretIsLookedUp() {
        String parent = "projects/grpc-payload-project";
        stub.createSecret(createRequest(parent, "sized"));

        for (String secret : new String[]{parent + "/secrets/sized", parent + "/secrets/missing"}) {
            assertEquals("Field [payload] is required.", assertStatus(Status.Code.INVALID_ARGUMENT,
                    () -> stub.addSecretVersion(AddSecretVersionRequest.newBuilder().setParent(secret).build()))
                    .getStatus().getDescription());
            assertEquals("Secret Payload cannot be empty.", assertStatus(Status.Code.INVALID_ARGUMENT,
                    () -> addVersion(secret, SecretPayload.newBuilder().setDataCrc32C(1).build()))
                    .getStatus().getDescription());
            assertEquals("Secret payload data length must be at most [65536] bytes.",
                    assertStatus(Status.Code.INVALID_ARGUMENT, () -> addVersion(secret, payloadOf(65537)))
                            .getStatus().getDescription());
        }
        assertEquals(parent + "/secrets/sized/versions/1",
                addVersion(parent + "/secrets/sized", payloadOf(65536)).getName());
    }

    private static SecretPayload payloadOf(int bytes) {
        return SecretPayload.newBuilder().setData(ByteString.copyFrom(new byte[bytes])).build();
    }

    private SecretVersion addVersion(String secret, SecretPayload payload) {
        return stub.addSecretVersion(
                AddSecretVersionRequest.newBuilder().setParent(secret).setPayload(payload).build());
    }

    @ParameterizedTest
    @ValueSource(strings = {"DISABLED", "DESTROYED"})
    void latestAliasResolvesToNewestVersionRegardlessOfState(String state) {
        String secretId = "latest-" + UUID.randomUUID();
        String secretName = "projects/grpc-latest-project/secrets/" + secretId;
        String newest = secretName + "/versions/2";
        stub.createSecret(createRequest("projects/grpc-latest-project", secretId));
        for (String value : new String[]{"v1", "v2"}) {
            stub.addSecretVersion(AddSecretVersionRequest.newBuilder()
                    .setParent(secretName)
                    .setPayload(SecretPayload.newBuilder().setData(ByteString.copyFromUtf8(value)))
                    .build());
        }
        if ("DISABLED".equals(state)) {
            stub.disableSecretVersion(DisableSecretVersionRequest.newBuilder().setName(newest).build());
        } else {
            stub.destroySecretVersion(DestroySecretVersionRequest.newBuilder().setName(newest).build());
        }

        SecretVersion latestVersion = stub.getSecretVersion(GetSecretVersionRequest.newBuilder()
                .setName(secretName + "/versions/latest").build());
        assertEquals(newest, latestVersion.getName());
        assertEquals(SecretVersion.State.valueOf(state), latestVersion.getState());

        StatusRuntimeException direct = assertThrows(StatusRuntimeException.class,
                () -> stub.accessSecretVersion(AccessSecretVersionRequest.newBuilder().setName(newest).build()));
        StatusRuntimeException latest = assertThrows(StatusRuntimeException.class,
                () -> stub.accessSecretVersion(AccessSecretVersionRequest.newBuilder()
                        .setName(secretName + "/versions/latest").build()));
        assertEquals(direct.getStatus().getCode(), latest.getStatus().getCode());
        assertEquals(direct.getStatus().getDescription(), latest.getStatus().getDescription());
    }

    @Test
    void latestAliasOnSecretWithoutVersionsIsNotFound() {
        String secretId = "no-versions-" + UUID.randomUUID();
        String secretName = "projects/grpc-latest-project/secrets/" + secretId;
        stub.createSecret(createRequest("projects/grpc-latest-project", secretId));

        StatusRuntimeException ex = assertStatus(Status.Code.NOT_FOUND,
                () -> stub.accessSecretVersion(AccessSecretVersionRequest.newBuilder()
                        .setName(secretName + "/versions/latest").build()));
        assertEquals("Secret [" + secretName + "] not found or has no versions.", ex.getStatus().getDescription());
    }

    @Test
    void accessingDisabledOrDestroyedVersionIsFailedPrecondition() {
        String secretId = "state-" + UUID.randomUUID();
        String secretName = "projects/grpc-version-state-project/secrets/" + secretId;
        stub.createSecret(createRequest("projects/grpc-version-state-project", secretId));
        for (String value : new String[]{"v1", "v2"}) {
            stub.addSecretVersion(AddSecretVersionRequest.newBuilder()
                    .setParent(secretName)
                    .setPayload(SecretPayload.newBuilder().setData(ByteString.copyFromUtf8(value)))
                    .build());
        }
        stub.disableSecretVersion(DisableSecretVersionRequest.newBuilder().setName(secretName + "/versions/1").build());
        stub.destroySecretVersion(DestroySecretVersionRequest.newBuilder().setName(secretName + "/versions/2").build());

        StatusRuntimeException disabled = assertStatus(Status.Code.FAILED_PRECONDITION,
                () -> stub.accessSecretVersion(AccessSecretVersionRequest.newBuilder()
                        .setName(secretName + "/versions/1").build()));
        assertEquals("Secret Version [" + secretName + "/versions/1] is in DISABLED state.",
                disabled.getStatus().getDescription());

        StatusRuntimeException destroyed = assertStatus(Status.Code.FAILED_PRECONDITION,
                () -> stub.accessSecretVersion(AccessSecretVersionRequest.newBuilder()
                        .setName(secretName + "/versions/2").build()));
        assertEquals("Secret Version [" + secretName + "/versions/2] is in DESTROYED state.",
                destroyed.getStatus().getDescription());
    }

    @Test
    void enablingOrDisablingDestroyedVersionIsFailedPrecondition() {
        String secretId = "destroyed-" + UUID.randomUUID();
        String secretName = "projects/grpc-version-state-project/secrets/" + secretId;
        String versionName = secretName + "/versions/1";
        stub.createSecret(createRequest("projects/grpc-version-state-project", secretId));
        stub.addSecretVersion(AddSecretVersionRequest.newBuilder()
                .setParent(secretName)
                .setPayload(SecretPayload.newBuilder().setData(ByteString.copyFromUtf8("v1")))
                .build());
        stub.destroySecretVersion(DestroySecretVersionRequest.newBuilder().setName(versionName).build());

        StatusRuntimeException enabled = assertStatus(Status.Code.FAILED_PRECONDITION,
                () -> stub.enableSecretVersion(EnableSecretVersionRequest.newBuilder()
                        .setName(versionName).build()));
        assertEquals("Secret Version [" + versionName + "] is in DESTROYED state.",
                enabled.getStatus().getDescription());

        StatusRuntimeException disabled = assertStatus(Status.Code.FAILED_PRECONDITION,
                () -> stub.disableSecretVersion(DisableSecretVersionRequest.newBuilder()
                        .setName(versionName).build()));
        assertEquals("Secret Version [" + versionName + "] is in DESTROYED state.",
                disabled.getStatus().getDescription());

        SecretVersion version = stub.getSecretVersion(GetSecretVersionRequest.newBuilder()
                .setName(versionName).build());
        assertEquals(SecretVersion.State.DESTROYED, version.getState());
    }

    @Test
    void createAndUpdateKeepLabelsAnnotationsAndExpiry() {
        String project = "projects/grpc-metadata-project";
        Instant before = Instant.now();
        Secret created = stub.createSecret(CreateSecretRequest.newBuilder()
                .setParent(project)
                .setSecretId("with-metadata")
                .setSecret(Secret.newBuilder()
                        .setReplication(Replication.newBuilder()
                                .setAutomatic(Replication.Automatic.getDefaultInstance()))
                        .putLabels("team", "a")
                        .putAnnotations("note", "x")
                        .setTtl(Durations.fromSeconds(3600)))
                .build());
        assertEquals(Map.of("team", "a"), created.getLabelsMap());
        assertEquals(Map.of("note", "x"), created.getAnnotationsMap());
        assertFalse(created.hasTtl());
        Instant expireTime = Instant.ofEpochSecond(created.getExpireTime().getSeconds(),
                created.getExpireTime().getNanos());
        assertFalse(expireTime.isBefore(before.plusSeconds(3600)), expireTime.toString());

        Secret read = stub.getSecret(GetSecretRequest.newBuilder().setName(created.getName()).build());
        assertEquals(created.getLabelsMap(), read.getLabelsMap());
        assertEquals(created.getAnnotationsMap(), read.getAnnotationsMap());
        assertEquals(created.getExpireTime(), read.getExpireTime());

        Secret updated = stub.updateSecret(UpdateSecretRequest.newBuilder()
                .setSecret(Secret.newBuilder()
                        .setName(created.getName())
                        .putLabels("team", "b")
                        .putAnnotations("ignored", "y")
                        .setExpireTime(Timestamps.parseUnchecked("2099-01-01T00:00:00Z")))
                .setUpdateMask(FieldMask.newBuilder().addPaths("labels").addPaths("expire_time"))
                .build());
        assertEquals(Map.of("team", "b"), updated.getLabelsMap());
        assertEquals(Map.of("note", "x"), updated.getAnnotationsMap());
        assertEquals(Timestamps.parseUnchecked("2099-01-01T00:00:00Z"), updated.getExpireTime());

        Secret cleared = stub.updateSecret(UpdateSecretRequest.newBuilder()
                .setSecret(Secret.newBuilder().setName(created.getName()))
                .setUpdateMask(FieldMask.newBuilder().addPaths("annotations").addPaths("ttl"))
                .build());
        assertEquals(Map.of("team", "b"), cleared.getLabelsMap());
        assertTrue(cleared.getAnnotationsMap().isEmpty());
        assertFalse(cleared.hasExpireTime());
    }

    @Test
    void updateWithoutAMaskOrWithAnInvalidOneIsInvalidArgumentAndChangesNothing() {
        Secret created = stub.createSecret(CreateSecretRequest.newBuilder()
                .setParent("projects/grpc-metadata-invalid-project")
                .setSecretId("unchanged")
                .setSecret(Secret.newBuilder()
                        .setReplication(Replication.newBuilder()
                                .setAutomatic(Replication.Automatic.getDefaultInstance()))
                        .putLabels("team", "a"))
                .build());
        Secret change = Secret.newBuilder().setName(created.getName()).putLabels("team", "b").build();
        assertStatus(Status.Code.INVALID_ARGUMENT, () -> stub.updateSecret(UpdateSecretRequest.newBuilder()
                .setSecret(change).build()));
        assertStatus(Status.Code.INVALID_ARGUMENT, () -> stub.updateSecret(UpdateSecretRequest.newBuilder()
                .setSecret(change).setUpdateMask(FieldMask.newBuilder().addPaths("labels").addPaths("bogus"))
                .build()));
        assertStatus(Status.Code.INVALID_ARGUMENT, () -> stub.updateSecret(UpdateSecretRequest.newBuilder()
                .setSecret(Secret.newBuilder().setName(created.getName()).putLabels("Team", "b"))
                .setUpdateMask(FieldMask.newBuilder().addPaths("labels"))
                .build()));
        assertStatus(Status.Code.INVALID_ARGUMENT, () -> stub.createSecret(CreateSecretRequest.newBuilder()
                .setParent("projects/grpc-metadata-invalid-project")
                .setSecretId("expired")
                .setSecret(Secret.newBuilder()
                        .setReplication(Replication.newBuilder()
                                .setAutomatic(Replication.Automatic.getDefaultInstance()))
                        .setExpireTime(Timestamps.parseUnchecked("2020-01-01T00:00:00Z")))
                .build()));
        assertStatus(Status.Code.INVALID_ARGUMENT, () -> stub.createSecret(CreateSecretRequest.newBuilder()
                .setParent("projects/grpc-metadata-invalid-project")
                .setSecretId("ttl-out-of-range")
                .setSecret(Secret.newBuilder()
                        .setReplication(Replication.newBuilder()
                                .setAutomatic(Replication.Automatic.getDefaultInstance()))
                        .setTtl(Duration.newBuilder().setSeconds(3600).setNanos(-1)))
                .build()));
        assertStatus(Status.Code.INVALID_ARGUMENT, () -> stub.updateSecret(UpdateSecretRequest.newBuilder()
                .setSecret(Secret.newBuilder().setName(created.getName())
                        .setExpireTime(Timestamp.newBuilder().setSeconds(4_102_444_800L).setNanos(2_000_000_000)))
                .setUpdateMask(FieldMask.newBuilder().addPaths("expire_time"))
                .build()));
        assertEquals(Map.of("team", "a"),
                stub.getSecret(GetSecretRequest.newBuilder().setName(created.getName()).build()).getLabelsMap());
    }

    private static CreateSecretRequest createRequest(String parent, String secretId) {
        return CreateSecretRequest.newBuilder()
                .setParent(parent)
                .setSecretId(secretId)
                .setSecret(Secret.newBuilder()
                        .setReplication(Replication.newBuilder()
                                .setAutomatic(Replication.Automatic.getDefaultInstance())))
                .build();
    }

    private static StatusRuntimeException assertStatus(Status.Code expected, Executable call) {
        StatusRuntimeException ex = assertThrows(StatusRuntimeException.class, call);
        assertEquals(expected, ex.getStatus().getCode());
        return ex;
    }
}
