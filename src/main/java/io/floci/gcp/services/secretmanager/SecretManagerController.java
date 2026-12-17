package io.floci.gcp.services.secretmanager;

import com.google.cloud.secretmanager.v1.AccessSecretVersionRequest;
import com.google.cloud.secretmanager.v1.AccessSecretVersionResponse;
import com.google.cloud.secretmanager.v1.AddSecretVersionRequest;
import com.google.cloud.secretmanager.v1.CreateSecretRequest;
import com.google.cloud.secretmanager.v1.DeleteSecretRequest;
import com.google.cloud.secretmanager.v1.DestroySecretVersionRequest;
import com.google.cloud.secretmanager.v1.DisableSecretVersionRequest;
import com.google.cloud.secretmanager.v1.EnableSecretVersionRequest;
import com.google.cloud.secretmanager.v1.GetSecretRequest;
import com.google.cloud.secretmanager.v1.GetSecretVersionRequest;
import com.google.cloud.secretmanager.v1.ListSecretVersionsRequest;
import com.google.cloud.secretmanager.v1.ListSecretVersionsResponse;
import com.google.cloud.secretmanager.v1.ListSecretsRequest;
import com.google.cloud.secretmanager.v1.ListSecretsResponse;
import com.google.cloud.secretmanager.v1.Replication;
import com.google.cloud.secretmanager.v1.Secret;
import com.google.cloud.secretmanager.v1.SecretManagerServiceGrpc;
import com.google.cloud.secretmanager.v1.SecretPayload;
import com.google.cloud.secretmanager.v1.SecretVersion;
import com.google.cloud.secretmanager.v1.UpdateSecretRequest;
import com.google.iam.v1.GetIamPolicyRequest;
import com.google.iam.v1.Policy;
import com.google.iam.v1.SetIamPolicyRequest;
import com.google.iam.v1.TestIamPermissionsRequest;
import com.google.iam.v1.TestIamPermissionsResponse;
import com.google.protobuf.ByteString;
import com.google.protobuf.Empty;
import com.google.protobuf.Timestamp;
import com.google.protobuf.util.Durations;
import com.google.protobuf.util.Timestamps;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.GcpGrpcController;
import io.floci.gcp.core.common.GcpResourceNames;
import io.floci.gcp.core.common.PageToken;
import io.floci.gcp.services.secretmanager.model.StoredSecret;
import io.floci.gcp.services.secretmanager.model.StoredSecretVersion;
import io.grpc.stub.StreamObserver;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

public class SecretManagerController extends SecretManagerServiceGrpc.SecretManagerServiceImplBase {

    private static final Logger LOG = Logger.getLogger(SecretManagerController.class);

    static final String REGIONAL_UNSUPPORTED =
            "Regional secrets (projects/*/locations/*) are not supported by the floci Secret Manager emulator";

    private final SecretManagerService service;

    SecretManagerController(SecretManagerService service) {
        this.service = service;
    }

    @Override
    public void createSecret(CreateSecretRequest request, StreamObserver<Secret> responseObserver) {
        LOG.infof("createSecret parent=%s secretId=%s", request.getParent(), request.getSecretId());
        try {
            String project = parentProject(request.getParent());
            String replicationType = request.getSecret().getReplication().hasUserManaged() ? "user_managed" : "automatic";
            StoredSecret stored = service.createSecret(project, request.getSecretId(),
                    secretFields(request.getSecret(), replicationType));
            responseObserver.onNext(toProto(stored));
            responseObserver.onCompleted();
        } catch (Exception e) {
            LOG.warnf("createSecret failed: %s", e.getMessage());
            GcpGrpcController.grpcError(responseObserver, e);
        }
    }

    @Override
    public void getSecret(GetSecretRequest request, StreamObserver<Secret> responseObserver) {
        LOG.debugf("getSecret name=%s", request.getName());
        try {
            StoredSecret stored = service.getSecret(secretName(request.getName()));
            responseObserver.onNext(toProto(stored));
            responseObserver.onCompleted();
        } catch (Exception e) {
            LOG.warnf("getSecret failed: %s", e.getMessage());
            GcpGrpcController.grpcError(responseObserver, e);
        }
    }

