package io.floci.gcp.services.iam.authorization;

import com.google.protobuf.Message;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.iam.IamPolicy;
import io.floci.gcp.services.iam.IamResource;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Service-owned authorization contract. Implementations are CDI beans discovered by the registry.
 * Both transports must map to the same operation table. Unknown operations must throw, never return
 * an empty check list. An empty list is reserved for explicitly permission-free operations such as
 * testIamPermissions, whose result is evaluated separately.
 */
public interface IamAuthorizationAdapter {
    String serviceName();

    Set<Class<?>> restControllers();

    Set<String> grpcServices();

    IamOperation restOperation(String method, Map<String, String> path, JsonNode body);

    /**
     * The path parameters that the REST controllers take as sent ({@code @Encoded}). {@link #restOperation} gets
     * them without decoding too, so a request is checked on the resource it reaches.
     */
    default Set<String> encodedPathParameters() {
        return Set.of();
    }

    IamOperation grpcOperation(String method, JsonNode request);

    default IamOperation grpcOperation(String method, Message request) {
        throw unsupported("gRPC operation " + method);
    }

    /** A service-owned mapping for requests that share a resource across a gRPC stream. */
    default Optional<GrpcStreamAuthorization> grpcStreamAuthorization(String method) {
        return Optional.empty();
    }

    @FunctionalInterface
    interface GrpcStreamAuthorization {
        IamOperation requestOperation(Message request, IamOperation previous);
    }

    List<IamPermissionCheck> checks(IamOperation operation);

    Optional<IamResource> resource(String name);

    Map<String, Set<String>> roles();

    /**
     * The Admin Activity audit entry this operation writes, or empty when the service does not audit it.
     * Called before the call runs and again after it, so a resource created or deleted by the call is
     * described from whichever side it exists on.
     */
    default Optional<AuditedMethod> auditedMethod(IamOperation operation, AuditRequest request) {
        return Optional.empty();
    }

    /**
     * The names of the operations {@link #auditedMethod} may describe. Transports check it before they
     * read the request body, so a call that is not audited costs nothing more.
     */
    default Set<String> auditedOperations() {
        return Set.of();
    }

    /** Builds the service's permission-denied response for a failed check. */
    default GcpException permissionDenied(IamPermissionCheck check) {
        return GcpException.permissionDenied("Permission " + check.permission()
                + " denied on " + check.resource().name());
    }

    /** Whether the shared IAM gRPC mixin implements this method for the resource. */
    default boolean supportsIamPolicyMethod(String method, String resource) {
        return true;
    }

    /** Whether this service evaluates policies for this credential class in enforce mode. */
    default boolean requiresPolicyEvaluation(IamIdentityKind identityKind) {
        return identityKind == IamIdentityKind.FLOCI_SERVICE_ACCOUNT
                || identityKind == IamIdentityKind.FLOCI_FEDERATED;
    }

    /** Service-specific binding constraints, applied on writes and before evaluation without I/O. */
    default void validatePolicy(String resource, IamPolicy policy) {
        // Adapters without additional binding constraints use the shared structural validation.
    }

    /** Exact supported-service slices of the basic roles, never inferred from permission suffixes. */
    default Map<String, Set<String>> basicRoles() {
        return Map.of();
    }

    default IamResource requireResource(String name) {
        return resource(name).orElseThrow(() -> unsupported("resource " + name));
    }

    default GcpException unsupported(String detail) {
        return GcpException.failedPrecondition("IAM enforcement has no mapping for " + serviceName() + " " + detail);
    }
}
