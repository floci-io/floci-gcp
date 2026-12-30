package io.floci.gcp.services.compute;

import io.vertx.core.http.HttpConnection;

import java.util.Optional;

/** Finds the metadata server callers that are not Compute instances. */
public interface MetadataCallerResolver {

    /** The caller at the other end of {@code connection}, whose two addresses are known. */
    Optional<MetadataCaller> resolve(HttpConnection connection);
}
