package io.floci.gcp.services.bigtable;

import com.google.bigtable.admin.v2.AuthorizedView;
import com.google.bigtable.admin.v2.ChangeStreamConfig;
import com.google.bigtable.admin.v2.CheckConsistencyRequest;
import com.google.bigtable.admin.v2.CheckConsistencyResponse;
import com.google.bigtable.admin.v2.ColumnFamily;
import com.google.bigtable.admin.v2.CreateTableRequest;
import com.google.bigtable.admin.v2.DeleteTableRequest;
import com.google.bigtable.admin.v2.DropRowRangeRequest;
import com.google.bigtable.admin.v2.GcRule;
import com.google.bigtable.admin.v2.GenerateConsistencyTokenRequest;
import com.google.bigtable.admin.v2.GenerateConsistencyTokenResponse;
import com.google.bigtable.admin.v2.GetTableRequest;
import com.google.bigtable.admin.v2.ListTablesRequest;
import com.google.bigtable.admin.v2.ListTablesResponse;
import com.google.bigtable.admin.v2.ModifyColumnFamiliesRequest;
import com.google.bigtable.admin.v2.Table;
import com.google.bigtable.admin.v2.Type;
import com.google.bigtable.admin.v2.UpdateTableMetadata;
import com.google.bigtable.admin.v2.UpdateTableRequest;
import com.google.iam.v1.GetIamPolicyRequest;
import com.google.iam.v1.Policy;
import com.google.iam.v1.SetIamPolicyRequest;
import com.google.iam.v1.TestIamPermissionsRequest;
import com.google.iam.v1.TestIamPermissionsResponse;
import com.google.longrunning.Operation;
import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Duration;
import com.google.protobuf.FieldMask;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.google.protobuf.util.Durations;
import com.google.protobuf.util.Timestamps;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.floci.gcp.core.common.LocationCatalog;
import io.floci.gcp.services.bigtable.model.StoredTable;
import io.floci.gcp.services.iam.IamPolicyCodec;
import io.floci.gcp.services.iam.IamService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.locks.Lock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Table metadata of {@code google.bigtable.admin.v2.BigtableTableAdmin}. Instances are implicit: any
 * {@code projects/{project}/instances/{instance}} works.
 *
 * <p>Invariant: every table mutation (create, update, delete, column-family changes, DropRowRange) reads, checks
 * and writes the stored table and its rows under the table's write lock, so it never interleaves with another table
 * mutation or with a row mutation (see {@link BigtableLocks}). Reads take no lock: a stored table is an immutable
 * value.
 */
@ApplicationScoped
public class BigtableTableService {

    private static final Logger LOG = Logger.getLogger(BigtableTableService.class);

    // Project and instance segments exclude control characters and line separators, so names log as one line.
    private static final String SEGMENT = "[^/\\p{Cc}\\p{Zl}\\p{Zp}]+";
    private static final Pattern INSTANCE_NAME = Pattern.compile("projects/" + SEGMENT + "/instances/" + SEGMENT);
    private static final Pattern TABLE_NAME = Pattern.compile(
            "(projects/" + SEGMENT + "/instances/" + SEGMENT + ")/tables/([^/]*)");
    static final Pattern TABLE_ID = Pattern.compile("[_a-zA-Z0-9][-_.a-zA-Z0-9]*");
    /** Backups and schema bundles, by their position in the name, not by a project or instance ID. */
    private static final Pattern UNSUPPORTED_POLICY_RESOURCE = Pattern.compile("projects/" + SEGMENT + "/instances/"
            + SEGMENT + "/(clusters/[^/]+/backups|tables/[^/]+/schemaBundles)/.*");
    /** An authorized view, by its position in the name. */
    private static final Pattern VIEW_RESOURCE = Pattern.compile("projects/" + SEGMENT + "/instances/" + SEGMENT
            + "/tables/[^/]+/authorizedViews/.*");
    static final int MAX_TABLE_ID_LENGTH = 50;
    private static final Pattern FAMILY_ID = Pattern.compile("[-_.a-zA-Z0-9]+");
    private static final int MAX_FAMILY_ID_LENGTH = 64;
    private static final int MAX_GC_RULE_BYTES = 500;
    private static final Pattern PERMISSION = Pattern.compile("[a-zA-Z0-9]+\\.[a-zA-Z0-9]+\\.[a-zA-Z0-9]+");
    /**
     * The permissions TestIamPermissions accepts on an authorized view. Bigtable rejects the other
     * {@code bigtable.authorizedViews.*} permissions there, {@code create} and {@code list}.
     */
    private static final Set<String> VIEW_PERMISSIONS = Set.of(
            "bigtable.authorizedViews.delete", "bigtable.authorizedViews.get", "bigtable.authorizedViews.getIamPolicy",
            "bigtable.authorizedViews.mutateRows", "bigtable.authorizedViews.readRows",
            "bigtable.authorizedViews.sampleRowKeys", "bigtable.authorizedViews.setIamPolicy",
            "bigtable.authorizedViews.update");
    /**
     * The permissions TestIamPermissions accepts on a table: its own, except {@code create}, {@code list} and
     * {@code undelete}, which Bigtable rejects there, and those of its authorized views.
     */
    private static final Set<String> TABLE_PERMISSIONS = Stream.concat(Stream.of(
            "bigtable.tables.checkConsistency", "bigtable.tables.delete", "bigtable.tables.generateConsistencyToken",
            "bigtable.tables.get", "bigtable.tables.getIamPolicy", "bigtable.tables.mutateRows",
            "bigtable.tables.readRows", "bigtable.tables.sampleRowKeys", "bigtable.tables.setIamPolicy",
            "bigtable.tables.update", "bigtable.authorizedViews.create", "bigtable.authorizedViews.list"),
            VIEW_PERMISSIONS.stream()).collect(Collectors.toUnmodifiableSet());
    private static final Pattern BACKUP_LOCATION = Pattern.compile("projects/[^/]+/locations/([^/]+)");
    private static final LocationCatalog LOCATIONS = LocationCatalog.lenient();
    private static final Set<String> RESERVED_ROW_KEY_FIELDS = Set.of("_key", "_timestamp");
    private static final Set<Type.KindCase> ROW_KEY_FIELD_KINDS = EnumSet.of(Type.KindCase.BYTES_TYPE,
            Type.KindCase.STRING_TYPE, Type.KindCase.INT64_TYPE, Type.KindCase.TIMESTAMP_TYPE);

