package io.floci.gcp.test;

import com.google.api.gax.rpc.AlreadyExistsException;
import com.google.api.gax.rpc.FailedPreconditionException;
import com.google.api.gax.rpc.InvalidArgumentException;
import com.google.api.gax.rpc.NotFoundException;
import com.google.cloud.bigtable.admin.v2.BigtableTableAdminClient;
import com.google.cloud.bigtable.admin.v2.models.ColumnFamily;
import com.google.cloud.bigtable.admin.v2.models.CreateTableRequest;
import com.google.cloud.bigtable.admin.v2.models.GCRules;
import com.google.cloud.bigtable.admin.v2.models.ModifyColumnFamiliesRequest;
import com.google.cloud.bigtable.admin.v2.models.Table;
import com.google.cloud.bigtable.admin.v2.models.Type;
import com.google.cloud.bigtable.admin.v2.models.UpdateTableRequest;
import com.google.cloud.bigtable.data.v2.BigtableDataClient;
import com.google.cloud.bigtable.data.v2.models.BulkMutation;
import com.google.cloud.bigtable.data.v2.models.ConditionalRowMutation;
import com.google.cloud.bigtable.data.v2.models.Filters;
import com.google.cloud.bigtable.data.v2.models.KeyOffset;
import com.google.cloud.bigtable.data.v2.models.Mutation;
import com.google.cloud.bigtable.data.v2.models.Query;
import com.google.cloud.bigtable.data.v2.models.ReadModifyWriteRow;
import com.google.cloud.bigtable.data.v2.models.Row;
import com.google.cloud.bigtable.data.v2.models.RowCell;
import com.google.cloud.bigtable.data.v2.models.RowMutation;
import com.google.cloud.bigtable.data.v2.models.RowMutationEntry;
import com.google.cloud.bigtable.data.v2.models.TableId;
import com.google.protobuf.ByteString;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static com.google.cloud.bigtable.data.v2.models.Filters.FILTERS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

/**
 * Cloud Bigtable through the Java client: table administration, mutations, scans, filters, conditional and
 * read-modify-write mutations, and the errors a client sees. Instances are implicit in floci.
 */
class BigtableTest {

    private static final String INSTANCE = "compat";
    private static final String TABLE = TestFixtures.uniqueName("bt");

    private static BigtableTableAdminClient admin;
    private static BigtableDataClient data;
    private static TableId table;

    @BeforeAll
    static void setUp() throws Exception {
        admin = TestFixtures.bigtableTableAdminClient(INSTANCE);
        data = TestFixtures.bigtableDataClient(INSTANCE);
        admin.createTable(CreateTableRequest.of(TABLE)
                .addFamily("cf", GCRules.GCRULES.maxVersions(3))
                .addFamily("other")
                .addSplit(ByteString.copyFromUtf8("m")));
        table = TableId.of(TABLE);
    }

    @AfterAll
    static void tearDown() {
        try {
            if (admin != null) {
                admin.deleteTable(TABLE);
            }
        } catch (NotFoundException ignored) {
            // A test may have deleted it.
        } finally {
            if (data != null) {
                data.close();
            }
            if (admin != null) {
                admin.close();
            }
        }
    }

    @Test
    void createdTableIsListedWithItsFamilies() {
        Table created = admin.getTable(TABLE);

        assertThat(admin.exists(TABLE)).isTrue();
        assertThat(admin.listTables()).contains(TABLE);
        assertThat(created.getColumnFamilies()).extracting(ColumnFamily::getId)
                .containsExactlyInAnyOrder("cf", "other");
        assertThat(created.getColumnFamilies()).filteredOn(family -> family.getId().equals("cf"))
                .singleElement().extracting(family -> family.getGCRule().toProto())
                .isEqualTo(GCRules.GCRULES.maxVersions(3).toProto());
    }

    @Test
    void deletionProtectedTableIsDeletedOnlyAfterUpdateTableLiftsIt() {
        String id = TestFixtures.uniqueName("btprotected");
        admin.createTable(CreateTableRequest.of(id).addFamily("cf"));
        try {
            Table updated = admin.updateTable(UpdateTableRequest.of(id).setDeletionProtection(true));
            assertThat(updated.isDeletionProtected()).isTrue();
            assertThatThrownBy(() -> admin.deleteTable(id)).isInstanceOf(FailedPreconditionException.class);

            assertThat(admin.updateTable(UpdateTableRequest.of(id).setDeletionProtection(false))
                    .isDeletionProtected()).isFalse();
            admin.deleteTable(id);
            assertThat(admin.exists(id)).isFalse();
        } finally {
            // A failed assertion must not leave a protected table behind on a persistent emulator.
            if (admin.exists(id)) {
                admin.updateTable(UpdateTableRequest.of(id).setDeletionProtection(false));
                admin.deleteTable(id);
            }
        }
    }

