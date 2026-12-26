package io.floci.gcp.test;

import com.google.api.gax.batching.Batcher;
import com.google.api.gax.rpc.FailedPreconditionException;
import com.google.api.gax.rpc.NotFoundException;
import com.google.api.gax.rpc.PermissionDeniedException;
import com.google.cloud.bigtable.admin.v2.BigtableTableAdminClient;
import com.google.cloud.bigtable.admin.v2.models.AuthorizedView;
import com.google.cloud.bigtable.admin.v2.models.CreateAuthorizedViewRequest;
import com.google.cloud.bigtable.admin.v2.models.CreateTableRequest;
import com.google.cloud.bigtable.admin.v2.models.FamilySubsets;
import com.google.cloud.bigtable.admin.v2.models.SubsetView;
import com.google.cloud.bigtable.admin.v2.models.UpdateAuthorizedViewRequest;
import com.google.cloud.bigtable.data.v2.BigtableDataClient;
import com.google.cloud.bigtable.data.v2.models.AuthorizedViewId;
import com.google.cloud.bigtable.data.v2.models.ConditionalRowMutation;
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

import java.util.ArrayList;
import java.util.List;

import static com.google.cloud.bigtable.data.v2.models.Filters.FILTERS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Bigtable authorized views through the Java client, following the client's own integration tests against
 * Bigtable: view administration, and reads, writes and samples through a view.
 */
class BigtableAuthorizedViewTest {

    private static final String INSTANCE = "compat";
    private static final String TABLE = TestFixtures.uniqueName("btav");
    private static final String PREFIX = "row#";
    private static final String QUALIFIER = "qualifier";

    private static BigtableTableAdminClient admin;
    private static BigtableDataClient data;

    @BeforeAll
    static void setUp() throws Exception {
        admin = TestFixtures.bigtableTableAdminClient(INSTANCE);
        data = TestFixtures.bigtableDataClient(INSTANCE);
        admin.createTable(CreateTableRequest.of(TABLE).addFamily("cf").addFamily("other"));
    }

    @AfterAll
    static void tearDown() {
        for (String view : admin.listAuthorizedViews(TABLE)) {
            admin.updateAuthorizedView(UpdateAuthorizedViewRequest.of(TABLE, view).setDeletionProtection(false));
        }
        admin.deleteTable(TABLE);
        data.close();
        admin.close();
    }

    @Test
    void createGetListUpdateAndDelete() {
        String id = TestFixtures.uniqueName("admin");
        AuthorizedView created = admin.createAuthorizedView(CreateAuthorizedViewRequest.of(TABLE, id)
                .setAuthorizedViewType(SubsetView.create().addRowPrefix(PREFIX)
                        .setFamilySubsets("cf", FamilySubsets.create().addQualifier(QUALIFIER)
                                .addQualifierPrefix("prefix#")))
                .setDeletionProtection(true));

        assertThat(created.getId()).isEqualTo(id);
        assertThat(created.isDeletionProtected()).isTrue();
        AuthorizedView fetched = admin.getAuthorizedView(TABLE, id);
        assertThat(((SubsetView) fetched.getAuthorizedViewType()).getRowPrefixes())
                .containsExactly(ByteString.copyFromUtf8(PREFIX));
        assertThat(((SubsetView) fetched.getAuthorizedViewType()).getFamilySubsets()).containsEntry("cf",
                FamilySubsets.create().addQualifier(QUALIFIER).addQualifierPrefix("prefix#"));
        assertThat(admin.listAuthorizedViews(TABLE)).contains(id);

        assertThatThrownBy(() -> admin.deleteAuthorizedView(TABLE, id))
                .isInstanceOf(FailedPreconditionException.class);
        AuthorizedView updated = admin.updateAuthorizedView(UpdateAuthorizedViewRequest.of(TABLE, id)
                .setDeletionProtection(false));
        assertThat(updated.isDeletionProtected()).isFalse();
        assertThat(((SubsetView) updated.getAuthorizedViewType()).getRowPrefixes())
                .containsExactly(ByteString.copyFromUtf8(PREFIX));

        admin.deleteAuthorizedView(TABLE, id);
        assertThatThrownBy(() -> admin.getAuthorizedView(TABLE, id)).isInstanceOf(NotFoundException.class);
    }

    @Test
    void readsSeeOnlyRowsAndColumnsInTheView() {
        AuthorizedViewId view = createView();
        String key = PREFIX + TestFixtures.uniqueName("read");
        String outside = TestFixtures.uniqueName("outside");
        TableId table = TableId.of(TABLE);
        data.mutateRow(RowMutation.create(table, key).setCell("cf", QUALIFIER, 1000, "visible")
                .setCell("other", "hidden", 1000, "hidden"));
        data.mutateRow(RowMutation.create(table, outside).setCell("cf", QUALIFIER, 1000, "outside"));

        Row row = data.readRow(view, key);
        assertThat(row.getCells()).extracting(RowCell::getValue)
                .containsExactly(ByteString.copyFromUtf8("visible"));
        assertThat(data.readRow(view, outside)).isNull();
        assertThat(data.exists(view, key)).isTrue();
        assertThat(data.exists(view, outside)).isFalse();
        List<String> keys = new ArrayList<>();
        data.readRows(Query.create(view)).forEach(each -> keys.add(each.getKey().toStringUtf8()));
        assertThat(keys).contains(key).doesNotContain(outside);
    }