    private static final Set<String> UPDATABLE_TABLE_FIELDS = Set.of(
            "change_stream_config", "change_stream_config.retention_period", "deletion_protection",
            "row_key_schema", "automated_backup_policy", "automated_backup_policy.retention_period",
            "automated_backup_policy.frequency", "automated_backup_policy.locations",
            "automated_backup_policy.keep_hot_duration", "automated_backup_policy.disabled",
            "tiered_storage_config");

    private final StorageBackend<String, StoredTable> tableStore;
    private final BigtableRowStore rows;
    private final BigtableLocks locks;
    private final IamService iamService;
    private final boolean writeBehind;

    @Inject
    public BigtableTableService(StorageFactory storageFactory, BigtableRowStore rows, BigtableLocks locks,
            IamService iamService) {
        this(storageFactory.createGlobal(BigtableService.STORAGE_SERVICE, "bigtable-tables.json",
                new TypeReference<Map<String, StoredTable>>() {}), rows, locks, iamService,
                "hybrid".equals(storageFactory.mode(BigtableService.STORAGE_SERVICE)));
        storageFactory.afterLoad(this::rebuildRowIndexes);
    }

    BigtableTableService(StorageBackend<String, StoredTable> tableStore, BigtableRowStore rows,
            BigtableLocks locks, IamService iamService) {
        this(tableStore, rows, locks, iamService, false);
    }

    /**
     * @param writeBehind whether the stores write their files in the background ({@code hybrid}), so a change one
     *                    store relies on must be checkpointed before the other store's change
     */
    BigtableTableService(StorageBackend<String, StoredTable> tableStore, BigtableRowStore rows,
            BigtableLocks locks, IamService iamService, boolean writeBehind) {
        this.tableStore = tableStore;
        this.writeBehind = writeBehind;
        this.rows = rows;
        this.locks = locks;
        this.iamService = iamService;
        iamService.registerPolicyResourceResolver("projects/*/instances/*/tables/*", this::requireTable);
        // Here rather than in the view service, which the container creates only on the first view admin RPC.
        iamService.registerPolicyResourceResolver("projects/*/instances/*/tables/*/authorizedViews/*",
                name -> BigtableAuthorizedViewService.requireView(this, name));
    }

    /** Indexes the rows of every table and deletes the rows of tables that no longer exist. */
    void rebuildRowIndexes() {
        rows.rebuild(tableStore.scan(name -> true).stream().map(BigtableRowStore::prefix)
                .collect(Collectors.toSet()));
    }

    public Table createTable(CreateTableRequest request) {
        String parent = requireInstanceName(request.getParent());
        String tableId = request.getTableId();
        if (tableId.length() > MAX_TABLE_ID_LENGTH || !TABLE_ID.matcher(tableId).matches()) {
            throw BigtableErrors.invalidArgument("Invalid table ID \"" + tableId + "\": must match "
                    + TABLE_ID.pattern() + " and be at most " + MAX_TABLE_ID_LENGTH + " characters");
        }
        if (!request.hasTable()) {
            throw BigtableErrors.invalidArgument("table is required");
        }
        String name = parent + "/tables/" + tableId;
        Table schema = newSchema(request.getTable());
        List<byte[]> splits = initialSplits(request.getInitialSplitsList());
        Lock lock = locks.table(name).writeLock();
        lock.lock();
        try {
            if (tableStore.get(name).isPresent()) {
                throw BigtableErrors.tableAlreadyExists(name);
            }
            StoredTable stored = new StoredTable(name, UUID.randomUUID().toString(), schema.toByteArray(), splits);
            // A policy left by an earlier table of this name, as when only the IAM store survived a restart, must
            // not apply to the new one; its removal is durable before the table is published.
            iamService.createResourceAndPolicy(name, null, removeOldPolicy -> {
                removeOldPolicy.run();
                tableStore.put(name, stored);
                return stored;
            });
            // A new table goes before its rows: the startup sweep deletes rows of a table missing from its file.
            if (writeBehind) {
                tableStore.checkpoint();
            }
            LOG.infof("createTable name=%s families=%s", name, schema.getColumnFamiliesMap().keySet());
            Table.Builder created = render(stored, Table.View.FULL).toBuilder();
            request.getTable().getColumnFamiliesMap().forEach((id, family) -> {
                if (family.hasGcRule() && family.getGcRule().getRuleCase() == GcRule.RuleCase.RULE_NOT_SET) {
                    created.putColumnFamilies(id, created.getColumnFamiliesOrThrow(id).toBuilder()
                            .setGcRule(family.getGcRule()).build());
                }
            });
            return created.build();
        } finally {
            lock.unlock();
        }
    }

    public Table getTable(GetTableRequest request) {
        String name = requireTableName(request.getName());
        Table.View view = requireView(request.getView(), Table.View.SCHEMA_VIEW);
        return render(requireTable(name), view);
    }