    @Test
    void creatingAnExistingTableFails() {
        assertThatThrownBy(() -> admin.createTable(CreateTableRequest.of(TABLE).addFamily("cf")))
                .isInstanceOf(AlreadyExistsException.class);
    }

    @Test
    void modifyFamiliesAddsUpdatesAndDropsFamilies() {
        String id = TestFixtures.uniqueName("bt-mod");
        admin.createTable(CreateTableRequest.of(id).addFamily("a").addFamily("b"));
        try {
            data.mutateRow(RowMutation.create(TableId.of(id), "r").setCell("a", "q", "v").setCell("b", "q", "v"));

            Table modified = admin.modifyFamilies(ModifyColumnFamiliesRequest.of(id)
                    .addFamily("c", GCRules.GCRULES.maxAge(1, TimeUnit.DAYS))
                    .updateFamily("a", GCRules.GCRULES.maxVersions(1))
                    .dropFamily("b"));

            assertThat(modified.getColumnFamilies()).extracting(ColumnFamily::getId)
                    .containsExactlyInAnyOrder("a", "c");
            assertThat(admin.getTable(id).getColumnFamilies())
                    .extracting(ColumnFamily::getId, family -> family.getGCRule().toProto())
                    .containsExactlyInAnyOrder(
                            tuple("a", GCRules.GCRULES.maxVersions(1).toProto()),
                            tuple("c", GCRules.GCRULES.maxAge(1, TimeUnit.DAYS).toProto()));
            assertThat(data.readRow(TableId.of(id), "r").getCells()).extracting(RowCell::getFamily)
                    .containsExactly("a");
        } finally {
            admin.deleteTable(id);
        }
        assertThatThrownBy(() -> admin.getTable(id)).isInstanceOf(NotFoundException.class);
    }

    @Test
    void bulkMutationsAndScans() {
        BulkMutation bulk = BulkMutation.create(table);
        for (int i = 0; i < 20; i++) {
            bulk.add(RowMutationEntry.create(String.format("scan-%02d", i))
                    .setCell("cf", "q", 1000, "v" + i)
                    .setCell("other", "x", 2000, "o" + i));
        }
        data.bulkMutateRows(bulk);

        Row row = data.readRow(table, "scan-07");
        assertThat(row.getCells("cf", "q")).singleElement()
                .extracting(cell -> cell.getValue().toStringUtf8()).isEqualTo("v7");
        assertThat(row.getCells("other", "x")).singleElement()
                .extracting(RowCell::getTimestamp).isEqualTo(2000L);

        assertThat(keys(Query.create(table).prefix("scan-1"))).hasSize(10).startsWith("scan-10");
        assertThat(keys(Query.create(table).range("scan-03", "scan-06")))
                .containsExactly("scan-03", "scan-04", "scan-05");
        assertThat(keys(Query.create(table).range("scan-00", "scan-05").reversed(true).limit(3)))
                .containsExactly("scan-04", "scan-03", "scan-02");
        assertThat(keys(Query.create(table).rowKey("scan-01").rowKey("scan-19").rowKey("missing")))
                .containsExactly("scan-01", "scan-19");
    }

    @Test
    void cellsKeepTheNewestVersionsTheGcRuleAllows() {
        // Out of timestamp order, so the last three writes are not the three newest versions.
        for (long ts : new long[] {5000, 3000, 4000, 1000, 2000}) {
            data.mutateRow(RowMutation.create(table, "versions").setCell("cf", "q", ts, "v" + ts));
        }

        assertThat(data.readRow(table, "versions").getCells("cf", "q")).extracting(RowCell::getTimestamp)
                .containsExactly(5000L, 4000L, 3000L);
    }

    @Test
    void clientGeneratedTimestampsAreTruncatedToTheTableGranularity() {
        // Without a timestamp, current clients send a microsecond one marked as client generated.
        data.mutateRow(RowMutation.create(table, "client-ts").setCell("cf", "q", "v"));

        assertThat(data.readRow(table, "client-ts").getCells().getFirst().getTimestamp() % 1000).isZero();
        assertThatThrownBy(() -> data.mutateRow(RowMutation.create(table, "client-ts").setCell("cf", "q", 1001, "v")))
                .isInstanceOf(InvalidArgumentException.class);
    }

    @Test
    void largeValuesRoundTrip() {
        byte[] big = new byte[3 * 1024 * 1024 + 11];
        for (int i = 0; i < big.length; i++) {
            big[i] = (byte) i;
        }

        data.mutateRow(RowMutation.create(table, "big")
                .setCell("cf", ByteString.copyFromUtf8("q"), 1000, ByteString.copyFrom(big)));

        assertThat(data.readRow(table, "big").getCells().getFirst().getValue().toByteArray()).isEqualTo(big);
    }