    @Test
    void writesOutsideTheViewAreDenied() throws Exception {
        AuthorizedViewId view = createView();
        String key = PREFIX + TestFixtures.uniqueName("write");

        data.mutateRow(RowMutation.create(view, key).setCell("cf", QUALIFIER, "myVal")
                .setCell("cf", QUALIFIER + "2", "myVal2").setCell("cf", QUALIFIER + "3", "myVal3"));
        data.mutateRow(RowMutation.create(view, key).deleteCells("cf", QUALIFIER + "2"));
        assertThat(data.readRow(TableId.of(TABLE), key).getCells()).hasSize(2);

        assertThatThrownBy(() -> data.mutateRow(RowMutation.create(view, TestFixtures.uniqueName("outside"))
                .setCell("cf", QUALIFIER, "myVal"))).isInstanceOf(PermissionDeniedException.class);
        assertThatThrownBy(() -> data.mutateRow(RowMutation.create(view, key).setCell("other", "q", "v")))
                .isInstanceOf(PermissionDeniedException.class);
        assertThatThrownBy(() -> data.mutateRow(RowMutation.create(view, key).deleteRow()))
                .isInstanceOf(PermissionDeniedException.class);

        try (Batcher<RowMutationEntry, Void> batcher = data.newBulkMutationBatcher(view)) {
            batcher.add(RowMutationEntry.create(key).setCell("cf", QUALIFIER + "4", "bulk"));
        }
        assertThat(data.readRow(TableId.of(TABLE), key).getCells()).hasSize(3);
    }

    @Test
    void conditionalAndReadModifyWritesGoThroughTheView() {
        AuthorizedViewId view = createView();
        String key = PREFIX + TestFixtures.uniqueName("cond");
        data.mutateRow(RowMutation.create(view, key).setCell("cf", QUALIFIER + "1", "val1"));

        assertThat(data.checkAndMutateRow(ConditionalRowMutation.create(view, key)
                .condition(FILTERS.qualifier().exactMatch(QUALIFIER + "1"))
                .then(Mutation.create().setCell("cf", QUALIFIER + "3", "q1")))).isTrue();
        assertThatThrownBy(() -> data.checkAndMutateRow(ConditionalRowMutation.create(view, key)
                .condition(FILTERS.qualifier().exactMatch(QUALIFIER))
                .then(Mutation.create().setCell("cf", "new_qualifier", "new-value"))))
                .isInstanceOf(PermissionDeniedException.class);

        Row row = data.readModifyWriteRow(ReadModifyWriteRow.create(view, key).append("cf", QUALIFIER + "1", "a")
                .increment("cf", QUALIFIER + "2", 3));
        assertThat(row.getCells()).hasSize(2);
        assertThatThrownBy(() -> data.readModifyWriteRow(ReadModifyWriteRow.create(view,
                TestFixtures.uniqueName("outside")).append("cf", QUALIFIER, "a")))
                .isInstanceOf(PermissionDeniedException.class);
    }

    @Test
    void sampleRowKeysCoverTheViewsPrefixRange() {
        String tableId = TestFixtures.uniqueName("btsample");
        admin.createTable(CreateTableRequest.of(tableId).addFamily("cf")
                .addSplit(ByteString.copyFromUtf8("apple")).addSplit(ByteString.copyFromUtf8("food"))
                .addSplit(ByteString.copyFromUtf8("fool")).addSplit(ByteString.copyFromUtf8("good")));
        try {
            AuthorizedView view = admin.createAuthorizedView(CreateAuthorizedViewRequest.of(tableId, "foo")
                    .setAuthorizedViewType(SubsetView.create().addRowPrefix("foo")).setDeletionProtection(false));

            List<KeyOffset> samples = data.sampleRowKeys(AuthorizedViewId.of(tableId, view.getId()));

            assertThat(samples).extracting(sample -> sample.getKey().toStringUtf8())
                    .containsExactly("food", "fool", "fop");
        } finally {
            admin.deleteTable(tableId);
        }
    }

    private static AuthorizedViewId createView() {
        String id = TestFixtures.uniqueName("view");
        admin.createAuthorizedView(CreateAuthorizedViewRequest.of(TABLE, id)
                .setAuthorizedViewType(SubsetView.create().addRowPrefix(PREFIX)
                        .setFamilySubsets("cf", FamilySubsets.create().addQualifierPrefix(QUALIFIER)))
                .setDeletionProtection(false));
        return AuthorizedViewId.of(TABLE, id);
    }
}