    @Override
    public void listSecrets(ListSecretsRequest request, StreamObserver<ListSecretsResponse> responseObserver) {
        LOG.debugf("listSecrets parent=%s", request.getParent());
        try {
            String project = parentProject(request.getParent());
            List<StoredSecret> all = service.listSecrets(project);
            PageToken.Page<StoredSecret> page = PageToken.paginate(all,
                    request.getPageSize(), request.getPageToken());
            ListSecretsResponse.Builder response = ListSecretsResponse.newBuilder();
            for (StoredSecret s : page.items()) {
                response.addSecrets(toProto(s));
            }
            if (page.nextPageToken() != null) {
                response.setNextPageToken(page.nextPageToken());
            }
            responseObserver.onNext(response.build());
            responseObserver.onCompleted();
        } catch (Exception e) {
            LOG.warnf("listSecrets failed: %s", e.getMessage());
            GcpGrpcController.grpcError(responseObserver, e);
        }
    }

    @Override
    public void updateSecret(UpdateSecretRequest request, StreamObserver<Secret> responseObserver) {
        LOG.debugf("updateSecret name=%s", request.getSecret().getName());
        try {
            Secret secret = request.getSecret();
            String replicationType = !secret.hasReplication() ? null
                    : secret.getReplication().hasUserManaged() ? "user_managed" : "automatic";
            StoredSecret stored = service.updateSecret(secretName(secret.getName()),
                    request.getUpdateMask().getPathsList(), secretFields(secret, replicationType));
            responseObserver.onNext(toProto(stored));
            responseObserver.onCompleted();
        } catch (Exception e) {
            LOG.warnf("updateSecret failed: %s", e.getMessage());
            GcpGrpcController.grpcError(responseObserver, e);
        }
    }

    @Override
    public void deleteSecret(DeleteSecretRequest request, StreamObserver<Empty> responseObserver) {
        LOG.infof("deleteSecret name=%s", request.getName());
        try {
            service.deleteSecret(secretName(request.getName()));
            responseObserver.onNext(Empty.getDefaultInstance());
            responseObserver.onCompleted();
        } catch (Exception e) {
            LOG.warnf("deleteSecret failed: %s", e.getMessage());
            GcpGrpcController.grpcError(responseObserver, e);
        }
    }

    @Override
    public void addSecretVersion(AddSecretVersionRequest request, StreamObserver<SecretVersion> responseObserver) {
        LOG.infof("addSecretVersion parent=%s", request.getParent());
        try {
            byte[] payload = request.hasPayload() ? request.getPayload().getData().toByteArray() : null;
            Long crc32c = request.getPayload().hasDataCrc32C() ? request.getPayload().getDataCrc32C() : null;
            StoredSecretVersion version = service.addSecretVersion(secretName(request.getParent()), payload, crc32c);
            responseObserver.onNext(toVersionProto(version));
            responseObserver.onCompleted();
        } catch (Exception e) {
            LOG.warnf("addSecretVersion failed: %s", e.getMessage());
            GcpGrpcController.grpcError(responseObserver, e);
        }
    }

    @Override
    public void getSecretVersion(GetSecretVersionRequest request, StreamObserver<SecretVersion> responseObserver) {
        LOG.debugf("getSecretVersion name=%s", request.getName());
        try {
            StoredSecretVersion version = service.getSecretVersion(secretVersionName(request.getName()));
            responseObserver.onNext(toVersionProto(version));
            responseObserver.onCompleted();
        } catch (Exception e) {
            LOG.warnf("getSecretVersion failed: %s", e.getMessage());
            GcpGrpcController.grpcError(responseObserver, e);
        }
    }

    @Override
    public void listSecretVersions(ListSecretVersionsRequest request,
            StreamObserver<ListSecretVersionsResponse> responseObserver) {
        LOG.debugf("listSecretVersions parent=%s", request.getParent());
        try {
            List<StoredSecretVersion> all = service.listSecretVersions(secretName(request.getParent()));
            PageToken.Page<StoredSecretVersion> page = PageToken.paginate(all,
                    request.getPageSize(), request.getPageToken());
            ListSecretVersionsResponse.Builder response = ListSecretVersionsResponse.newBuilder();
            for (StoredSecretVersion v : page.items()) {
                response.addVersions(toVersionProto(v));
            }
            if (page.nextPageToken() != null) {
                response.setNextPageToken(page.nextPageToken());
            }
            responseObserver.onNext(response.build());
            responseObserver.onCompleted();
        } catch (Exception e) {
            LOG.warnf("listSecretVersions failed: %s", e.getMessage());
            GcpGrpcController.grpcError(responseObserver, e);
        }
    }

