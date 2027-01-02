package io.floci.gcp.services.compute;

import io.floci.gcp.core.common.GcpException;
import tools.jackson.databind.node.ObjectNode;
import java.util.Map;

/** Resource-specific validation runs against a private transactional project snapshot. */
public interface ComputeResourceHandler {
    boolean handles(String collection);
    void create(ComputeService.Context context, ObjectNode resource);
    default void update(ComputeService.Context context, ObjectNode resource, ObjectNode input, String verb) {
        throw GcpException.unimplemented("Updating " + context.collection() + " is not implemented");
    }
    /** The {@code operationType} an update of {@code input} reports. */
    default String updateOperationType(ComputeService.Context context, ObjectNode input, String verb) { return "update"; }
    default void action(ComputeService.Context context, ObjectNode resource, String action,
                        ObjectNode input, Map<String, String> query) {
        throw GcpException.unimplemented("Action " + action + " is not implemented for " + context.collection());
    }
    /** The {@code operationType} an action reports. */
    default String actionOperationType(ComputeService.Context context, String action) { return action; }
    /** The HTTP method a custom action takes. */
    default String actionVerb(String action) { return "POST"; }
    /** A read below a resource, such as {@code getRouterStatus}. */
    default ObjectNode read(ComputeService.Context context, ObjectNode resource, String action, Map<String, String> query) {
        throw GcpException.unimplemented("Unsupported read action: " + action);
    }
    default void delete(ComputeService.Context context, ObjectNode resource) {}
}
