package io.floci.gcp.services.bigtable.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

/**
 * A Bigtable table's metadata.
 *
 * @param name full table name, {@code projects/{project}/instances/{instance}/tables/{table}}
 * @param incarnation random per CreateTable, so a recreated table never sees an older table's rows
 * @param table serialized {@code google.bigtable.admin.v2.Table} holding the client-settable fields, without
 *              {@code name}
 * @param initialSplits the split keys given at creation, sorted and distinct
 */
@RegisterForReflection
public record StoredTable(String name, String incarnation, byte[] table, List<byte[]> initialSplits) {
}