    @Override
    public void accessSecretVersion(AccessSecretVersionRequest request,
            StreamObserver<AccessSecretVersionResponse> responseObserver) {
        LOG.debugf("accessSecretVersion name=%s", request.getName());
        try {
            StoredSecretVersion version = service.accessSecretVersion(secretVersionName(request.getName()));
            SecretPayload.Builder payloadBuilder = SecretPayload.newBuilder()
                    .setData(ByteString.copyFrom(version.getPayload()))
                    .setDataCrc32C(SecretManagerService.crc32c(version.getPayload()));
            responseObserver.onNext(AccessSecretVersionResponse.newBuilder()
                    .setName(version.getName())
                    .setPayload(payloadBuilder.build())
                    .build());
            responseObserver.onCompleted();
        } catch (Exception e) {
            LOG.warnf("accessSecretVersion failed: %s", e.getMessage());
            GcpGrpcController.grpcError(responseObserver, e);
        }
    }

    @Override
    public void disableSecretVersion(DisableSecretVersionRequest request,
            StreamObserver<SecretVersion> responseObserver) {
        LOG.infof("disableSecretVersion name=%s", request.getName());
        try {
            StoredSecretVersion version = service.disableSecretVersion(secretVersionName(request.getName()));
            responseObserver.onNext(toVersionProto(version));
            responseObserver.onCompleted();
        } catch (Exception e) {
            LOG.warnf("disableSecretVersion failed: %s", e.getMessage());
            GcpGrpcController.grpcError(responseObserver, e);
        }
    }

    @Override
    public void enableSecretVersion(EnableSecretVersionRequest request,
            StreamObserver<SecretVersion> responseObserver) {
        LOG.infof("enableSecretVersion name=%s", request.getName());
        try {
            StoredSecretVersion version = service.enableSecretVersion(secretVersionName(request.getName()));
            responseObserver.onNext(toVersionProto(version));
            responseObserver.onCompleted();
        } catch (Exception e) {
            LOG.warnf("enableSecretVersion failed: %s", e.getMessage());
            GcpGrpcController.grpcError(responseObserver, e);
        }
    }

    @Override
    public void destroySecretVersion(DestroySecretVersionRequest request,
            StreamObserver<SecretVersion> responseObserver) {
        LOG.infof("destroySecretVersion name=%s", request.getName());
        try {
            StoredSecretVersion version = service.destroySecretVersion(secretVersionName(request.getName()));
            responseObserver.onNext(toVersionProto(version));
            responseObserver.onCompleted();
        } catch (Exception e) {
            LOG.warnf("destroySecretVersion failed: %s", e.getMessage());
            GcpGrpcController.grpcError(responseObserver, e);
        }
    }

    @Override
    public void setIamPolicy(SetIamPolicyRequest request, StreamObserver<Policy> responseObserver) {
        LOG.debugf("setIamPolicy resource=%s", request.getResource());
        try {
            responseObserver.onNext(service.setIamPolicy(secretName(request.getResource()), request.getPolicy()));
            responseObserver.onCompleted();
        } catch (Exception e) {
            LOG.warnf("setIamPolicy failed: %s", e.getMessage());
            GcpGrpcController.grpcError(responseObserver, e);
        }
    }

    @Override
    public void getIamPolicy(GetIamPolicyRequest request, StreamObserver<Policy> responseObserver) {
        LOG.debugf("getIamPolicy resource=%s", request.getResource());
        try {
            responseObserver.onNext(service.getIamPolicy(secretName(request.getResource())));
            responseObserver.onCompleted();
        } catch (Exception e) {
            LOG.warnf("getIamPolicy failed: %s", e.getMessage());
            GcpGrpcController.grpcError(responseObserver, e);
        }
    }

