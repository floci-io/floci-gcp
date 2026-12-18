package io.floci.gcp.services.secretmanager;

import com.google.cloud.secretmanager.v1.AddSecretVersionRequest;
import com.google.cloud.secretmanager.v1.Secret;
import com.google.protobuf.util.Durations;
import com.google.protobuf.util.FieldMaskUtil;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.MediaTypes;
import io.floci.gcp.core.common.ProtoJsonBytes;
import io.floci.gcp.core.common.RestFieldNames;
import io.floci.gcp.services.iam.IamPolicyCodec;
import io.floci.gcp.services.secretmanager.model.StoredSecret;
import io.floci.gcp.services.secretmanager.model.StoredSecretVersion;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.math.BigDecimal;
import java.text.ParseException;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * REST controller for the Secret Manager v1 API (JSON transport).
 *
 * The GCP Terraform provider uses HTTP REST JSON to manage secrets via the
 * secret_manager_custom_endpoint. This controller exposes the same URL shapes
 * as the real secretmanager.googleapis.com API so the provider works unchanged.
 *
 * Path: /v1/projects/{project}/secrets/...
 * More specific than IamController's /v1/projects catch-all, so it wins.
 */
@Path("/v1/projects/{project}/secrets")
@ApplicationScoped
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class SecretManagerHttpController {

    private static final Logger LOG = Logger.getLogger(SecretManagerHttpController.class);

    @Inject
    SecretManagerService service;

    // ── Secrets ────────────────────────────────────────────────────────────────

    @POST
    public Response createSecret(@PathParam("project") String project,
                                 @QueryParam("secretId") String secretId,
                                 Map<String, Object> body) {
        LOG.debugf("REST createSecret project=%s secretId=%s", project, secretId);
        if (secretId == null || secretId.isBlank()) {
            return gcpError(400, "secretId is required", "INVALID_ARGUMENT");
        }
        try {
            StoredSecret stored = service.createSecret(project, secretId, secretFields(body, "automatic"));
            return Response.ok(toSecretJson(stored)).build();
        } catch (GcpException e) {
            return gcpError(grpcToHttpCode(e), e.getMessage(), e.getGrpcCode().name());
        }
    }

    @GET
    public Response listSecrets(@PathParam("project") String project) {
        LOG.debugf("REST listSecrets project=%s", project);
        try {
            List<StoredSecret> secrets = service.listSecrets(project);
            List<Map<String, Object>> list = secrets.stream()
                    .map(SecretManagerHttpController::toSecretJson)
                    .collect(Collectors.toList());
            return Response.ok(Map.of("secrets", list)).build();
        } catch (GcpException e) {
            return gcpError(grpcToHttpCode(e), e.getMessage(), e.getGrpcCode().name());
        }
    }

    @GET
    @Path("/{secretId}")
    public Response getSecret(@PathParam("project") String project,
                              @PathParam("secretId") String secretId) {
        LOG.debugf("REST getSecret project=%s secretId=%s", project, secretId);
        try {
            StoredSecret stored = service.getSecret("projects/" + project + "/secrets/" + secretId);
            return Response.ok(toSecretJson(stored)).build();
        } catch (GcpException e) {
            return gcpError(grpcToHttpCode(e), e.getMessage(), e.getGrpcCode().name());
        }
    }

    @PATCH
    @Path("/{secretId}")
    public Response updateSecret(@PathParam("project") String project,
                                 @PathParam("secretId") String secretId,
                                 @QueryParam("updateMask") String updateMask,
                                 Map<String, Object> body) {
        LOG.debugf("REST updateSecret project=%s secretId=%s", project, secretId);
        try {
            StoredSecret stored = service.updateSecret("projects/" + project + "/secrets/" + secretId,
                    updateMaskPaths(updateMask), secretFields(body, null));
            return Response.ok(toSecretJson(stored)).build();
        } catch (GcpException e) {
            return gcpError(grpcToHttpCode(e), e.getMessage(), e.getGrpcCode().name());
        }
    }

    @DELETE
    @Path("/{secretId}")
    public Response deleteSecret(@PathParam("project") String project,
                                 @PathParam("secretId") String secretId) {
        LOG.debugf("REST deleteSecret project=%s secretId=%s", project, secretId);
        try {
            service.deleteSecret("projects/" + project + "/secrets/" + secretId);
            return Response.ok(Map.of()).build();
        } catch (GcpException e) {
            return gcpError(grpcToHttpCode(e), e.getMessage(), e.getGrpcCode().name());
        }
    }

    // ── Versions ───────────────────────────────────────────────────────────────

    @POST
    @Path("/{secretId}:addVersion")
    public Response addSecretVersion(@PathParam("project") String project,
                                     @PathParam("secretId") String secretId,
                                     Map<String, Object> body) {
        LOG.debugf("REST addSecretVersion project=%s secretId=%s", project, secretId);
        try {
            String secretName = "projects/" + project + "/secrets/" + secretId;
            body = RestFieldNames.toJsonNames(body, AddSecretVersionRequest.getDescriptor());
            byte[] payload = extractPayloadData(body);
            Long crc32c = extractCrc32c(body);
            StoredSecretVersion version = service.addSecretVersion(secretName, payload, crc32c);
            return Response.ok(toVersionJson(version)).build();
        } catch (GcpException e) {
            return gcpError(grpcToHttpCode(e), e.getMessage(), e.getGrpcCode().name());
        }
    }

    @GET
    @Path("/{secretId}/versions")
    public Response listSecretVersions(@PathParam("project") String project,
                                       @PathParam("secretId") String secretId) {
        LOG.debugf("REST listSecretVersions project=%s secretId=%s", project, secretId);
        try {
            String secretName = "projects/" + project + "/secrets/" + secretId;
            List<StoredSecretVersion> versions = service.listSecretVersions(secretName);
            List<Map<String, Object>> list = versions.stream()
                    .map(SecretManagerHttpController::toVersionJson)
                    .collect(Collectors.toList());
            return Response.ok(Map.of("versions", list)).build();
        } catch (GcpException e) {
            return gcpError(grpcToHttpCode(e), e.getMessage(), e.getGrpcCode().name());
        }
    }

    @GET
    @Path("/{secretId}/versions/{version}")
    public Response getSecretVersion(@PathParam("project") String project,
                                     @PathParam("secretId") String secretId,
                                     @PathParam("version") String version) {
        LOG.debugf("REST getSecretVersion project=%s secretId=%s version=%s", project, secretId, version);
        try {
            String versionName = "projects/" + project + "/secrets/" + secretId + "/versions/" + version;
            StoredSecretVersion stored = service.getSecretVersion(versionName);
            return Response.ok(toVersionJson(stored)).build();
        } catch (GcpException e) {
            return gcpError(grpcToHttpCode(e), e.getMessage(), e.getGrpcCode().name());
        }
    }

    @GET
    @Path("/{secretId}/versions/{version}:access")
    public Response accessSecretVersion(@PathParam("project") String project,
                                        @PathParam("secretId") String secretId,
                                        @PathParam("version") String version) {
        LOG.debugf("REST accessSecretVersion project=%s secretId=%s version=%s", project, secretId, version);
        try {
            String versionName = "projects/" + project + "/secrets/" + secretId + "/versions/" + version;
            StoredSecretVersion stored = service.accessSecretVersion(versionName);
            return Response.ok(toAccessJson(stored)).build();
        } catch (GcpException e) {
            return gcpError(grpcToHttpCode(e), e.getMessage(), e.getGrpcCode().name());
        }
    }

    @POST
    @Path("/{secretId}/versions/{version}:destroy")
    public Response destroySecretVersion(@PathParam("project") String project,
                                         @PathParam("secretId") String secretId,
                                         @PathParam("version") String version,
                                         Map<String, Object> body) {
        LOG.debugf("REST destroySecretVersion project=%s secretId=%s version=%s", project, secretId, version);
        try {
            String versionName = "projects/" + project + "/secrets/" + secretId + "/versions/" + version;
            StoredSecretVersion stored = service.destroySecretVersion(versionName);
            return Response.ok(toVersionJson(stored)).build();
        } catch (GcpException e) {
            return gcpError(grpcToHttpCode(e), e.getMessage(), e.getGrpcCode().name());
        }
    }

    @POST
    @Path("/{secretId}/versions/{version}:disable")
    public Response disableSecretVersion(@PathParam("project") String project,
                                         @PathParam("secretId") String secretId,
                                         @PathParam("version") String version,
                                         Map<String, Object> body) {
        LOG.debugf("REST disableSecretVersion project=%s secretId=%s version=%s", project, secretId, version);
        try {
            String versionName = "projects/" + project + "/secrets/" + secretId + "/versions/" + version;
            StoredSecretVersion stored = service.disableSecretVersion(versionName);
            return Response.ok(toVersionJson(stored)).build();
        } catch (GcpException e) {
            return gcpError(grpcToHttpCode(e), e.getMessage(), e.getGrpcCode().name());
        }
    }

    @POST
    @Path("/{secretId}/versions/{version}:enable")
    public Response enableSecretVersion(@PathParam("project") String project,
                                        @PathParam("secretId") String secretId,
                                        @PathParam("version") String version,
                                        Map<String, Object> body) {
        LOG.debugf("REST enableSecretVersion project=%s secretId=%s version=%s", project, secretId, version);
        try {
            String versionName = "projects/" + project + "/secrets/" + secretId + "/versions/" + version;
            StoredSecretVersion stored = service.enableSecretVersion(versionName);
            return Response.ok(toVersionJson(stored)).build();
        } catch (GcpException e) {
            return gcpError(grpcToHttpCode(e), e.getMessage(), e.getGrpcCode().name());
        }
    }

    // ── IAM ───────────────────────────────────────────────────────────────────

    @GET
    @Path("/{secretId}:getIamPolicy")
    public Response getIamPolicy(@PathParam("project") String project,
                                 @PathParam("secretId") String secretId) {
        LOG.debugf("REST getIamPolicy project=%s secretId=%s", project, secretId);
        return Response.ok(IamPolicyCodec.toStoredPolicy(
                service.getIamPolicy(secretName(project, secretId)))).build();
    }

    @POST
    @Path("/{secretId}:getIamPolicy")
    public Response getIamPolicyWithPost() {
        return Response.status(Response.Status.METHOD_NOT_ALLOWED).build();
    }

    @POST
    @Path("/{secretId}:setIamPolicy")
    @SuppressWarnings("unchecked")
    public Response setIamPolicy(@PathParam("project") String project,
                                 @PathParam("secretId") String secretId,
                                 Map<String, Object> body) {
        LOG.debugf("REST setIamPolicy project=%s secretId=%s", project, secretId);
        Map<String, Object> policy = body != null ? (Map<String, Object>) body.get("policy") : null;
        return Response.ok(IamPolicyCodec.toStoredPolicy(service.setIamPolicy(
                secretName(project, secretId),
                IamPolicyCodec.toProtoPolicy(IamPolicyCodec.fromJsonMap(policy))))).build();
    }

    @GET
    @Path("/{secretId}:setIamPolicy")
    public Response setIamPolicyWithGet() {
        return Response.status(Response.Status.METHOD_NOT_ALLOWED).build();
    }

    @POST
    @Path("/{secretId}:testIamPermissions")
    @SuppressWarnings("unchecked")
    public Response testIamPermissions(@PathParam("project") String project,
                                       @PathParam("secretId") String secretId,
                                       Map<String, Object> body) {
        LOG.debugf("REST testIamPermissions project=%s secretId=%s", project, secretId);
        List<String> permissions = body != null ? (List<String>) body.get("permissions") : List.of();
        return Response.ok(Map.of("permissions", service.testIamPermissions(
                secretName(project, secretId), permissions != null ? permissions : List.of()))).build();
    }

    @GET
    @Path("/{secretId}:testIamPermissions")
    public Response testIamPermissionsWithGet() {
        return Response.status(Response.Status.METHOD_NOT_ALLOWED).build();
    }

    // ── JSON builders ──────────────────────────────────────────────────────────

    private static String secretName(String project, String secretId) {
        return "projects/" + project + "/secrets/" + secretId;
    }

    private static Map<String, Object> toSecretJson(StoredSecret stored) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("name", stored.getName());
        response.put("createTime", stored.getCreateTime());
        Map<String, Object> replication = new LinkedHashMap<>();
        if ("user_managed".equals(stored.getReplicationType())) {
            replication.put("userManaged", Map.of());
        } else {
            replication.put("automatic", Map.of());
        }
        response.put("replication", replication);
        if (stored.getLabels() != null && !stored.getLabels().isEmpty()) {
            response.put("labels", stored.getLabels());
        }
        if (stored.getExpireTime() != null) {
            response.put("expireTime", stored.getExpireTime());
        }
        if (stored.getAnnotations() != null && !stored.getAnnotations().isEmpty()) {
            response.put("annotations", stored.getAnnotations());
        }
        return response;
    }

    private static Map<String, Object> toVersionJson(StoredSecretVersion version) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("name", version.getName());
        response.put("createTime", version.getCreateTime());
        response.put("state", version.getState());
        if (version.getDestroyTime() != null) {
            response.put("destroyTime", version.getDestroyTime());
        }
        if (version.getDataCrc32c() != null) {
            response.put("clientSpecifiedPayloadChecksum", true);
        }
        return response;
    }

    private static Map<String, Object> toAccessJson(StoredSecretVersion version) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("name", version.getName());
        Map<String, Object> payload = new LinkedHashMap<>();
        if (version.getPayload() != null) {
            payload.put("data", Base64.getEncoder().encodeToString(version.getPayload()));
            payload.put("dataCrc32c", String.valueOf(SecretManagerService.crc32c(version.getPayload())));
        }
        response.put("payload", payload);
        return response;
    }

    // ── Request body helpers ───────────────────────────────────────────────────

    /**
     * The writable fields of a {@code Secret} in its JSON form, refusing a malformed one as Google does. A create
     * without {@code replication} gets {@code absentReplication}; an update leaves it null.
     */
    private static SecretFields secretFields(Map<String, Object> body, String absentReplication) {
        Map<String, Object> secret = body == null
                ? Map.of() : RestFieldNames.toJsonNames(body, Secret.getDescriptor());
        if (secret.get("ttl") != null && secret.get("expireTime") != null) {
            throw GcpException.invalidArgument("Invalid value at 'secret' (oneof), oneof field 'expiration' is "
                    + "already set. Cannot set 'expireTime'");
        }
        return new SecretFields(replicationType(secret, absentReplication), stringMap(secret, "labels"),
                stringMap(secret, "annotations"), timestamp(secret.get("expireTime")), duration(secret.get("ttl")));
    }

    private static Map<String, String> stringMap(Map<String, Object> secret, String field) {
        Object value = secret.get(field);
        if (value == null) {
            return null;
        }
        if (!(value instanceof Map<?, ?> map)) {
            throw GcpException.invalidArgument("Invalid value at 'secret." + field + "', expected an object");
        }
        Map<String, String> strings = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (!(entry.getValue() instanceof String string)) {
                throw GcpException.invalidArgument("Invalid value at 'secret." + field + "[" + entry.getKey()
                        + "]' (TYPE_STRING)");
            }
            strings.put(String.valueOf(entry.getKey()), string);
        }
        return strings;
    }

    /** An RFC 3339 timestamp, read strictly: a date that does not exist, such as February 30, is refused. */
    private static Instant timestamp(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return Instant.parse(String.valueOf(value));
        } catch (DateTimeException e) {
            throw GcpException.invalidArgument("Invalid value at 'secret.expire_time' "
                    + "(type.googleapis.com/google.protobuf.Timestamp), Field 'expireTime', Invalid time format: "
                    + value);
        }
    }

    private static Duration duration(Object value) {
        if (value == null) {
            return null;
        }
        try {
            // Qualified: java.time.Duration, imported, is the type this method returns.
            com.google.protobuf.Duration duration = Durations.parse(String.valueOf(value));
            return Duration.ofSeconds(duration.getSeconds(), duration.getNanos());
        } catch (ParseException | IllegalArgumentException e) {
            throw GcpException.invalidArgument("Invalid value at 'secret.ttl' "
                    + "(type.googleapis.com/google.protobuf.Duration), Field 'ttl', " + e.getMessage());
        }
    }

    /**
     * The paths of an {@code updateMask} query parameter, which names fields in either JSON or proto spelling. An
     * absent or blank parameter is no mask; an empty path within one is refused.
     */
    private static List<String> updateMaskPaths(String updateMask) {
        if (updateMask == null || updateMask.isBlank()) {
            return List.of();
        }
        List<String> paths = new ArrayList<>();
        for (String segment : updateMask.split(",", -1)) {
            String path = segment.trim();
            if (path.isEmpty()) {
                throw GcpException.invalidArgument("Request contains an invalid argument.");
            }
            paths.add(path.contains("_") ? path : FieldMaskUtil.fromJsonString(path).getPaths(0));
        }
        return paths;
    }

    /** The replication a {@code Secret} names, {@code absent} when it names none, refusing one that is not an object. */
    private static String replicationType(Map<String, Object> secret, String absent) {
        Object replication = secret.get("replication");
        if (replication == null) {
            return absent;
        }
        if (!(replication instanceof Map<?, ?> policy)) {
            throw GcpException.invalidArgument("Invalid value at 'secret.replication', expected an object");
        }
        return policy.containsKey("userManaged") ? "user_managed" : "automatic";
    }

    /** Returns null when the body has no payload. */
    @SuppressWarnings("unchecked")
    private static byte[] extractPayloadData(Map<String, Object> body) {
        if (body == null) {
            return null;
        }
        Map<String, Object> payload = (Map<String, Object>) body.get("payload");
        if (payload == null) {
            return null;
        }
        String data = (String) payload.get("data");
        if (data == null || data.isEmpty()) {
            return new byte[0];
        }
        return ProtoJsonBytes.decode(data, "payload.data");
    }

    @SuppressWarnings("unchecked")
    private static Long extractCrc32c(Map<String, Object> body) {
        if (body == null) {
            return null;
        }
        Map<String, Object> payload = (Map<String, Object>) body.get("payload");
        if (payload == null) {
            return null;
        }
        Object crc = payload.get("dataCrc32c");
        if (crc == null) {
            return null;
        }
        try {
            if (crc instanceof String text) {
                return Long.parseLong(text);
            }
            if (crc instanceof Number number) {
                return new BigDecimal(number.toString()).longValueExact();
            }
        } catch (NumberFormatException | ArithmeticException e) {
            LOG.debugf("Refused dataCrc32c %s: %s", crc, e.getMessage());
        }
        throw GcpException.invalidArgument("Invalid value at 'payload.data_crc32c' (TYPE_INT64), "
                + (crc instanceof String ? "\"" + crc + "\"" : crc));
    }

    private static Response gcpError(int code, String message, String status) {
        return Response.status(code)
                .entity(Map.of("error", Map.of(
                        "code", code,
                        "message", message != null ? message : "",
                        "status", status)))
                .build();
    }

    private static int grpcToHttpCode(GcpException e) {
        return switch (e.getGrpcCode().value()) {
            case 5 -> 404;
            case 6 -> 409;
            case 7 -> 403;
            case 3, 9 -> 400;
            default -> 500;
        };
    }
}