    @Test
    void deletesRemoveCellsFamiliesAndRows() {
        data.mutateRow(RowMutation.create(table, "del")
                .setCell("cf", "a", 1000, "a").setCell("cf", "b", 1000, "b").setCell("other", "x", 1000, "x"));

        data.mutateRow(RowMutation.create(table, "del").deleteCells("cf", "a"));
        assertThat(data.readRow(table, "del").getCells()).extracting(cell -> cell.getQualifier().toStringUtf8())
                .containsExactly("b", "x");

        data.mutateRow(RowMutation.create(table, "del").deleteFamily("other"));
        assertThat(data.readRow(table, "del").getCells()).extracting(RowCell::getFamily).containsExactly("cf");

        data.mutateRow(RowMutation.create(table, "del").deleteRow());
        assertThat(data.readRow(table, "del")).isNull();
    }

    @Test
    void dropRowRangeDeletesByPrefix() {
        String id = TestFixtures.uniqueName("bt-drop");
        admin.createTable(CreateTableRequest.of(id).addFamily("cf"));
        try {
            for (String key : List.of("a-1", "a-2", "b-1")) {
                data.mutateRow(RowMutation.create(TableId.of(id), key).setCell("cf", "q", "v"));
            }

            admin.dropRowRange(id, "a-");

            assertThat(keys(Query.create(TableId.of(id)))).containsExactly("b-1");
        } finally {
            admin.deleteTable(id);
        }
    }

    @Test
    void sampleRowKeysStartWithTheSplitsAndEndWithTheTableEnd() {
        List<KeyOffset> samples = data.sampleRowKeys(table);

        assertThat(samples.getFirst().getKey().toStringUtf8()).isEqualTo("m");
        assertThat(samples.getLast().getKey().isEmpty()).isTrue();
    }

    @Test
    void filtersSelectTransformAndLabelCells() {
        data.mutateRow(RowMutation.create(table, "filter-1")
                .setCell("cf", "keep", 1000, "a").setCell("cf", "keep", 2000, "b")
                .setCell("cf", "drop", 1000, "c").setCell("other", "x", 1000, "d"));
        data.mutateRow(RowMutation.create(table, "filter-2").setCell("cf", "keep", 1000, "e"));

        Row latest = data.readRow(table, "filter-1", FILTERS.chain()
                .filter(FILTERS.family().exactMatch("cf"))
                .filter(FILTERS.qualifier().exactMatch("keep"))
                .filter(FILTERS.limit().cellsPerColumn(1)));
        assertThat(latest.getCells()).singleElement()
                .extracting(cell -> cell.getValue().toStringUtf8()).isEqualTo("b");

        Row labelled = data.readRow(table, "filter-1", FILTERS.interleave()
                .filter(FILTERS.chain().filter(FILTERS.qualifier().exactMatch("drop")).filter(FILTERS.label("d")))
                .filter(FILTERS.chain().filter(FILTERS.family().exactMatch("other")).filter(FILTERS.value().strip())));
        assertThat(labelled.getCells("cf", "drop")).singleElement()
                .extracting(RowCell::getLabels).isEqualTo(List.of("d"));
        assertThat(labelled.getCells("other", "x")).singleElement()
                .extracting(cell -> cell.getValue().isEmpty()).isEqualTo(true);

        assertThat(keys(Query.create(table).prefix("filter-").filter(FILTERS.key().regex("filter-\\d"))))
                .containsExactly("filter-1", "filter-2");
        assertThat(keys(Query.create(table).prefix("filter-").filter(FILTERS.value().regex("e"))))
                .containsExactly("filter-2");
        assertThat(keys(Query.create(table).prefix("filter-")
                .filter(FILTERS.timestamp().range().startClosed(2000L).endOpen(3000L))))
                .containsExactly("filter-1");
    }

    @Test
    void checkAndMutateRowMatchesBinaryValuesExactly() {
        byte[] binary = {(byte) 0x80, (byte) 0xff, 0x00, '.', '*', '\n'};
        data.mutateRow(RowMutation.create(table, "cas")
                .setCell("cf", ByteString.copyFromUtf8("ref"), 1000, ByteString.copyFrom(binary)));
        byte[] other = binary.clone();
        other[1] = (byte) 0xfe;

        boolean swapped = data.checkAndMutateRow(ConditionalRowMutation.create(table, "cas")
                .condition(exactValue(binary))
                .then(Mutation.create().setCell("cf", "swapped", "yes")));
        boolean stale = data.checkAndMutateRow(ConditionalRowMutation.create(table, "cas")
                .condition(exactValue(other))
                .then(Mutation.create().setCell("cf", "wrong", "yes"))
                .otherwise(Mutation.create().setCell("cf", "missed", "yes")));

        assertThat(swapped).isTrue();
        assertThat(stale).isFalse();
        assertThat(data.readRow(table, "cas").getCells()).extracting(cell -> cell.getQualifier().toStringUtf8())
                .containsExactly("missed", "ref", "swapped");
    }