    @Override
    public void testIamPermissions(TestIamPermissionsRequest request,
            StreamObserver<TestIamPermissionsResponse> responseObserver) {
        LOG.debugf("testIamPermissions resource=%s", request.getResource());
        try {
            responseObserver.onNext(TestIamPermissionsResponse.newBuilder()
                    .addAllPermissions(service.testIamPermissions(secretName(request.getResource()), request.getPermissionsList()))
                    .build());
            responseObserver.onCompleted();
        } catch (Exception e) {
            LOG.warnf("testIamPermissions failed: %s", e.getMessage());
            GcpGrpcController.grpcError(responseObserver, e);
        }
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    /** The writable fields of a {@code Secret}, refusing a timestamp or duration outside protobuf's range. */
    private static SecretFields secretFields(Secret secret, String replicationType) {
        Instant expireTime = null;
        if (secret.hasExpireTime()) {
            if (!Timestamps.isValid(secret.getExpireTime())) {
                throw GcpException.invalidArgument("Invalid value at 'secret.expire_time': out of range");
            }
            expireTime = Instant.ofEpochSecond(secret.getExpireTime().getSeconds(), secret.getExpireTime().getNanos());
        }
        Duration ttl = null;
        if (secret.hasTtl()) {
            if (!Durations.isValid(secret.getTtl())) {
                throw GcpException.invalidArgument("Invalid value at 'secret.ttl': out of range");
            }
            ttl = Duration.ofSeconds(secret.getTtl().getSeconds(), secret.getTtl().getNanos());
        }
        return new SecretFields(replicationType, secret.getLabelsMap(), secret.getAnnotationsMap(), expireTime, ttl);
    }

    private static Secret toProto(StoredSecret stored) {
        Secret.Builder builder = Secret.newBuilder()
                .setName(stored.getName())
                .setCreateTime(toTimestamp(stored.getCreateTime()));
        if ("user_managed".equals(stored.getReplicationType())) {
            builder.setReplication(Replication.newBuilder()
                    .setUserManaged(Replication.UserManaged.getDefaultInstance())
                    .build());
        } else {
            builder.setReplication(Replication.newBuilder()
                    .setAutomatic(Replication.Automatic.getDefaultInstance())
                    .build());
        }
        if (stored.getLabels() != null) {
            builder.putAllLabels(stored.getLabels());
        }
        if (stored.getAnnotations() != null) {
            builder.putAllAnnotations(stored.getAnnotations());
        }
        if (stored.getExpireTime() != null) {
            builder.setExpireTime(toTimestamp(stored.getExpireTime()));
        }
        return builder.build();
    }

    private static SecretVersion toVersionProto(StoredSecretVersion stored) {
        SecretVersion.Builder builder = SecretVersion.newBuilder()
                .setName(stored.getName())
                .setCreateTime(toTimestamp(stored.getCreateTime()))
                .setState(SecretVersion.State.valueOf(stored.getState()))
                .setClientSpecifiedPayloadChecksum(stored.getDataCrc32c() != null);
        if (stored.getDestroyTime() != null) {
            builder.setDestroyTime(toTimestamp(stored.getDestroyTime()));
        }
        return builder.build();
    }

    private static Timestamp toTimestamp(String isoTime) {
        if (isoTime == null) {
            return Timestamp.getDefaultInstance();
        }
        try {
            Instant instant = Instant.parse(isoTime);
            return Timestamp.newBuilder()
                    .setSeconds(instant.getEpochSecond())
                    .setNanos(instant.getNano())
                    .build();
        } catch (Exception e) {
            return Timestamp.getDefaultInstance();
        }
    }

    private static String parentProject(String parent) {
        String[] segments = splitResourceName(parent, "projects/{project}");
        return segments[1];
    }

    private static String secretName(String name) {
        String[] segments = splitResourceName(name, "projects/{project}/secrets/{secret}");
        return GcpResourceNames.secret(segments[1], segments[3]);
    }

    private static String secretVersionName(String name) {
        String[] segments = splitResourceName(name, "projects/{project}/secrets/{secret}/versions/{version}");
        return GcpResourceNames.secretVersion(segments[1], segments[3], segments[5]);
    }

    private static String[] splitResourceName(String name, String expected) {
        String[] segments = name.split("/", -1);
        if (matchesPattern(segments, expected)) {
            return segments;
        }
        String regional = "projects/{project}/locations/{location}" + expected.substring("projects/{project}".length());
        if (matchesPattern(segments, regional)) {
            throw GcpException.unimplemented(REGIONAL_UNSUPPORTED);
        }
        throw invalidResourceName(name, expected);
    }

    private static boolean matchesPattern(String[] segments, String pattern) {
        String[] parts = pattern.split("/");
        if (segments.length != parts.length) {
            return false;
        }
        for (int i = 0; i < parts.length; i++) {
            boolean variable = parts[i].startsWith("{");
            if (variable ? segments[i].isBlank() : !parts[i].equals(segments[i])) {
                return false;
            }
        }
        return true;
    }

    private static GcpException invalidResourceName(String name, String expected) {
        return GcpException.invalidArgument("Invalid resource name '" + name + "': expected " + expected);
    }
}
