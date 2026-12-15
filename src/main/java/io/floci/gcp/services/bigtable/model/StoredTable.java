package io.floci.gcp.services.bigtable.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * A Bigtable table's metadata.
 *
 * @param name full table name, {@code projects/{project}/instances/{instance}/tables/{table}}
 * @param incarnation random per CreateTable, so a recreated table never sees an older table's rows
 * @param table serialized {@code google.bigtable.admin.v2.Table} holding the client-settable fields, without
 *              {@code name}
 * @param initialSplits the split keys given at creation, sorted and distinct
 * @param authorizedViews serialized {@code google.bigtable.admin.v2.AuthorizedView}s by view ID, sorted; empty
 *                        when the stored table predates authorized views
 */
@RegisterForReflection
public record StoredTable(String name, String incarnation, byte[] table, List<byte[]> initialSplits,
        Map<String, byte[]> authorizedViews) {

    public StoredTable {
        authorizedViews = authorizedViews == null ? Map.of() : new TreeMap<>(authorizedViews);
    }

    public StoredTable(String name, String incarnation, byte[] table, List<byte[]> initialSplits) {
        this(name, incarnation, table, initialSplits, Map.of());
    }

    public StoredTable withTable(byte[] newTable) {
        return new StoredTable(name, incarnation, newTable, initialSplits, authorizedViews);
    }

    public StoredTable withAuthorizedViews(Map<String, byte[]> newAuthorizedViews) {
        return new StoredTable(name, incarnation, table, initialSplits, newAuthorizedViews);
    }
}
