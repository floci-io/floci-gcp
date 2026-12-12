package io.floci.gcp.services.bigtable;

import io.floci.gcp.core.common.ServiceUsageAdapter;

import java.util.Set;

/**
 * Data API requests act on tables, which {@code bigtable.proto} names with the
 * {@code bigtableadmin.googleapis.com/Table} type ({@code table_name}, {@code authorized_view_name}).
 */
final class BigtableServiceUsageAdapter implements ServiceUsageAdapter {

    @Override
    public Set<String> referenceDomains() {
        return Set.of("bigtableadmin.googleapis.com");
    }
}
