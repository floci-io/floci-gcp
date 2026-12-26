package io.floci.gcp.services.operations;

import io.floci.gcp.core.common.GcpException;

import java.util.List;
import java.util.Optional;

/**
 * A v1 API whose {@code google.longrunning.Operations} mixin is bound at
 * {@code /v1/{name=projects/*&#47;locations/*&#47;operations/*}}. Several APIs share that path on floci's
 * single port, so {@link LocationOperationsV1Controller} owns the route and asks each provider
 * whether it owns an operation.
 */
public interface LocationOperationsV1Provider {

    /** A controller registered on the owning service's descriptor; gates these operations like its routes. */
    Class<?> resourceClass();

    /** The API's host prefix, {@code eventarc} for {@code eventarc.googleapis.com}. */
    String api();

    /**
     * Whether a list that names no API by its host is answered with this API's operations. Only one
     * provider says yes: an SDK client cannot unpack another API's metadata types, so a list must
     * never mix APIs. Eventarc owned this route before it was shared, so it keeps unhinted lists.
     */
    default boolean listedWithoutHost() {
        return false;
    }

    /** The operation as REST JSON, when this API owns it. */
    Optional<String> find(String name);

    /**
     * Every operation this API owns under {@code projects/{project}/locations/{location}}. An API without this
     * method keeps the default, the answer operations.proto gives for it.
     */
    default List<Entry> list(String project, String location) {
        throw GcpException.unimplemented("The " + api() + " API cannot list operations");
    }

    /** Called only for an operation {@link #find} returned. The default is for an API without this method. */
    default void delete(String name) {
        throw GcpException.unimplemented("The " + api() + " API cannot delete operations");
    }

    /** Called only for an operation {@link #find} returned; cancellation is best effort (operations.proto). */
    void cancel(String name);

    record Entry(String name, String json) {}
}