    @Test
    void checkAndMutateRowWithoutPredicateChecksThatTheRowExists() {
        boolean existed = data.checkAndMutateRow(ConditionalRowMutation.create(table, "cas-new")
                .then(Mutation.create().setCell("cf", "matched", "yes"))
                .otherwise(Mutation.create().setCell("cf", "created", "yes")));
        boolean exists = data.checkAndMutateRow(ConditionalRowMutation.create(table, "cas-new")
                .then(Mutation.create().setCell("cf", "matched", "yes"))
                .otherwise(Mutation.create().setCell("cf", "created-again", "yes")));

        assertThat(existed).isFalse();
        assertThat(exists).isTrue();
        assertThat(data.readRow(table, "cas-new").getCells()).extracting(cell -> cell.getQualifier().toStringUtf8())
                .containsExactly("created", "matched");
    }

    @Test
    void readModifyWriteRowAppendsAndIncrements() {
        data.readModifyWriteRow(ReadModifyWriteRow.create(table, "counter")
                .increment("cf", "n", 5).append("cf", "s", "ab"));

        Row row = data.readModifyWriteRow(ReadModifyWriteRow.create(table, "counter")
                .increment("cf", "n", -2).append("cf", "s", "c"));

        assertThat(row.getCells("cf", "n").getFirst().getValue().asReadOnlyByteBuffer().getLong()).isEqualTo(3);
        assertThat(row.getCells("cf", "s").getFirst().getValue().toStringUtf8()).isEqualTo("abc");
        assertThatThrownBy(() -> data.readModifyWriteRow(ReadModifyWriteRow.create(table, "counter")
                .increment("cf", "s", 1)))
                .isInstanceOf(FailedPreconditionException.class);
    }

    @Test
    void clientsSeeNotFoundAndInvalidArgumentErrors() {
        assertThatThrownBy(() -> data.mutateRow(RowMutation.create(table, "err").setCell("nope", "q", "v")))
                .isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> data.readRow(TableId.of(TestFixtures.uniqueName("bt-missing")), "r"))
                .isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> data.readRow(table, "r", FILTERS.value().regex("(")))
                .isInstanceOf(InvalidArgumentException.class);
    }

    @Test
    void aggregateFamiliesSumAndKeepTheMaximumOfTheirInputs() {
        String id = TestFixtures.uniqueName("bt-agg");
        admin.createTable(CreateTableRequest.of(id).addFamily("sum", Type.int64Sum())
                .addFamily("max", Type.int64Max()));
        try {
            TableId aggregates = TableId.of(id);
            assertThat(admin.getTable(id).getColumnFamilies()).filteredOn(f -> f.getId().equals("sum"))
                    .singleElement().satisfies(f -> assertThat(f.hasValueType()).isTrue());

            data.mutateRow(RowMutation.create(aggregates, "r").addToCell("sum", "q", 1000, 5)
                    .addToCell("sum", "q", 1000, 2).addToCell("max", "q", 1000, 3).addToCell("max", "q", 1000, 9));
            // Bigtable takes a merged state only as bytes_value. Clients before google-cloud-bigtable 2.91.0 send it
            // as raw_value (googleapis/google-cloud-java#15508), which Bigtable refuses.
            assertThatThrownBy(() -> data.mutateRow(RowMutation.create(aggregates, "r").mergeToCell("sum", "q", 1000,
                    ByteString.copyFrom(ByteBuffer.allocate(Long.BYTES).putLong(100).array()))))
                    .isInstanceOf(InvalidArgumentException.class);

            Row row = data.readRow(aggregates, "r");
            assertThat(row.getCells("sum", "q").getFirst().getValue().asReadOnlyByteBuffer().getLong()).isEqualTo(7);
            assertThat(row.getCells("max", "q").getFirst().getValue().asReadOnlyByteBuffer().getLong()).isEqualTo(9);
            assertThatThrownBy(() -> data.mutateRow(RowMutation.create(aggregates, "r").setCell("sum", "q", "v")))
                    .isInstanceOf(InvalidArgumentException.class);
        } finally {
            admin.deleteTable(id);
        }
    }

    private static Filters.Filter exactValue(byte[] value) {
        return FILTERS.chain()
                .filter(FILTERS.qualifier().exactMatch("ref"))
                .filter(FILTERS.value().exactMatch(ByteString.copyFrom(value)));
    }

    private static List<String> keys(Query query) {
        List<String> keys = new ArrayList<>();
        data.readRows(query).forEach(row -> keys.add(row.getKey().toStringUtf8()));
        return keys;
    }
}