    /** Sorted by name. The page token names the last table returned and the first request's page size. */
    public ListTablesResponse listTables(ListTablesRequest request) {
        String parent = requireInstanceName(request.getParent());
        if (request.getPageSize() < 0) {
            throw BigtableErrors.invalidArgument("page_size must not be negative");
        }
        Table.View view = requireView(request.getView(), Table.View.VIEW_UNSPECIFIED);
        if (view == Table.View.FULL) {
            throw BigtableErrors.unimplemented("Operation is not implemented, or supported, or enabled.");
        }
        int pageSize = request.getPageSize();
        String prefix = parent + "/tables/";
        String after = null;
        if (!request.getPageToken().isEmpty()) {
            PageCursor cursor = PageCursor.decode(request.getPageToken(), prefix);
            if (pageSize != 0 && pageSize != cursor.pageSize()) {
                throw BigtableErrors.invalidArgument("page_size must match the first request's page_size");
            }
            pageSize = cursor.pageSize();
            after = cursor.lastName();
        }
        String lastExclusive = after;
        List<StoredTable> tables = new ArrayList<>(tableStore.scan(k -> k.startsWith(prefix)
                && (lastExclusive == null || k.compareTo(lastExclusive) > 0)));
        tables.sort(Comparator.comparing(StoredTable::name));

        ListTablesResponse.Builder response = ListTablesResponse.newBuilder();
        int count = pageSize == 0 ? tables.size() : Math.min(pageSize, tables.size());
        for (int i = 0; i < count; i++) {
            response.addTables(renderListed(tables.get(i), view));
        }
        if (count < tables.size()) {
            response.setNextPageToken(new PageCursor(tables.get(count - 1).name(), pageSize).encode());
        }
        return response.build();
    }

    /** Applies the update and answers with a completed operation, so clients never poll. */
    public Operation updateTable(UpdateTableRequest request) {
        Instant start = Instant.now();
        String name = requireTableName(request.getTable().getName());
        List<String> paths = request.getUpdateMask().getPathsList();
        if (paths.isEmpty()) {
            throw BigtableErrors.invalidArgument("update_mask must not be empty");
        }
        for (String path : paths) {
            if (path.equals("column_families") || path.startsWith("column_families.")) {
                throw BigtableErrors.unimplemented(
                        "UpdateTable does not update column_families; use ModifyColumnFamilies");
            }
            if (!UPDATABLE_TABLE_FIELDS.contains(path)) {
                throw BigtableErrors.invalidArgument("Unsupported update_mask path \"" + path + "\"");
            }
        }
        Lock lock = locks.table(name).writeLock();
        lock.lock();
        try {
            StoredTable stored = requireTable(name);
            Table current = schemaOf(stored);
            Table.Builder updated = current.toBuilder();
            for (String path : paths) {
                update(path, request.getTable(), updated);
            }
            checkRowKeySchemaChange(current, updated, request.getIgnoreWarnings());
            if (!current.hasRowKeySchema() && updated.hasRowKeySchema()) {
                checkRowKeySchema(updated.getRowKeySchema(), updated.getColumnFamiliesMap().keySet());
            }
            checkSettings(updated);
            StoredTable next = stored.withTable(updated.build().toByteArray());
            tableStore.put(name, next);
            LOG.infof("updateTable name=%s paths=%s", name, paths);
            return Operation.newBuilder()
                    .setName("operations/" + name + "/operations/" + UUID.randomUUID())
                    .setMetadata(pack(UpdateTableMetadata.getDescriptor(), UpdateTableMetadata.newBuilder()
                            .setName(name)
                            .setStartTime(Timestamps.fromMillis(start.toEpochMilli()))
                            .setEndTime(Timestamps.fromMillis(Instant.now().toEpochMilli()))
                            .build()))
                    .setDone(true)
                    .setResponse(pack(Table.getDescriptor(), render(next, Table.View.FULL)))
                    .build();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Applies one update_mask path with FieldMaskUtil's replace semantics: a path naming a message replaces it, or
     * clears it when the request leaves it unset; a nested path changes that field of the message only if either
     * side has the message. Written out because FieldMaskUtil reads fields reflectively, which a native image
     * supports only for registered classes.
     */
    private static void update(String path, Table source, Table.Builder target) {
        switch (path) {
            case "deletion_protection" -> target.setDeletionProtection(source.getDeletionProtection());
            case "change_stream_config" -> {
                if (source.hasChangeStreamConfig()) {
                    target.setChangeStreamConfig(source.getChangeStreamConfig());
                } else {
                    target.clearChangeStreamConfig();
                }
            }
            case "change_stream_config.retention_period" -> {
                if (source.hasChangeStreamConfig() || target.hasChangeStreamConfig()) {
                    ChangeStreamConfig config = source.getChangeStreamConfig();
                    if (config.hasRetentionPeriod()) {
                        target.getChangeStreamConfigBuilder().setRetentionPeriod(config.getRetentionPeriod());
                    } else {
                        target.getChangeStreamConfigBuilder().clearRetentionPeriod();
                    }
                }
            }
            case "row_key_schema" -> {
                if (source.hasRowKeySchema()) {
                    target.setRowKeySchema(source.getRowKeySchema());
                } else {
                    target.clearRowKeySchema();
                }
            }
            case "automated_backup_policy" -> {
                if (source.hasAutomatedBackupPolicy()) {
                    target.setAutomatedBackupPolicy(source.getAutomatedBackupPolicy());
                } else {
                    target.clearAutomatedBackupPolicy();
                }
            }
            case "automated_backup_policy.retention_period" -> {
                if (source.hasAutomatedBackupPolicy() || target.hasAutomatedBackupPolicy()) {
                    Table.AutomatedBackupPolicy policy = source.getAutomatedBackupPolicy();
                    if (policy.hasRetentionPeriod()) {
                        target.getAutomatedBackupPolicyBuilder().setRetentionPeriod(policy.getRetentionPeriod());
                    } else {
                        target.getAutomatedBackupPolicyBuilder().clearRetentionPeriod();
                    }
                }
            }
            case "automated_backup_policy.frequency" -> {
                if (source.hasAutomatedBackupPolicy() || target.hasAutomatedBackupPolicy()) {
                    Table.AutomatedBackupPolicy policy = source.getAutomatedBackupPolicy();
                    if (policy.hasFrequency()) {
                        target.getAutomatedBackupPolicyBuilder().setFrequency(policy.getFrequency());
                    } else {
                        target.getAutomatedBackupPolicyBuilder().clearFrequency();
                    }
                }
            }
            case "automated_backup_policy.locations" -> {
                if (source.hasAutomatedBackupPolicy() || target.hasAutomatedBackupPolicy()) {
                    target.getAutomatedBackupPolicyBuilder().clearLocations()
                            .addAllLocations(source.getAutomatedBackupPolicy().getLocationsList());
                }
            }
            case "automated_backup_policy.keep_hot_duration" -> {
                if (source.hasAutomatedBackupPolicy() || target.hasAutomatedBackupPolicy()) {
                    Table.AutomatedBackupPolicy policy = source.getAutomatedBackupPolicy();
                    if (policy.hasKeepHotDuration()) {
                        target.getAutomatedBackupPolicyBuilder().setKeepHotDuration(policy.getKeepHotDuration());
                    } else {
                        target.getAutomatedBackupPolicyBuilder().clearKeepHotDuration();
                    }
                }
            }
            case "automated_backup_policy.disabled" -> {
                if (source.hasAutomatedBackupPolicy() || target.hasAutomatedBackupPolicy()) {
                    target.getAutomatedBackupPolicyBuilder()
                            .setDisabled(source.getAutomatedBackupPolicy().getDisabled());
                }
            }
            case "tiered_storage_config" -> {
                if (source.hasTieredStorageConfig()) {
                    target.setTieredStorageConfig(source.getTieredStorageConfig());
                } else {
                    target.clearTieredStorageConfig();
                }
            }
            default -> throw BigtableErrors.invalidArgument("Unsupported update_mask path \"" + path + "\"");
        }
    }

    /**
     * {@code message} in an {@code Any} of {@code type}. Unlike {@link Any#pack}, this reads no field accessors,
     * which a native image supports only for registered classes; operation metadata and responses are not.
     */
    static Any pack(Descriptor type, Message message) {
        return Any.newBuilder().setTypeUrl("type.googleapis.com/" + type.getFullName())
                .setValue(message.toByteString()).build();
    }

    public void deleteTable(DeleteTableRequest request) {
        String name = requireTableName(request.getName());
        Lock lock = locks.table(name).writeLock();
        lock.lock();
        try {
            StoredTable stored = tableStore.get(name).orElseThrow(() -> BigtableErrors.failedToRead(name));
            Table schema = schemaOf(stored);
            if (schema.getDeletionProtection()) {
                throw BigtableErrors.tableProtected(name);
            }
            if (schema.hasChangeStreamConfig()) {
                throw BigtableErrors.failedPrecondition("Unable to delete table " + name + " because the change"
                        + " stream is enabled. Update the table to disable the change stream and try again.");
            }
            List<String> policyResources = new ArrayList<>();
            policyResources.add(name);
            for (byte[] view : stored.authorizedViews().values()) {
                AuthorizedView parsed = BigtableAuthorizedViewService.parse(view);
                if (parsed.getDeletionProtection()) {
                    throw BigtableErrors.tableHasProtectedView(name, parsed.getName());
                }
                policyResources.add(parsed.getName());
            }
            // The policies of the table and its views go under their locks, so a table or view created again under the
            // same name starts without the old bindings. Rows go after the table, and outside the policy locks: a
            // crash in between leaves rows the startup sweep deletes.
            iamService.withPolicyLocks(policyResources, () -> {
                iamService.deleteResourceAndPolicy(name, () -> {
                    tableStore.delete(name);
                    if (writeBehind) {
                        tableStore.checkpoint();
                    }
                    policyResources.subList(1, policyResources.size()).forEach(iamService::deletePolicy);
                });
                return null;
            });
            rows.dropTable(stored);
            LOG.infof("deleteTable name=%s", name);
        } finally {
            lock.unlock();
        }
    }

    /** Deletes the rows with a key prefix, or every row. */
    public void dropRowRange(DropRowRangeRequest request) {
        String name = requireTableName(request.getName());
        ByteString prefix = switch (request.getTargetCase()) {
            case ROW_KEY_PREFIX -> {
                if (request.getRowKeyPrefix().isEmpty()) {
                    throw BigtableErrors.invalidArgument("Prefix cannot be zero length");
                }
                yield request.getRowKeyPrefix();
            }
            case DELETE_ALL_DATA_FROM_TABLE -> request.getDeleteAllDataFromTable() ? ByteString.EMPTY : null;
            case TARGET_NOT_SET -> throw BigtableErrors.invalidArgument(
                    "One of row_key_prefix or delete_all_data_from_table must be set");
        };
        Lock lock = locks.table(name).writeLock();
        lock.lock();
        try {
            StoredTable stored = requireTable(name);
            if (prefix != null) {
                rows.deleteRows(stored, prefix);
                LOG.infof("dropRowRange name=%s prefix=%s", name, BigtableRowStore.hex(prefix));
            }
        } finally {
            lock.unlock();
        }
    }

    /** Applies the modifications in order, all or none. */
    public Table modifyColumnFamilies(ModifyColumnFamiliesRequest request) {
        String name = requireTableName(request.getName());
        if (request.getModificationsCount() == 0) {
            throw BigtableErrors.invalidArgument("modifications must not be empty");
        }
        Lock lock = locks.table(name).writeLock();
        lock.lock();
        try {
            StoredTable stored = requireTable(name);
            Table current = schemaOf(stored);
            TreeMap<String, ColumnFamily> families = new TreeMap<>(current.getColumnFamiliesMap());
            Set<String> dropped = new HashSet<>();
            boolean created = false;
            for (ModifyColumnFamiliesRequest.Modification modification : request.getModificationsList()) {
                String id = modification.getId();
                switch (modification.getModCase()) {
                    case CREATE -> {
                        ColumnFamily family = newFamily(id, modification.getCreate());
                        if (families.containsKey(id)) {
                            throw BigtableErrors.familyAlreadyExists(id);
                        }
                        families.put(id, family);
                        created = true;
                    }
                    case UPDATE -> {
                        ColumnFamily existing = families.get(id);
                        if (existing == null) {
                            throw BigtableErrors.familyNotFound(id);
                        }
                        families.put(id, updatedFamily(existing, modification.getUpdate(),
                                modification.getUpdateMask()));
                    }
                    case DROP -> {
                        if (current.getDeletionProtection()) {
                            throw BigtableErrors.familyProtected(name, id);
                        }
                        checkNoViewUses(stored, id);
                        if (families.remove(id) == null) {
                            throw BigtableErrors.familyNotFound(id);
                        }
                        dropped.add(id);
                    }
                    case MOD_NOT_SET -> throw BigtableErrors.invalidArgument(
                            "Modification of family \"" + id + "\" sets none of create, update or drop");
                }
            }
            if (current.hasRowKeySchema()) {
                checkRowKeySchema(current.getRowKeySchema(), families.keySet());
            }
            Table next = current.toBuilder().clearColumnFamilies().putAllColumnFamilies(families).build();
            StoredTable updated = stored.withTable(next.toByteArray());
            // Cells go before the family, so a dropped family never shows up again, even after a crash; a crash part
            // way leaves the family in the schema, and dropping it again finishes. A family dropped and created again
            // in one request starts empty.
            if (!dropped.isEmpty()) {
                rows.rewriteRows(stored, row -> {
                    // Most rows lack the dropped families: a parse, which copies nothing, tells without a decode.
                    if (BigtableRow.parse(row).getFamiliesList().stream()
                            .noneMatch(family -> dropped.contains(family.getName()))) {
                        return row;
                    }
                    BigtableRow decoded = BigtableRow.decode(row);
                    decoded.deleteFamilies(dropped);
                    return decoded.encode();
                });
                if (writeBehind) {
                    rows.checkpoint();
                }
            }
            tableStore.put(name, updated);
            // A new family goes before its cells: the startup sweep removes rows of a lost table, not cells of a
            // lost family.
            if (created && writeBehind) {
                tableStore.checkpoint();
            }
            LOG.infof("modifyColumnFamilies name=%s families=%s", name, families.keySet());
            return render(updated, Table.View.SCHEMA_VIEW);
        } finally {
            lock.unlock();
        }
    }

    /** floci runs one cluster per instance, so every write is replicated once it returns. */
    public GenerateConsistencyTokenResponse generateConsistencyToken(GenerateConsistencyTokenRequest request) {
        StoredTable stored = requireTable(requireTableName(request.getName()));
        return GenerateConsistencyTokenResponse.newBuilder().setConsistencyToken(stored.incarnation()).build();
    }

    public CheckConsistencyResponse checkConsistency(CheckConsistencyRequest request) {
        StoredTable stored = requireTable(requireTableName(request.getName()));
        String token = request.getConsistencyToken();
        if (token.isEmpty()) {
            throw BigtableErrors.invalidArgument("consistency_token is required");
        }
        if (!token.equals(stored.incarnation())) {
            throw BigtableErrors.invalidArgument("token \"" + token + "\" not valid");
        }
        return CheckConsistencyResponse.newBuilder().setConsistent(true).build();
    }

    /** Every table, in no particular order. */
    List<StoredTable> tables() {
        return tableStore.scan(name -> true);
    }

    /** Writes a table's new metadata; the caller holds the table's write lock and checked that it exists. */
    void storeTable(StoredTable table) {
        tableStore.put(table.name(), table);
    }

    /** Like {@link #storeTable}, and in hybrid mode also writes the tables file, for a change another store follows. */
    void storeTableDurably(StoredTable table) {
        tableStore.put(table.name(), table);
        if (writeBehind) {
            tableStore.checkpoint();
        }
    }

    /** The table, or null when it does not exist. */
    StoredTable findTable(String name) {
        return tableStore.get(name).orElse(null);
    }

    public Policy getIamPolicy(GetIamPolicyRequest request) {
        return IamPolicyCodec.toProtoPolicy(iamService.getPolicy(requirePolicyResource(request.getResource())));
    }

    public Policy setIamPolicy(SetIamPolicyRequest request) {
        String name = requirePolicyResource(request.getResource());
        request.getPolicy().getBindingsList().forEach(binding ->
                binding.getMembersList().forEach(BigtableIamAuthorizationAdapter::checkMember));
        // Under the policy lock, which a table deletion holds for its views, so the message fits the outcome.
        return IamPolicyCodec.toProtoPolicy(iamService.withPolicyLock(name, () -> {
            if (isViewResource(name) && findTable(BigtableAuthorizedViewService.tableOf(name)) == null) {
                throw BigtableErrors.viewTableNotFound();
            }
            return iamService.setPolicy(name, IamPolicyCodec.toStoredPolicy(request.getPolicy()),
                    request.getUpdateMask().getPathsList());
        }));
    }

    /**
     * The permissions the caller has on the table or view. Like Bigtable, this does not check that it exists, and
     * rejects a permission it does not accept on that resource.
     */
    public TestIamPermissionsResponse testIamPermissions(TestIamPermissionsRequest request) {
        String resource = requirePolicyResource(request.getResource());
        Set<String> allowed = isViewResource(resource) ? VIEW_PERMISSIONS : TABLE_PERMISSIONS;
        for (String permission : request.getPermissionsList()) {
            if (!PERMISSION.matcher(permission).matches()) {
                throw BigtableErrors.invalidArgument("The permission " + permission + " is invalid.");
            }
            if (!allowed.contains(permission)) {
                throw BigtableErrors.invalidArgument("Permission " + permission + " is not valid for this resource.");
            }
        }
        return TestIamPermissionsResponse.newBuilder().addAllPermissions(iamService.testPermissionsWithoutExistence(
                resource, request.getPermissionsList())).build();
    }

    StoredTable requireTable(String name) {
        return tableStore.get(name).orElseThrow(() -> BigtableErrors.tableNotFound(name));
    }

    static String requireInstanceName(String name) {
        if (!INSTANCE_NAME.matcher(name).matches()) {
            throw BigtableErrors.invalidArgument("Invalid instance name \"" + name
                    + "\": expected projects/{project}/instances/{instance}");
        }
        return name;
    }

    /** Table and authorized view policies are supported; those of backups and schema bundles are not. */
    static String requirePolicyResource(String resource) {
        if (UNSUPPORTED_POLICY_RESOURCE.matcher(resource).matches()) {
            throw BigtableErrors.unimplemented(
                    "IAM policies are supported on tables and authorized views only, not on " + resource);
        }
        if (isViewResource(resource)) {
            return BigtableAuthorizedViewService.requireViewName(resource);
        }
        return requireTableName(resource);
    }

    /** Whether the name is an authorized view's, judged by its position, not by a project or instance ID. */
    static boolean isViewResource(String name) {
        return VIEW_RESOURCE.matcher(name).matches();
    }

    static String requireTableName(String name) {
        Matcher matcher = TABLE_NAME.matcher(name);
        if (!matcher.matches() || !TABLE_ID.matcher(matcher.group(2)).matches()) {
            throw BigtableErrors.invalidArgument("Invalid table name \"" + name
                    + "\": expected projects/{project}/instances/{instance}/tables/{table}");
        }
        return name;
    }

    /** Bigtable refuses to drop a family an authorized view names, even with ignore_warnings. */
    private static void checkNoViewUses(StoredTable stored, String family) {
        List<String> users = new ArrayList<>();
        stored.authorizedViews().forEach((id, view) -> {
            if (BigtableAuthorizedViewService.parse(view).getSubsetView().containsFamilySubsets(family)) {
                users.add(id);
            }
        });
        if (!users.isEmpty()) {
            throw BigtableErrors.failedPrecondition("Unable to delete the column family: " + family
                    + " from the table " + stored.name() + " because it is currently referenced by the following"
                    + " Authorized Views: {" + String.join(", ", users) + "}.");
        }
    }

    static Table schemaOf(StoredTable stored) {
        try {
            return Table.parseFrom(stored.table());
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalStateException("Stored Bigtable table " + stored.name() + " is not a valid Table", e);
        }
    }

    /** The view a request asks for, {@code unspecified} for none; checked before any table is read. */
    private static Table.View requireView(Table.View requested, Table.View unspecified) {
        return switch (requested) {
            case VIEW_UNSPECIFIED -> unspecified;
            case UNRECOGNIZED -> throw BigtableErrors.invalidArgument("Unsupported view " + requested);
            default -> requested;
        };
    }

    static Table render(StoredTable stored, Table.View view) {
        return switch (view) {
            case NAME_ONLY -> Table.newBuilder().setName(stored.name()).build();
            // floci reports no clusters, so the replication and encryption views carry no cluster_states.
            case REPLICATION_VIEW, ENCRYPTION_VIEW -> Table.newBuilder().setName(stored.name())
                    .setDeletionProtection(schemaOf(stored).getDeletionProtection()).build();
            case SCHEMA_VIEW, FULL -> schemaOf(stored).toBuilder().setName(stored.name()).build();
            case VIEW_UNSPECIFIED, UNRECOGNIZED -> throw BigtableErrors.invalidArgument("Unsupported view " + view);
        };
    }

    /**
     * ListTables answers some views unlike GetTable, as live Bigtable does: no view gives the name and deletion
     * protection, and the replication and encryption views add the change stream config.
     */
    private static Table renderListed(StoredTable stored, Table.View view) {
        return switch (view) {
            case VIEW_UNSPECIFIED, REPLICATION_VIEW, ENCRYPTION_VIEW -> {
                Table schema = schemaOf(stored);
                Table.Builder listed = Table.newBuilder().setName(stored.name())
                        .setDeletionProtection(schema.getDeletionProtection());
                if (view != Table.View.VIEW_UNSPECIFIED && schema.hasChangeStreamConfig()) {
                    listed.setChangeStreamConfig(schema.getChangeStreamConfig());
                }
                yield listed.build();
            }
            default -> render(stored, view);
        };
    }

    private static Table newSchema(Table requested) {
        Table.TimestampGranularity granularity = switch (requested.getGranularity()) {
            case TIMESTAMP_GRANULARITY_UNSPECIFIED, MILLIS -> Table.TimestampGranularity.MILLIS;
            case MICROS -> Table.TimestampGranularity.MICROS;
            case UNRECOGNIZED -> throw BigtableErrors.invalidArgument("Unsupported granularity");
        };
        TreeMap<String, ColumnFamily> families = new TreeMap<>();
        requested.getColumnFamiliesMap().forEach((id, family) -> families.put(id, newFamily(id, family)));
        Table.Builder schema = Table.newBuilder()
                .putAllColumnFamilies(families)
                .setGranularity(granularity)
                .setDeletionProtection(requested.getDeletionProtection());
        if (requested.hasChangeStreamConfig()) {
            schema.setChangeStreamConfig(requested.getChangeStreamConfig());
        }
        if (requested.hasAutomatedBackupPolicy()) {
            schema.setAutomatedBackupPolicy(requested.getAutomatedBackupPolicy());
        }
        if (requested.hasTieredStorageConfig()) {
            schema.setTieredStorageConfig(requested.getTieredStorageConfig());
        }
        if (requested.hasRowKeySchema()) {
            checkRowKeySchema(requested.getRowKeySchema(), families.keySet());
            schema.setRowKeySchema(requested.getRowKeySchema());
        }
        checkSettings(schema);
        return schema.build();
    }

    /**
     * Checks the change stream and automated backup settings as {@code table.proto} documents them: durations
     * within its ranges (the change stream retention is kept to the nanosecond), backup locations named as zones,
     * no disabled policy, no hot backups on a table with tiered storage, a retention period on every policy, and a
     * hot duration within it. Messages are Bigtable's, except those for a region named as a backup location, a
     * policy without a retention period and a hot duration longer than it.
     */
    private static void checkSettings(Table.Builder table) {
        if (table.hasChangeStreamConfig() && table.getChangeStreamConfig().hasRetentionPeriod()) {
            Duration retention = table.getChangeStreamConfig().getRetentionPeriod();
            if (outside(retention, Durations.fromDays(1), Durations.fromDays(7))) {
                throw BigtableErrors.invalidArgument("Change stream config has an input retention period "
                        + hours(retention) + ", which is out of the desired range of [24h, 168h].");
            }
        }
        if (!table.hasAutomatedBackupPolicy()) {
            return;
        }
        Table.AutomatedBackupPolicy policy = table.getAutomatedBackupPolicy();
        if (policy.getDisabled()) {
            throw BigtableErrors.unimplemented("Disabling automated backups via policy is not supported.");
        }
        if (policy.hasRetentionPeriod()
                && outside(policy.getRetentionPeriod(), Durations.fromDays(3), Durations.fromDays(90))) {
            throw BigtableErrors.invalidArgument("Automated backup policy has an input retention period "
                    + hours(policy.getRetentionPeriod()) + ", which is out of the desired range of [72h, 2160h].");
        }
        if (policy.hasFrequency()
                && outside(policy.getFrequency(), Durations.fromHours(24), Durations.fromHours(24))) {
            throw BigtableErrors.invalidArgument("Automated backup policy has an invalid input frequency "
                    + hours(policy.getFrequency()) + ". The allowed values are [24h]");
        }
        if (policy.hasKeepHotDuration()) {
            if (outside(policy.getKeepHotDuration(), Durations.fromHours(24), Durations.fromDays(10))) {
                throw BigtableErrors.invalidArgument("keep_hot_duration must be between 24h and 240h, but was "
                        + hours(policy.getKeepHotDuration()) + ".");
            }
            if (table.hasTieredStorageConfig()) {
                throw BigtableErrors.invalidArgument(
                        "Hot automated backups are not supported when tiered storage is enabled.");
            }
        }
        for (String location : policy.getLocationsList()) {
            Matcher matcher = BACKUP_LOCATION.matcher(location);
            if (!matcher.matches()) {
                throw BigtableErrors.invalidArgument("When parsing '" + location + "' : Location name expected in"
                        + " the form 'projects/<project_id>/locations/<zone_id>'.");
            }
            if (LOCATIONS.isRegion(matcher.group(1))) {
                throw BigtableErrors.invalidArgument("Automated backup location '" + location
                        + "' names a region; backup locations are zones.");
            }
        }
        if (!policy.hasRetentionPeriod()) {
            throw BigtableErrors.invalidArgument("Automated backup policy requires a retention period.");
        }
        if (policy.hasKeepHotDuration()
                && Durations.compare(policy.getKeepHotDuration(), policy.getRetentionPeriod()) > 0) {
            throw BigtableErrors.invalidArgument("keep_hot_duration " + hours(policy.getKeepHotDuration())
                    + " exceeds the retention period " + hours(policy.getRetentionPeriod()) + ".");
        }
    }

    private static boolean outside(Duration value, Duration min, Duration max) {
        return !Durations.isValid(value) || Durations.compare(value, min) < 0 || Durations.compare(value, max) > 0;
    }

    /**
     * A duration as Bigtable's messages write it: whole hours as {@code 12h}, anything else in seconds. An invalid
     * duration, which {@link Durations#toString} rejects, shows its raw fields.
     */
    private static String hours(Duration value) {
        if (!Durations.isValid(value)) {
            return "{seconds: " + value.getSeconds() + ", nanos: " + value.getNanos() + "}";
        }
        return value.getNanos() == 0 && value.getSeconds() % 3600 == 0
                ? value.getSeconds() / 3600 + "h" : Durations.toString(value);
    }

    private static ColumnFamily newFamily(String id, ColumnFamily requested) {
        if (id.length() > MAX_FAMILY_ID_LENGTH || !FAMILY_ID.matcher(id).matches()) {
            throw BigtableErrors.invalidArgument("Invalid column family ID \"" + id + "\": must match "
                    + FAMILY_ID.pattern() + " and be at most " + MAX_FAMILY_ID_LENGTH + " characters");
        }
        ColumnFamily.Builder family = ColumnFamily.newBuilder();
        if (requested.hasValueType()) {
            family.setValueType(BigtableAggregate.valueType(requested.getValueType()));
        }
        // An empty gc_rule is no rule: Bigtable echoes it from CreateTable but GetTable leaves it out.
        if (requested.hasGcRule() && requested.getGcRule().getRuleCase() != GcRule.RuleCase.RULE_NOT_SET) {
            family.setGcRule(gcRule(requested.getGcRule()));
        }
        return family.build();
    }

    private static ColumnFamily updatedFamily(ColumnFamily existing, ColumnFamily requested, FieldMask mask) {
        List<String> paths = mask.getPathsCount() == 0 ? List.of("gc_rule") : mask.getPathsList();
        ColumnFamily.Builder family = existing.toBuilder();
        for (String path : paths) {
            switch (path) {
                case "gc_rule" -> {
                    if (requested.hasGcRule() && requested.getGcRule().getRuleCase() != GcRule.RuleCase.RULE_NOT_SET) {
                        family.setGcRule(gcRule(requested.getGcRule()));
                    } else {
                        family.clearGcRule();
                    }
                }
                case "value_type" -> {
                    if (BigtableAggregate.of(existing) != null || requested.hasValueType()) {
                        throw BigtableErrors.invalidArgument(
                                "Immutable fields 'value_type.aggregate_type,sql_type' cannot be updated.");
                    }
                }
                default -> throw BigtableErrors.invalidArgument("Unsupported update_mask path \"" + path + "\"");
            }
        }
        return family.build();
    }

    /** Validates a GC rule and truncates {@code max_age} to microseconds, as the proto documents. */
    private static GcRule gcRule(GcRule rule) {
        if (rule.getSerializedSize() > MAX_GC_RULE_BYTES) {
            throw BigtableErrors.invalidArgument("gc_rule must serialize to at most " + MAX_GC_RULE_BYTES + " bytes");
        }
        return normalizedGcRule(rule);
    }

    private static GcRule normalizedGcRule(GcRule rule) {
        return switch (rule.getRuleCase()) {
            case MAX_NUM_VERSIONS -> {
                if (rule.getMaxNumVersions() < 1) {
                    throw BigtableErrors.invalidArgument("max_num_versions must be at least 1");
                }
                yield rule;
            }
            case MAX_AGE -> {
                Duration maxAge = rule.getMaxAge();
                if (!Durations.isValid(maxAge) || Durations.toMicros(maxAge) < 1000) {
                    throw BigtableErrors.invalidArgument("max_age must be at least one millisecond");
                }
                yield GcRule.newBuilder().setMaxAge(Durations.fromMicros(Durations.toMicros(maxAge))).build();
            }
            case INTERSECTION -> GcRule.newBuilder().setIntersection(GcRule.Intersection.newBuilder()
                    .addAllRules(rule.getIntersection().getRulesList().stream()
                            .map(BigtableTableService::normalizedGcRule).toList())).build();
            case UNION -> GcRule.newBuilder().setUnion(GcRule.Union.newBuilder()
                    .addAllRules(rule.getUnion().getRulesList().stream()
                            .map(BigtableTableService::normalizedGcRule).toList())).build();
            case RULE_NOT_SET -> rule;
        };
    }

    /** A row key schema may be added, or removed with {@code ignore_warnings}, but not changed. */
    private static void checkRowKeySchemaChange(Table current, Table.Builder updated, boolean ignoreWarnings) {
        if (!current.hasRowKeySchema()) {
            return;
        }
        if (!updated.hasRowKeySchema()) {
            if (!ignoreWarnings) {
                throw BigtableErrors.invalidArgument(
                        "Removing row_key_schema may be incompatible with existing queries; set ignore_warnings");
            }
            return;
        }
        if (!current.getRowKeySchema().equals(updated.getRowKeySchema())) {
            throw BigtableErrors.invalidArgument("An existing row_key_schema cannot be changed, only removed");
        }
    }

    /**
     * Checks a new row key schema against the invariants {@code table.proto} lists: every field is named, its
     * name is neither reserved nor a column family, and its type is a scalar that has an encoding.
     */
    private static void checkRowKeySchema(Type.Struct schema, Set<String> families) {
        for (Type.Struct.Field field : schema.getFieldsList()) {
            String fieldName = field.getFieldName();
            if (fieldName.isEmpty()) {
                throw BigtableErrors.invalidArgument("Every row_key_schema field must have a non-empty field_name");
            }
            if (RESERVED_ROW_KEY_FIELDS.contains(fieldName) || families.contains(fieldName)) {
                throw BigtableErrors.invalidArgument("row_key_schema field \"" + fieldName
                        + "\" collides with a column family or a reserved name (_key, _timestamp)");
            }
            if (!ROW_KEY_FIELD_KINDS.contains(field.getType().getKindCase())) {
                throw BigtableErrors.invalidArgument("row_key_schema field \"" + fieldName + "\" has type "
                        + field.getType().getKindCase() + "; only bytes, string, int64 and timestamp types, which"
                        + " have an encoding, are allowed");
            }
        }
    }

    private static List<byte[]> initialSplits(List<CreateTableRequest.Split> splits) {
        TreeMap<ByteString, byte[]> sorted = new TreeMap<>(ByteString.unsignedLexicographicalComparator());
        for (CreateTableRequest.Split split : splits) {
            if (!split.getKey().isEmpty()) {
                sorted.put(split.getKey(), split.getKey().toByteArray());
            }
        }
        return List.copyOf(sorted.values());
    }

    record PageCursor(String lastName, int pageSize) {

        String encode() {
            return Base64.getUrlEncoder().withoutPadding()
                    .encodeToString((pageSize + "\n" + lastName).getBytes(StandardCharsets.UTF_8));
        }

        /** @param prefix what the last name of a token for this list starts with */
        static PageCursor decode(String token, String prefix) {
            try {
                String decoded = new String(Base64.getUrlDecoder().decode(token), StandardCharsets.UTF_8);
                int newline = decoded.indexOf('\n');
                int pageSize = Integer.parseInt(decoded.substring(0, newline));
                String lastName = decoded.substring(newline + 1);
                if (pageSize <= 0 || !lastName.startsWith(prefix)) {
                    throw new IllegalArgumentException("page size " + pageSize + ", last name " + lastName);
                }
                return new PageCursor(lastName, pageSize);
            } catch (IllegalArgumentException | IndexOutOfBoundsException e) {
                throw BigtableErrors.invalidArgument("Invalid page_token");
            }
        }
    }
}
