package io.floci.gcp.services.bigtable;

import com.google.bigtable.admin.v2.AuthorizedView;
import com.google.bigtable.admin.v2.ColumnFamily;
import com.google.bigtable.admin.v2.CreateAuthorizedViewRequest;
import com.google.bigtable.admin.v2.CreateTableRequest;
import com.google.bigtable.admin.v2.DeleteAuthorizedViewRequest;
import com.google.bigtable.admin.v2.DeleteTableRequest;
import com.google.bigtable.admin.v2.GetAuthorizedViewRequest;
import com.google.bigtable.admin.v2.ListAuthorizedViewsRequest;
import com.google.bigtable.admin.v2.ListAuthorizedViewsResponse;
import com.google.bigtable.admin.v2.ModifyColumnFamiliesRequest;
import com.google.bigtable.admin.v2.Table;
import com.google.bigtable.admin.v2.Type;
import com.google.bigtable.admin.v2.UpdateAuthorizedViewRequest;
import com.google.bigtable.v2.CheckAndMutateRowRequest;
import com.google.bigtable.v2.CheckAndMutateRowResponse;
import com.google.bigtable.v2.FeatureFlags;
import com.google.bigtable.v2.MutateRowRequest;
import com.google.bigtable.v2.MutateRowsRequest;
import com.google.bigtable.v2.MutateRowsResponse;
import com.google.bigtable.v2.Mutation;
import com.google.bigtable.v2.ReadIterationStats;
import com.google.bigtable.v2.ReadModifyWriteRowRequest;
import com.google.bigtable.v2.ReadModifyWriteRule;
import com.google.bigtable.v2.ReadRowsRequest;
import com.google.bigtable.v2.ReadRowsResponse;
import com.google.bigtable.v2.Row;
import com.google.bigtable.v2.RowFilter;
import com.google.bigtable.v2.RowRange;
import com.google.bigtable.v2.RowSet;
import com.google.bigtable.v2.SampleRowKeysRequest;
import com.google.bigtable.v2.SampleRowKeysResponse;
import com.google.bigtable.v2.Value;
import com.google.iam.v1.GetIamPolicyRequest;
import com.google.iam.v1.Policy;
import com.google.iam.v1.SetIamPolicyRequest;
import com.google.longrunning.Operation;
import com.google.protobuf.ByteString;
import com.google.protobuf.FieldMask;
import com.google.protobuf.InvalidProtocolBufferException;
import io.floci.core.storage.InMemoryStorage;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.iam.IamService;
import io.floci.gcp.services.iam.IamServices;
import io.floci.gcp.services.iam.model.StoredPolicy;
import io.grpc.Status;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Authorized view administration and data access through views. The data cases follow the official clients'
 * integration tests against Bigtable (java-bigtable ReadIT, MutateRowIT, CheckAndMutateIT, ReadModifyWriteIT,
 * SampleRowsIT and google-cloud-go TestIntegration_AuthorizedView).
 */
class BigtableAuthorizedViewServiceTest {

    private static final String INSTANCE = "projects/p1/instances/i1";
    private static final String TABLE = INSTANCE + "/tables/t1";
    private static final String VIEW = TABLE + "/authorizedViews/v1";

    private final BigtableRowStore rowStore = new BigtableRowStore(new InMemoryStorage<>());
    private final BigtableLocks locks = new BigtableLocks();
    private final IamService iam = IamServices.inMemory();
    private final BigtableTableService tables = new BigtableTableService(new InMemoryStorage<>(), rowStore, locks,
            iam);
    private final BigtableAuthorizedViewService views = new BigtableAuthorizedViewService(tables, locks, iam);
    private final BigtableDataService data = new BigtableDataService(tables, rowStore, locks);

    @BeforeEach
    void createTable() {
        tables.createTable(CreateTableRequest.newBuilder().setParent(INSTANCE).setTableId("t1")
                .setTable(Table.newBuilder().putColumnFamilies("fam1", ColumnFamily.getDefaultInstance())
                        .putColumnFamilies("fam2", ColumnFamily.getDefaultInstance()))
                .build());
    }

    @Test
    void createGetListUpdateAndDelete() throws InvalidProtocolBufferException {
        Operation created = views.createAuthorizedView(create("v1", subset(List.of("row#"),
                Map.of("fam1", family(List.of("qualifier"), List.of("prefix#")))), true));
        AuthorizedView view = created.getResponse().unpack(AuthorizedView.class);
        assertTrue(created.getDone());
        assertEquals(VIEW, view.getName());
        assertTrue(view.getDeletionProtection());
        assertFalse(view.getEtag().isEmpty());
        assertEquals(List.of(bytes("row#")), view.getSubsetView().getRowPrefixesList());

        assertEquals(view, views.getAuthorizedView(GetAuthorizedViewRequest.newBuilder().setName(VIEW).build()));
        assertEquals(view.toBuilder().clearSubsetView().build(), views.getAuthorizedView(GetAuthorizedViewRequest
                .newBuilder().setName(VIEW).setView(AuthorizedView.ResponseView.BASIC).build()));
        views.createAuthorizedView(create("v0", AuthorizedView.SubsetView.getDefaultInstance(), false));
        assertEquals(List.of(AuthorizedView.newBuilder().setName(TABLE + "/authorizedViews/v0").build(),
                        AuthorizedView.newBuilder().setName(VIEW).build()),
                views.listAuthorizedViews(ListAuthorizedViewsRequest.newBuilder().setParent(TABLE).build())
                        .getAuthorizedViewsList());

        assertCode(Status.Code.FAILED_PRECONDITION, () -> views.deleteAuthorizedView(delete(VIEW, "")));
        assertCode(Status.Code.FAILED_PRECONDITION, () -> tables.deleteTable(DeleteTableRequest.newBuilder()
                .setName(TABLE).build()));

        // Only the masked field changes; the subset view stays.
        AuthorizedView updated = views.updateAuthorizedView(UpdateAuthorizedViewRequest.newBuilder()
                        .setAuthorizedView(AuthorizedView.newBuilder().setName(VIEW).setDeletionProtection(false))
                        .setUpdateMask(FieldMask.newBuilder().addPaths("deletion_protection")).build())
                .getResponse().unpack(AuthorizedView.class);
        assertFalse(updated.getDeletionProtection());
        assertEquals(view.getSubsetView(), updated.getSubsetView());
        assertFalse(updated.getEtag().equals(view.getEtag()));

        assertCode(Status.Code.ABORTED, () -> views.deleteAuthorizedView(delete(VIEW, view.getEtag())));
        views.deleteAuthorizedView(delete(VIEW, updated.getEtag()));
        assertCode(Status.Code.NOT_FOUND, () -> views.getAuthorizedView(GetAuthorizedViewRequest.newBuilder()
                .setName(VIEW).build()));
        assertCode(Status.Code.NOT_FOUND, () -> views.deleteAuthorizedView(delete(VIEW, "")));
    }

    @Test
    void createAndUpdateValidateTheirInput() {
        views.createAuthorizedView(create("v1", AuthorizedView.SubsetView.getDefaultInstance(), false));

        assertCode(Status.Code.ALREADY_EXISTS, () -> views.createAuthorizedView(create("v1",
                AuthorizedView.SubsetView.getDefaultInstance(), false)));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> views.createAuthorizedView(create("bad/id",
                AuthorizedView.SubsetView.getDefaultInstance(), false)));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> views.createAuthorizedView(CreateAuthorizedViewRequest
                .newBuilder().setParent(TABLE).setAuthorizedViewId("v2").build()));
        assertCode(Status.Code.NOT_FOUND, () -> views.createAuthorizedView(create("v1",
                AuthorizedView.SubsetView.getDefaultInstance(), false).toBuilder()
                .setParent(INSTANCE + "/tables/nope").build()));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> views.updateAuthorizedView(UpdateAuthorizedViewRequest
                .newBuilder().setAuthorizedView(AuthorizedView.newBuilder().setName(VIEW))
                .setUpdateMask(FieldMask.newBuilder().addPaths("etag")).build()));
        assertCode(Status.Code.ABORTED, () -> views.updateAuthorizedView(UpdateAuthorizedViewRequest.newBuilder()
                .setAuthorizedView(AuthorizedView.newBuilder().setName(VIEW).setEtag("stale")).build()));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> views.listAuthorizedViews(ListAuthorizedViewsRequest
                .newBuilder().setParent(TABLE).setPageSize(-1).build()));
    }

    @Test
    void viewsCannotNameAFamilyTheTableLacks() {
        AuthorizedView.SubsetView missing = subset(List.of("r"), Map.of("fam1", family(List.of(), List.of("")),
                "pii", family(List.of(), List.of(""))));
        GcpException created = assertThrows(GcpException.class, () -> views.createAuthorizedView(create("v1",
                missing, false)));
        assertEquals(Status.Code.INVALID_ARGUMENT, created.getGrpcCode());
        assertEquals("Column family doesn't exist: pii", created.getMessage());
        assertEquals(0, views.listAuthorizedViews(ListAuthorizedViewsRequest.newBuilder().setParent(TABLE).build())
                .getAuthorizedViewsCount());

        createView(List.of("r"), Map.of("fam1", family(List.of(), List.of(""))));
        GcpException updated = assertThrows(GcpException.class, () -> views.updateAuthorizedView(
                UpdateAuthorizedViewRequest.newBuilder().setAuthorizedView(AuthorizedView.newBuilder().setName(VIEW)
                                .setSubsetView(missing))
                        .setUpdateMask(FieldMask.newBuilder().addPaths("subset_view")).setIgnoreWarnings(true)
                        .build()));
        assertEquals(Status.Code.INVALID_ARGUMENT, updated.getGrpcCode());
        assertEquals("Column family doesn't exist: pii", updated.getMessage());
        assertEquals(Set.of("fam1"), views.getAuthorizedView(GetAuthorizedViewRequest.newBuilder().setName(VIEW)
                .build()).getSubsetView().getFamilySubsetsMap().keySet());
    }

    @Test
    void subsetViewsFollowBigtablesLimits() {
        GcpException tooComplex = assertThrows(GcpException.class, () -> views.createAuthorizedView(create("v1",
                subset(List.of(), Map.of("fam1", family(List.of("a", "b", "c", "d", "e", "f"), List.of()),
                        "fam2", family(List.of("a", "b", "c"), List.of("p", "q")))), false)));
        GcpException overlapping = assertThrows(GcpException.class, () -> views.createAuthorizedView(create("v1",
                subset(List.of("r10", "r100", "s"), Map.of()), false)));

        assertEquals(Status.Code.INVALID_ARGUMENT, tooComplex.getGrpcCode());
        assertEquals("The resulting Authorized View is too complex. An Authorized View can reference, at most, 10"
                + " distinct qualifiers or qualifier subsets.", tooComplex.getMessage());
        assertEquals(Status.Code.INVALID_ARGUMENT, overlapping.getGrpcCode());
        assertEquals("Overlapping row prefixes '(r100,r10)'", overlapping.getMessage());
        GcpException nested = assertThrows(GcpException.class, () -> views.createAuthorizedView(create("v1",
                subset(List.of("ba", "abc", "a", "b", "ab", "c"), Map.of()), false)));
        assertEquals("Overlapping row prefixes '(ab,a), (abc,a), (abc,ab), (ba,b)'", nested.getMessage());
        views.createAuthorizedView(create("v1", subset(List.of(), Map.of("fam1",
                family(List.of("a", "b", "c", "d", "e"), List.of("p", "q", "r", "s", "t")))), false));
    }

    @Test
    void narrowingAViewNeedsIgnoreWarnings() throws InvalidProtocolBufferException {
        createView(List.of("row#"), Map.of("fam1", family(List.of("q1"), List.of("p"))));
        AuthorizedView.SubsetView narrower = subset(List.of("row#1"), Map.of("fam1", family(List.of("q1"),
                List.of())));
        AuthorizedView.SubsetView wider = subset(List.of("row"), Map.of("fam1", family(List.of(), List.of("")),
                "fam2", family(List.of(), List.of(""))));

        GcpException e = assertThrows(GcpException.class, () -> updateSubset(narrower, false));
        AuthorizedView widened = updateSubset(wider, false).getResponse().unpack(AuthorizedView.class);
        AuthorizedView narrowed = updateSubset(narrower, true).getResponse().unpack(AuthorizedView.class);

        assertEquals(Status.Code.FAILED_PRECONDITION, e.getGrpcCode());
        assertTrue(e.getMessage().startsWith("The updated Authorized View " + VIEW + " may be more restrictive"));
        assertEquals(wider, widened.getSubsetView());
        assertEquals(narrower, narrowed.getSubsetView());
    }

    @Test
    void coversFindsThePrefixThatCoversEachRow() {
        AuthorizedView.SubsetView next = subset(List.of("a", "b1", "b3", "c"), Map.of());

        assertTrue(BigtableAuthorizedViewService.covers(next, subset(List.of("a", "a2", "b1x", "b3", "cz"),
                Map.of())));
        assertFalse(BigtableAuthorizedViewService.covers(next, subset(List.of("b2"), Map.of())));
        assertFalse(BigtableAuthorizedViewService.covers(next, subset(List.of("b"), Map.of())));
        assertFalse(BigtableAuthorizedViewService.covers(next, subset(List.of("0"), Map.of())));
    }

    @Test
    void coversChecksTheColumnsOfTheSameRows() {
        AuthorizedView.SubsetView current = subset(List.of("r"), Map.of("fam1", family(List.of("q1", "q2"),
                List.of("ab")), "fam2", family(List.of(), List.of(""))));

        assertTrue(BigtableAuthorizedViewService.covers(current, current));
        assertFalse(BigtableAuthorizedViewService.covers(subset(List.of("r"), Map.of("fam1", family(List.of("q1"),
                List.of("ab")), "fam2", family(List.of(), List.of("")))), current));
        assertFalse(BigtableAuthorizedViewService.covers(subset(List.of("r"), Map.of("fam1",
                family(List.of("q1", "q2"), List.of()), "fam2", family(List.of(), List.of("")))), current));
        assertFalse(BigtableAuthorizedViewService.covers(subset(List.of("r"), Map.of("fam1",
                family(List.of("q1", "q2"), List.of("ab")))), current));
        assertFalse(BigtableAuthorizedViewService.covers(subset(List.of("r"), Map.of("fam1",
                family(List.of("q1", "q2"), List.of("abc")), "fam2", family(List.of(), List.of("")))), current));
        assertTrue(BigtableAuthorizedViewService.covers(subset(List.of("r"), Map.of("fam1",
                family(List.of(), List.of("q", "a")), "fam2", family(List.of(), List.of("")))), current));
        assertTrue(BigtableAuthorizedViewService.covers(current, subset(List.of("r"), Map.of("fam1",
                family(List.of("q1"), List.of("abc"))))));
    }

    @Test
    void updatesWithAnEmptyMaskSetTheGivenFieldsAndWithAStarEveryField() throws InvalidProtocolBufferException {
        createView(List.of("r1"), Map.of());
        AuthorizedView.SubsetView wider = subset(List.of("r"), Map.of());

        AuthorizedView updated = views.updateAuthorizedView(UpdateAuthorizedViewRequest.newBuilder()
                .setAuthorizedView(AuthorizedView.newBuilder().setName(VIEW).setSubsetView(wider)
                        .setDeletionProtection(true)).build()).getResponse().unpack(AuthorizedView.class);
        assertEquals(wider, updated.getSubsetView());
        assertTrue(updated.getDeletionProtection());

        AuthorizedView unchanged = views.updateAuthorizedView(UpdateAuthorizedViewRequest.newBuilder()
                .setAuthorizedView(AuthorizedView.newBuilder().setName(VIEW)).build()).getResponse()
                .unpack(AuthorizedView.class);
        assertEquals(wider, unchanged.getSubsetView());
        assertTrue(unchanged.getDeletionProtection());

        AuthorizedView.SubsetView widest = subset(List.of("q", "r"), Map.of());
        AuthorizedView subsetOnly = views.updateAuthorizedView(UpdateAuthorizedViewRequest.newBuilder()
                .setAuthorizedView(AuthorizedView.newBuilder().setName(VIEW).setSubsetView(widest)).build())
                .getResponse().unpack(AuthorizedView.class);
        assertEquals(widest, subsetOnly.getSubsetView());
        assertTrue(subsetOnly.getDeletionProtection());

        UpdateAuthorizedViewRequest star = UpdateAuthorizedViewRequest.newBuilder()
                .setAuthorizedView(AuthorizedView.newBuilder().setName(VIEW))
                .setUpdateMask(FieldMask.newBuilder().addPaths("*")).build();
        assertCode(Status.Code.FAILED_PRECONDITION, () -> views.updateAuthorizedView(star));
        AuthorizedView cleared = views.updateAuthorizedView(star.toBuilder().setIgnoreWarnings(true).build())
                .getResponse().unpack(AuthorizedView.class);
        assertEquals(AuthorizedView.SubsetView.getDefaultInstance(), cleared.getSubsetView());
        assertFalse(cleared.getDeletionProtection());
    }

    @Test
    void viewsWithManyRowPrefixesAreCheckedQuickly() {
        List<String> prefixes = IntStream.range(0, 100_000).mapToObj(i -> String.format("k%06d", i)).toList();

        Map<String, AuthorizedView.FamilySubsets> wholeFamily = Map.of("fam1", family(List.of(), List.of("")));
        RowSet.Builder keys = RowSet.newBuilder();
        MutateRowsRequest.Builder writes = MutateRowsRequest.newBuilder().setAuthorizedViewName(VIEW);
        for (int i = 0; i < 20_000; i++) {
            String key = String.format("k%06d-row", i * 5);
            keys.addRowKeys(bytes(key));
            writes.addEntries(entry(key, set("fam1", "q", "v")));
        }

        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
            createView(prefixes, wholeFamily);
            updateSubset(subset(prefixes, wholeFamily), false);
            data.mutateRows(writes.build());
            assertEquals(20_000, read(ReadRowsRequest.newBuilder().setAuthorizedViewName(VIEW).setRows(keys)
                    .build()).size());
        });
    }

    @Test
    void anOverlapErrorListsAtMost100PairsHoweverManyPrefixesNest() {
        List<String> nested = IntStream.rangeClosed(1, 3000).mapToObj("a"::repeat).toList();

        GcpException e = assertTimeoutPreemptively(Duration.ofSeconds(10),
                () -> assertThrows(GcpException.class, () -> createView(nested, Map.of())));

        assertEquals(Status.Code.INVALID_ARGUMENT, e.getGrpcCode());
        assertTrue(e.getMessage().startsWith("Overlapping row prefixes '(aa,a), (aaa,a), (aaa,aa), (aaaa,a), "),
                e.getMessage().substring(0, 80));
        assertEquals(BigtableAuthorizedViewService.MAX_LISTED_OVERLAPS, e.getMessage().split("\\), \\(").length);
    }

    @Test
    void sampleRowKeysThroughAViewOfManyPrefixesOverManySplitsIsQuick() {
        CreateTableRequest.Builder table = CreateTableRequest.newBuilder().setParent(INSTANCE).setTableId("t2")
                .setTable(Table.newBuilder().putColumnFamilies("fam1", ColumnFamily.getDefaultInstance()));
        AuthorizedView.SubsetView.Builder prefixes = AuthorizedView.SubsetView.newBuilder();
        for (int i = 0; i < 20_000; i++) {
            String prefix = String.format("k%06d", 2 * i + 1);
            prefixes.addRowPrefixes(bytes(prefix));
            // A split at a range's start is not inside it; one after the start is.
            table.addInitialSplits(split(prefix)).addInitialSplits(split(prefix + "m"));
        }
        tables.createTable(table.build());
        views.createAuthorizedView(CreateAuthorizedViewRequest.newBuilder().setParent(INSTANCE + "/tables/t2")
                .setAuthorizedViewId("many").setAuthorizedView(AuthorizedView.newBuilder().setSubsetView(prefixes))
                .build());

        List<String> keys = assertTimeoutPreemptively(Duration.ofSeconds(10), () -> data.sampleRowKeys(
                SampleRowKeysRequest.newBuilder().setAuthorizedViewName(INSTANCE + "/tables/t2/authorizedViews/many")
                        .build()).stream().map(sample -> sample.getRowKey().toStringUtf8()).toList());

        assertEquals(40_000, keys.size());
        assertEquals(List.of("k000001m", "k000002", "k000003m", "k000004"), keys.subList(0, 4));
    }

    @Test
    void aFamilyAViewNamesCannotBeDropped() {
        createView(List.of(), Map.of("fam2", family(List.of(), List.of(""))));

        GcpException e = assertThrows(GcpException.class, () -> tables.modifyColumnFamilies(
                ModifyColumnFamiliesRequest.newBuilder().setName(TABLE).setIgnoreWarnings(true)
                        .addModifications(ModifyColumnFamiliesRequest.Modification.newBuilder().setId("fam2")
                                .setDrop(true)).build()));

        assertEquals(Status.Code.FAILED_PRECONDITION, e.getGrpcCode());
        assertEquals("Unable to delete the column family: fam2 from the table " + TABLE + " because it is currently"
                + " referenced by the following Authorized Views: {v1}.", e.getMessage());
        tables.modifyColumnFamilies(ModifyColumnFamiliesRequest.newBuilder().setName(TABLE)
                .addModifications(ModifyColumnFamiliesRequest.Modification.newBuilder().setId("fam1")
                        .setDrop(true)).build());
    }

    @Test
    void aViewCreationWaitingForATableDeletionFindsNoTable() throws Exception {
        ReentrantReadWriteLock tableLock = (ReentrantReadWriteLock) locks.table(TABLE);
        Competing creation;
        tableLock.writeLock().lock();
        try {
            creation = start(() -> createView(List.of("r"), Map.of()));
            awaitQueuedOn(tableLock, creation);
            tables.deleteTable(DeleteTableRequest.newBuilder().setName(TABLE).build());
        } finally {
            tableLock.writeLock().unlock();
        }

        assertEquals(Status.Code.NOT_FOUND, failure(creation).getGrpcCode());
    }

    @Test
    void aTableDeletionWaitingForAViewCreationDeletesTheView() throws Exception {
        ReentrantReadWriteLock tableLock = (ReentrantReadWriteLock) locks.table(TABLE);
        Competing[] calls = new Competing[2];
        // The creation holds the table lock and waits for the view's policy lock, which the test holds.
        iam.withPolicyLocks(List.of(VIEW), () -> {
            calls[0] = start(() -> createView(List.of("r"), Map.of()));
            await(() -> tableLock.isWriteLocked() && calls[0].thread().getState() == Thread.State.BLOCKED,
                    "the creation blocked on the policy lock");
            calls[1] = start(() -> tables.deleteTable(DeleteTableRequest.newBuilder().setName(TABLE).build()));
            awaitQueuedOn(tableLock, calls[1]);
            return null;
        });

        calls[0].task().get(10, TimeUnit.SECONDS);
        calls[1].task().get(10, TimeUnit.SECONDS);
        createTable();
        assertEquals(0, views.listAuthorizedViews(ListAuthorizedViewsRequest.newBuilder().setParent(TABLE).build())
                .getAuthorizedViewsCount());
        assertTrue(iam.getPolicy(TABLE).getBindings().isEmpty());
    }

    @Test
    void aViewPolicyWriteWaitingForItsTableDeletionAnswersThatTheTableIsGone() throws Exception {
        createView(List.of("r"), Map.of());
        Competing[] write = new Competing[1];
        // The policy write waits for the view's policy lock, which the test holds while it deletes the table.
        iam.withPolicyLocks(List.of(VIEW), () -> {
            write[0] = start(() -> tables.setIamPolicy(SetIamPolicyRequest.newBuilder().setResource(VIEW)
                    .setPolicy(Policy.getDefaultInstance()).build()));
            await(() -> write[0].thread().getState() == Thread.State.BLOCKED, "the policy write blocked");
            tables.deleteTable(DeleteTableRequest.newBuilder().setName(TABLE).build());
            return null;
        });

        GcpException e = failure(write[0]);
        assertEquals(Status.Code.NOT_FOUND, e.getGrpcCode());
        assertEquals("Table not found", e.getMessage());
    }

    @Test
    void aWriteThroughAViewWaitingForItsUpdateIsCheckedAgainstTheNewSubset() throws Exception {
        createView(List.of("r"), Map.of("fam1", family(List.of(), List.of(""))));
        ReentrantReadWriteLock tableLock = (ReentrantReadWriteLock) locks.table(TABLE);
        Competing write;
        tableLock.writeLock().lock();
        try {
            write = start(() -> viewMutate("r1", set("fam1", "q", "v")));
            awaitQueuedOn(tableLock, write);
            updateSubset(subset(List.of("r"), Map.of("fam2", family(List.of(), List.of("")))), true);
        } finally {
            tableLock.writeLock().unlock();
        }

        assertEquals(Status.Code.PERMISSION_DENIED, failure(write).getGrpcCode());
        assertEquals(List.of(), read(ReadRowsRequest.newBuilder().setTableName(TABLE).build()));
    }

    @Test
    void aViewUpdateWaitingForAWriteThroughItAppliesAfterTheWrite() throws Exception {
        createView(List.of("r"), Map.of("fam1", family(List.of(), List.of(""))));
        ReentrantReadWriteLock tableLock = (ReentrantReadWriteLock) locks.table(TABLE);
        Competing write;
        Competing update;
        synchronized (locks.row(BigtableRowStore.key(tables.requireTable(TABLE), bytes("r1")))) {
            write = start(() -> viewMutate("r1", set("fam1", "q", "v")));
            await(() -> tableLock.getReadLockCount() == 1 && write.thread().getState() == Thread.State.BLOCKED,
                    "the write blocked on the row monitor");
            update = start(() -> updateSubset(subset(List.of("r"), Map.of("fam2", family(List.of(), List.of("")))),
                    true));
            awaitQueuedOn(tableLock, update);
        }

        write.task().get(10, TimeUnit.SECONDS);
        update.task().get(10, TimeUnit.SECONDS);
        assertEquals(1, read(ReadRowsRequest.newBuilder().setTableName(TABLE).build()).size());
        assertEquals(List.of(), read(ReadRowsRequest.newBuilder().setAuthorizedViewName(VIEW).build()));
    }

    @Test
    void aFamilyDropWaitingForAViewCreationNamingItFails() throws Exception {
        ReentrantReadWriteLock tableLock = (ReentrantReadWriteLock) locks.table(TABLE);
        Competing[] calls = new Competing[2];
        iam.withPolicyLocks(List.of(VIEW), () -> {
            calls[0] = start(() -> createView(List.of("r"), Map.of("fam2", family(List.of(), List.of("")))));
            await(() -> tableLock.isWriteLocked() && calls[0].thread().getState() == Thread.State.BLOCKED,
                    "the creation blocked on the policy lock");
            calls[1] = start(() -> tables.modifyColumnFamilies(ModifyColumnFamiliesRequest.newBuilder()
                    .setName(TABLE).setIgnoreWarnings(true).addModifications(ModifyColumnFamiliesRequest
                            .Modification.newBuilder().setId("fam2").setDrop(true)).build()));
            awaitQueuedOn(tableLock, calls[1]);
            return null;
        });

        calls[0].task().get(10, TimeUnit.SECONDS);
        assertEquals(Status.Code.FAILED_PRECONDITION, failure(calls[1]).getGrpcCode());
        assertTrue(BigtableTableService.schemaOf(tables.requireTable(TABLE)).containsColumnFamilies("fam2"));
    }

    @Test
    void listPagesThroughTheViews() {
        for (String id : List.of("c", "a", "b")) {
            views.createAuthorizedView(create(id, AuthorizedView.SubsetView.getDefaultInstance(), false));
        }

        ListAuthorizedViewsResponse first = views.listAuthorizedViews(ListAuthorizedViewsRequest.newBuilder()
                .setParent(TABLE).setPageSize(2).setView(AuthorizedView.ResponseView.FULL).build());
        ListAuthorizedViewsResponse second = views.listAuthorizedViews(ListAuthorizedViewsRequest.newBuilder()
                .setParent(TABLE).setPageToken(first.getNextPageToken()).build());

        assertEquals(List.of(TABLE + "/authorizedViews/a", TABLE + "/authorizedViews/b"),
                first.getAuthorizedViewsList().stream().map(AuthorizedView::getName).toList());
        assertTrue(first.getAuthorizedViews(0).hasSubsetView());
        assertEquals(List.of(TABLE + "/authorizedViews/c"),
                second.getAuthorizedViewsList().stream().map(AuthorizedView::getName).toList());
        assertEquals("", second.getNextPageToken());
        String otherTable = TABLE.replace("/tables/", "/tables/other-");
        assertEquals(Status.Code.INVALID_ARGUMENT, assertThrows(GcpException.class, () -> views.listAuthorizedViews(
                ListAuthorizedViewsRequest.newBuilder().setParent(otherTable).setPageToken(first.getNextPageToken())
                        .build())).getGrpcCode());
    }

    @Test
    void deletingTheTableOrViewDeletesTheirPolicies() {
        views.createAuthorizedView(create("v1", AuthorizedView.SubsetView.getDefaultInstance(), false));
        grant(TABLE);
        grant(VIEW);

        views.deleteAuthorizedView(delete(VIEW, ""));
        assertTrue(iam.policyForEvaluation(VIEW).getBindings().isEmpty());
        views.createAuthorizedView(create("v1", AuthorizedView.SubsetView.getDefaultInstance(), false));
        assertTrue(iam.getPolicy(VIEW).getBindings().isEmpty());

        grant(VIEW);
        tables.deleteTable(DeleteTableRequest.newBuilder().setName(TABLE).build());
        assertTrue(iam.policyForEvaluation(TABLE).getBindings().isEmpty());
        assertTrue(iam.policyForEvaluation(VIEW).getBindings().isEmpty());
        createTable();
        views.createAuthorizedView(create("v1", AuthorizedView.SubsetView.getDefaultInstance(), false));
        assertTrue(iam.getPolicy(TABLE).getBindings().isEmpty());
        assertTrue(iam.getPolicy(VIEW).getBindings().isEmpty());
    }

    @Test
    void readsSeeOnlyTheViewsRowsAndColumns() {
        createView(List.of("r1"), Map.of("fam1", family(List.of("col1", "col2"), List.of())));
        tableMutate("r1", set("fam1", "col1", "1"), set("fam1", "col3", "hidden"), set("fam2", "column", "hidden"));
        tableMutate("r2", set("fam1", "col1", "outside"));
        tableMutate("r1b", set("fam2", "column", "only-hidden-cells"));

        List<Row> rows = read(ReadRowsRequest.newBuilder().setAuthorizedViewName(VIEW).build());

        assertEquals(1, rows.size());
        assertEquals("r1", rows.getFirst().getKey().toStringUtf8());
        assertEquals(1, rows.getFirst().getFamiliesCount());
        assertEquals(List.of(bytes("col1")), rows.getFirst().getFamilies(0).getColumnsList().stream()
                .map(column -> column.getQualifier()).toList());
        assertEquals(List.of(), read(ReadRowsRequest.newBuilder().setAuthorizedViewName(VIEW)
                .setRows(RowSet.newBuilder().addRowKeys(bytes("r2"))).build()));
        assertEquals(List.of(), read(ReadRowsRequest.newBuilder().setAuthorizedViewName(VIEW)
                .setRows(RowSet.newBuilder().addRowRanges(RowRange.newBuilder().setStartKeyClosed(bytes("r1c"))))
                .build()));
        // The filter sees only the view's cells.
        assertEquals(List.of(), read(ReadRowsRequest.newBuilder().setAuthorizedViewName(VIEW)
                .setFilter(RowFilter.newBuilder().setFamilyNameRegexFilter("fam2")).build()));
        assertEquals(3, read(ReadRowsRequest.newBuilder().setTableName(TABLE).build()).size());
    }

    @Test
    void aReadThroughAViewOfARowPastTheReadLimitFailsNamingTheView() {
        createView(List.of(""), Map.of("fam1", family(List.of(), List.of(""))));
        ByteString ninetyMiB = ByteString.copyFrom(new byte[90 << 20]);
        tableMutate("big", set("fam1", "q1", ninetyMiB), set("fam1", "q2", ninetyMiB), set("fam1", "q3", ninetyMiB));
        RecordingStreamObserver<ReadRowsResponse> observer = new RecordingStreamObserver<>(Integer.MAX_VALUE);

        data.readRows(ReadRowsRequest.newBuilder().setAuthorizedViewName(VIEW).build(),
                FeatureFlags.getDefaultInstance(), observer).run();

        assertFalse(observer.completed);
        Status status = Status.fromThrowable(observer.error);
        assertEquals(Status.Code.FAILED_PRECONDITION, status.getCode());
        assertTrue(status.getDescription().startsWith("Error while reading Authorized View '" + VIEW
                + "' : Read returned 270MiB from row 'big' which exceeds the limit of 256MiB."),
                status.getDescription());
    }

    @Test
    void mutationsOutsideTheViewAreDenied() {
        createView(List.of("row#"), Map.of("fam1", family(List.of(), List.of("qualifier")),
                "fam2", family(List.of(), List.of(""))));

        viewMutate("row#1", set("fam1", "qualifier1", "v"), set("fam1", "qualifier2", "v"),
                set("fam2", "anything", "v"));
        viewMutate("row#1", deleteColumn("fam1", "qualifier2"));
        viewMutate("row#1", Mutation.newBuilder().setDeleteFromFamily(Mutation.DeleteFromFamily.newBuilder()
                .setFamilyName("fam2")).build());

        GcpException outside = assertThrows(GcpException.class, () -> viewMutate("outside",
                set("fam1", "qualifier", "v")));
        assertEquals(Status.Code.PERMISSION_DENIED, outside.getGrpcCode());
        assertEquals("Cannot mutate from " + VIEW + " because the mutation contains cells outside the Authorized"
                + " View.", outside.getMessage());
        assertCode(Status.Code.PERMISSION_DENIED, () -> viewMutate("row#1", set("fam1", "other", "v")));
        assertCode(Status.Code.PERMISSION_DENIED, () -> viewMutate("row#1", deleteColumn("fam1", "other")));
        assertCode(Status.Code.PERMISSION_DENIED, () -> viewMutate("row#1", Mutation.newBuilder()
                .setDeleteFromFamily(Mutation.DeleteFromFamily.newBuilder().setFamilyName("fam1")).build()));
        assertCode(Status.Code.PERMISSION_DENIED, () -> viewMutate("row#1", Mutation.newBuilder()
                .setDeleteFromRow(Mutation.DeleteFromRow.getDefaultInstance()).build()));
        // Aggregate mutations outside the view are denied before the table's schema is consulted, so the answer
        // does not tell whether the family exists.
        for (String family : List.of("fam1", "missing")) {
            assertCode(Status.Code.PERMISSION_DENIED, () -> viewMutate("row#1", Mutation.newBuilder()
                    .setAddToCell(Mutation.AddToCell.newBuilder().setFamilyName(family)
                            .setColumnQualifier(Value.newBuilder().setRawValue(bytes("other")))
                            .setTimestamp(Value.newBuilder().setRawTimestampMicros(1000))
                            .setInput(Value.newBuilder().setIntValue(1))).build()));
            assertCode(Status.Code.PERMISSION_DENIED, () -> viewMutate("row#1", Mutation.newBuilder()
                    .setMergeToCell(Mutation.MergeToCell.newBuilder().setFamilyName(family)
                            .setColumnQualifier(Value.newBuilder().setRawValue(bytes("other")))
                            .setTimestamp(Value.newBuilder().setRawTimestampMicros(1000))
                            .setInput(Value.newBuilder().setBytesValue(ByteString.copyFrom(new byte[Long.BYTES]))))
                    .build()));
        }
        // A denied mutation changes nothing, also not the allowed mutations of the same request.
        assertCode(Status.Code.PERMISSION_DENIED, () -> viewMutate("row#1", set("fam1", "qualifier3", "v"),
                set("fam1", "other", "v")));

        Row row = read(ReadRowsRequest.newBuilder().setTableName(TABLE).build()).getFirst();
        assertEquals(1, row.getFamiliesCount());
        assertEquals(List.of(bytes("qualifier1")), row.getFamilies(0).getColumnsList().stream()
                .map(column -> column.getQualifier()).toList());
    }

    @Test
    void aggregateMutationsThroughAViewStayInsideIt() {
        Type sum = Type.newBuilder().setAggregateType(Type.Aggregate.newBuilder()
                .setInputType(Type.newBuilder().setInt64Type(Type.Int64.newBuilder().setEncoding(Type.Int64.Encoding
                        .newBuilder().setBigEndianBytes(Type.Int64.Encoding.BigEndianBytes.getDefaultInstance()))))
                .setSum(Type.Aggregate.Sum.getDefaultInstance())).build();
        tables.modifyColumnFamilies(ModifyColumnFamiliesRequest.newBuilder().setName(TABLE)
                .addModifications(ModifyColumnFamiliesRequest.Modification.newBuilder().setId("agg")
                        .setCreate(ColumnFamily.newBuilder().setValueType(sum))).build());
        createView(List.of("r"), Map.of("agg", family(List.of("q"), List.of())));

        viewMutate("r1", aggregate(true, "q", 5), aggregate(false, "q", 2));
        assertCode(Status.Code.PERMISSION_DENIED, () -> viewMutate("r1", aggregate(true, "other", 1)));
        assertCode(Status.Code.PERMISSION_DENIED, () -> viewMutate("r1", aggregate(false, "other", 1)));

        Row row = read(ReadRowsRequest.newBuilder().setTableName(TABLE).build()).getFirst();
        assertEquals(List.of(bytes("q")), row.getFamilies(0).getColumnsList().stream()
                .map(column -> column.getQualifier()).toList());
        assertEquals(7, row.getFamilies(0).getColumns(0).getCells(0).getValue().asReadOnlyByteBuffer().getLong());
    }

    @Test
    void mutateRowsReportsEntriesOutsideTheViewOneByOne() {
        createView(List.of("r1"), Map.of("fam1", family(List.of("col1", "col2"), List.of())));

        MutateRowsResponse response = data.mutateRows(MutateRowsRequest.newBuilder().setAuthorizedViewName(VIEW)
                .addEntries(entry("r1", set("fam1", "col2", "1")))
                .addEntries(entry("r2", set("fam1", "col2", "1")))
                .addEntries(entry("r1", set("fam2", "column", "1")))
                .addEntries(entry("r1", set("no-such-family", "column", "1")))
                .build());

        // A family the table lacks is outside the view like any other, so it reveals nothing about the schema.
        assertEquals(List.of(Status.Code.OK.value(), Status.Code.PERMISSION_DENIED.value(),
                        Status.Code.PERMISSION_DENIED.value(), Status.Code.PERMISSION_DENIED.value()),
                response.getEntriesList().stream().map(entry -> entry.getStatus().getCode()).toList());
    }

    @Test
    void checkAndMutateChecksBothBranchesAndSeesOnlyTheView() {
        createView(List.of("row#"), Map.of("fam1", family(List.of(), List.of("qualifier"))));
        tableMutate("row#1", set("fam1", "qualifier1", "v"), set("fam2", "hidden", "v"));
        tableMutate("outside", set("fam1", "qualifier", "v"));

        CheckAndMutateRowResponse matched = data.checkAndMutateRow(checkAndMutate("row#1",
                RowFilter.newBuilder().setColumnQualifierRegexFilter(bytes("qualifier1")).build(),
                set("fam1", "qualifier3", "q1")));
        assertTrue(matched.getPredicateMatched());
        CheckAndMutateRowResponse hidden = data.checkAndMutateRow(checkAndMutate("row#1",
                RowFilter.newBuilder().setFamilyNameRegexFilter("fam2").build(), set("fam1", "qualifier4", "v")));
        assertFalse(hidden.getPredicateMatched());

        assertCode(Status.Code.PERMISSION_DENIED, () -> data.checkAndMutateRow(checkAndMutate("outside",
                RowFilter.newBuilder().setColumnQualifierRegexFilter(bytes("qualifier")).build(),
                set("fam1", "qualifier", "v"))));
        // The predicate does not match, so the denied true mutation would not even run.
        assertCode(Status.Code.PERMISSION_DENIED, () -> data.checkAndMutateRow(checkAndMutate("row#1",
                RowFilter.newBuilder().setColumnQualifierRegexFilter(bytes("qualifier")).build(),
                set("fam1", "new_qualifier", "new-value"))));
    }

    @Test
    void readModifyWriteNeedsTheRowAndColumnsInTheView() {
        createView(List.of("row#"), Map.of("fam1", family(List.of(), List.of("qualifier"))));
        ReadModifyWriteRule append = ReadModifyWriteRule.newBuilder().setFamilyName("fam1")
                .setColumnQualifier(bytes("qualifier1")).setAppendValue(bytes("a")).build();

        Row row = data.readModifyWriteRow(ReadModifyWriteRowRequest.newBuilder().setAuthorizedViewName(VIEW)
                .setRowKey(bytes("row#1")).addRules(append).build()).getRow();

        assertEquals("a", row.getFamilies(0).getColumns(0).getCells(0).getValue().toStringUtf8());
        assertCode(Status.Code.PERMISSION_DENIED, () -> data.readModifyWriteRow(ReadModifyWriteRowRequest
                .newBuilder().setAuthorizedViewName(VIEW).setRowKey(bytes("outside")).addRules(append).build()));
        assertCode(Status.Code.PERMISSION_DENIED, () -> data.readModifyWriteRow(ReadModifyWriteRowRequest
                .newBuilder().setAuthorizedViewName(VIEW).setRowKey(bytes("row#1")).addRules(append.toBuilder()
                        .setColumnQualifier(bytes("outside"))).build()));
    }

    @Test
    void sampleRowKeysCoverTheViewsRowPrefixRanges() {
        tables.createTable(CreateTableRequest.newBuilder().setParent(INSTANCE).setTableId("presplit")
                .setTable(Table.newBuilder().putColumnFamilies("cf", ColumnFamily.getDefaultInstance()))
                .addInitialSplits(split("apple")).addInitialSplits(split("food")).addInitialSplits(split("fool"))
                .addInitialSplits(split("good")).build());
        String view = INSTANCE + "/tables/presplit/authorizedViews/foo";
        views.createAuthorizedView(CreateAuthorizedViewRequest.newBuilder().setParent(INSTANCE + "/tables/presplit")
                .setAuthorizedViewId("foo").setAuthorizedView(AuthorizedView.newBuilder()
                        .setSubsetView(subset(List.of("foo"), Map.of()))).build());

        List<String> keys = data.sampleRowKeys(SampleRowKeysRequest.newBuilder().setAuthorizedViewName(view).build())
                .stream().map(SampleRowKeysResponse::getRowKey).map(ByteString::toStringUtf8).toList();

        assertEquals(List.of("food", "fool", "fop"), keys);
        // Like Bigtable, a view ignores row_range, even one the view shares no row with.
        List<String> disjoint = data.sampleRowKeys(SampleRowKeysRequest.newBuilder()
                .setAuthorizedViewName(view).setRowRange(RowRange.newBuilder().setStartKeyClosed(bytes("a"))
                        .setEndKeyOpen(bytes("b"))).build())
                .stream().map(SampleRowKeysResponse::getRowKey).map(ByteString::toStringUtf8).toList();
        assertEquals(keys, disjoint);
        views.createAuthorizedView(CreateAuthorizedViewRequest.newBuilder().setParent(INSTANCE + "/tables/presplit")
                .setAuthorizedViewId("noprefix").setAuthorizedView(AuthorizedView.newBuilder()
                        .setSubsetView(subset(List.of(), Map.of("cf", family(List.of(), List.of("")))))).build());
        assertEquals(List.of(), data.sampleRowKeys(SampleRowKeysRequest.newBuilder()
                .setAuthorizedViewName(INSTANCE + "/tables/presplit/authorizedViews/noprefix").build()));
    }

    @Test
    void rowsTheViewHidesDoNotDelayRowsFoundBeforeThem() {
        createView(List.of("r"), Map.of("fam1", family(List.of(), List.of(""))));
        tableMutate("r0", set("fam1", "q", "v"));
        for (int i = 0; i < 1500; i++) {
            tableMutate("r1%05d".formatted(i), set("fam2", "q", "hidden"));
        }
        tableMutate("r2", set("fam1", "q", "v"));
        RecordingStreamObserver<ReadRowsResponse> observer = new RecordingStreamObserver<>(Integer.MAX_VALUE);

        data.readRows(ReadRowsRequest.newBuilder().setAuthorizedViewName(VIEW).build(),
                FeatureFlags.getDefaultInstance(), observer).run();

        assertEquals(List.of(List.of(bytes("r0")), List.of(bytes("r2"))), observer.messages.stream()
                .map(response -> ReadRowsAssembler.rows(List.of(response), false).stream().map(Row::getKey).toList())
                .toList());
    }

    @Test
    void aCancelledReadThroughAViewStopsWithinAThousandScannedRows() {
        createView(List.of("r"), Map.of("fam1", family(List.of(), List.of(""))));
        for (int i = 0; i < 3 * BigtableReadRowsStream.SCANNED_ROWS_PER_REPORT; i++) {
            tableMutate("r%05d".formatted(i), set(i % 500 == 0 ? "fam1" : "fam2", "q", "v"));
        }
        RecordingStreamObserver<ReadRowsResponse> observer = new RecordingStreamObserver<>(Integer.MAX_VALUE);
        observer.cancelAfterChecks(1);

        data.readRows(ReadRowsRequest.newBuilder().setAuthorizedViewName(VIEW).build(),
                FeatureFlags.getDefaultInstance(), observer).run();

        assertTrue(observer.messages.isEmpty());
        assertFalse(observer.completed);
    }

    @Test
    void rowsWithoutCellsInTheViewAreNotScannedThroughIt() {
        createView(List.of("r"), Map.of("fam1", family(List.of(), List.of(""))));
        tableMutate("r1", set("fam1", "q", "0123456789"));
        tableMutate("r2", set("fam2", "q", "hidden".repeat(100)));
        RecordingStreamObserver<ReadRowsResponse> observer = new RecordingStreamObserver<>(Integer.MAX_VALUE);

        data.readRows(ReadRowsRequest.newBuilder().setAuthorizedViewName(VIEW)
                        .setRequestStatsView(ReadRowsRequest.RequestStatsView.REQUEST_STATS_FULL).build(),
                FeatureFlags.newBuilder().setLastScannedRowResponses(true).build(), observer).run();
        List<SampleRowKeysResponse> samples = data.sampleRowKeys(SampleRowKeysRequest.newBuilder()
                .setAuthorizedViewName(VIEW).build());

        assertEquals(List.of(bytes("r1")), ReadRowsAssembler.rows(observer.messages, false).stream()
                .map(Row::getKey).toList());
        assertTrue(observer.messages.stream().allMatch(response -> response.getLastScannedRowKey().isEmpty()));
        ReadIterationStats stats = observer.messages.getLast().getRequestStats().getFullReadStatsView()
                .getReadIterationStats();
        assertEquals(1, stats.getRowsSeenCount());
        assertEquals(1, stats.getCellsSeenCount());
        // The row key, the family, the qualifier and the value of r1's one cell.
        assertEquals(List.of(SampleRowKeysResponse.newBuilder().setRowKey(bytes("s")).setOffsetBytes(2 + 4 + 1 + 10)
                .build()), samples);
    }

    @Test
    void viewAdminRequestsAnswerAMissingViewOrTableWithBigtablesMessages() {
        String missingTable = INSTANCE + "/tables/missing";
        String viewOfMissingTable = missingTable + "/authorizedViews/v1";
        String missingView = TABLE + "/authorizedViews/missing";

        assertEquals("Failed to read: " + missingTable, notFound(() -> views.createAuthorizedView(
                CreateAuthorizedViewRequest.newBuilder().setParent(missingTable).setAuthorizedViewId("v1")
                        .setAuthorizedView(AuthorizedView.newBuilder().setSubsetView(subset(List.of("r1"), Map.of())))
                        .build())));
        assertEquals("Failed to read: " + missingTable, notFound(() -> views.listAuthorizedViews(
                ListAuthorizedViewsRequest.newBuilder().setParent(missingTable).build())));
        for (String name : List.of(viewOfMissingTable, missingView)) {
            assertEquals("Failed to read: " + name, notFound(() -> views.getAuthorizedView(
                    GetAuthorizedViewRequest.newBuilder().setName(name).build())));
            assertEquals("Failed to read: " + name, notFound(() -> views.updateAuthorizedView(
                    UpdateAuthorizedViewRequest.newBuilder().setAuthorizedView(AuthorizedView.newBuilder()
                            .setName(name)).setUpdateMask(FieldMask.newBuilder().addPaths("deletion_protection"))
                            .build())));
            assertEquals("Failed to read: " + name, notFound(() -> views.deleteAuthorizedView(delete(name, ""))));
            assertEquals("Failed to read: " + name, notFound(() -> tables.getIamPolicy(
                    GetIamPolicyRequest.newBuilder().setResource(name).build())));
        }
        assertEquals("Failed to read: " + missingView, notFound(() -> tables.setIamPolicy(
                SetIamPolicyRequest.newBuilder().setResource(missingView).setPolicy(Policy.getDefaultInstance())
                        .build())));
        assertEquals("Table not found", notFound(() -> tables.setIamPolicy(SetIamPolicyRequest.newBuilder()
                .setResource(viewOfMissingTable).setPolicy(Policy.getDefaultInstance()).build())));
    }

    @Test
    void dataRequestsAnswerAMissingViewOrTableWithBigtablesMessages() {
        String missingTable = INSTANCE + "/tables/missing";
        Mutation cell = set("fam1", "col1", "v");

        for (String name : List.of(missingTable + "/authorizedViews/v1", TABLE + "/authorizedViews/missing")) {
            String expected = name.startsWith(missingTable) ? "Not found: " + missingTable
                    : "AuthorizedView " + name + " is not found.";
            assertEquals(expected, notFound(() -> data.readRows(ReadRowsRequest.newBuilder()
                    .setAuthorizedViewName(name).build(), FeatureFlags.getDefaultInstance(),
                    new RecordingStreamObserver<>(Integer.MAX_VALUE))));
            assertEquals(expected, notFound(() -> data.sampleRowKeys(SampleRowKeysRequest.newBuilder()
                    .setAuthorizedViewName(name).build())));
            assertEquals(expected, notFound(() -> data.mutateRow(MutateRowRequest.newBuilder()
                    .setAuthorizedViewName(name).setRowKey(bytes("r1")).addMutations(cell).build())));
            assertEquals(expected, notFound(() -> data.mutateRows(MutateRowsRequest.newBuilder()
                    .setAuthorizedViewName(name).addEntries(entry("r1", cell)).build())));
            assertEquals(expected, notFound(() -> data.checkAndMutateRow(CheckAndMutateRowRequest.newBuilder()
                    .setAuthorizedViewName(name).setRowKey(bytes("r1")).addTrueMutations(cell).build())));
            assertEquals(expected, notFound(() -> data.readModifyWriteRow(ReadModifyWriteRowRequest.newBuilder()
                    .setAuthorizedViewName(name).setRowKey(bytes("r1")).addRules(ReadModifyWriteRule.newBuilder()
                            .setFamilyName("fam1").setColumnQualifier(bytes("col1")).setAppendValue(bytes("v")))
                    .build())));
        }
    }

    @Test
    void dataRequestsNameATableOrAView() {
        assertCode(Status.Code.NOT_FOUND, () -> viewMutate("r1", set("fam1", "q", "v")));
        createView(List.of(""), Map.of());
        assertCode(Status.Code.INVALID_ARGUMENT, () -> data.mutateRow(MutateRowRequest.newBuilder()
                .setTableName(TABLE).setAuthorizedViewName(VIEW).setRowKey(bytes("r1"))
                .addMutations(set("fam1", "q", "v")).build()));
        assertCode(Status.Code.INVALID_ARGUMENT, () -> data.mutateRow(MutateRowRequest.newBuilder()
                .setAuthorizedViewName(TABLE + "/authorizedViews/").setRowKey(bytes("r1"))
                .addMutations(set("fam1", "q", "v")).build()));
    }

    @Test
    void prefixEndsAreTheNextKeyAfterThePrefix() {
        assertEquals(bytes("fop"), BigtableAuthorizedView.prefixEnd(bytes("foo")));
        assertEquals(ByteString.copyFrom(new byte[] {'a' + 1}), BigtableAuthorizedView.prefixEnd(
                ByteString.copyFrom(new byte[] {'a', (byte) 0xff})));
        assertNull(BigtableAuthorizedView.prefixEnd(ByteString.copyFrom(new byte[] {(byte) 0xff})));
    }

    private Operation updateSubset(AuthorizedView.SubsetView subset, boolean ignoreWarnings) {
        return views.updateAuthorizedView(UpdateAuthorizedViewRequest.newBuilder()
                .setAuthorizedView(AuthorizedView.newBuilder().setName(VIEW).setSubsetView(subset))
                .setUpdateMask(FieldMask.newBuilder().addPaths("subset_view")).setIgnoreWarnings(ignoreWarnings)
                .build());
    }

    private void createView(List<String> rowPrefixes, Map<String, AuthorizedView.FamilySubsets> families) {
        views.createAuthorizedView(create("v1", subset(rowPrefixes, families), false));
    }

    private static CreateAuthorizedViewRequest create(String id, AuthorizedView.SubsetView subset,
            boolean deletionProtection) {
        return CreateAuthorizedViewRequest.newBuilder().setParent(TABLE).setAuthorizedViewId(id)
                .setAuthorizedView(AuthorizedView.newBuilder().setSubsetView(subset)
                        .setDeletionProtection(deletionProtection))
                .build();
    }

    private static DeleteAuthorizedViewRequest delete(String name, String etag) {
        return DeleteAuthorizedViewRequest.newBuilder().setName(name).setEtag(etag).build();
    }

    private static AuthorizedView.SubsetView subset(List<String> rowPrefixes,
            Map<String, AuthorizedView.FamilySubsets> families) {
        AuthorizedView.SubsetView.Builder subset = AuthorizedView.SubsetView.newBuilder()
                .putAllFamilySubsets(families);
        rowPrefixes.forEach(prefix -> subset.addRowPrefixes(bytes(prefix)));
        return subset.build();
    }

    private static AuthorizedView.FamilySubsets family(List<String> qualifiers, List<String> prefixes) {
        AuthorizedView.FamilySubsets.Builder family = AuthorizedView.FamilySubsets.newBuilder();
        qualifiers.forEach(qualifier -> family.addQualifiers(bytes(qualifier)));
        prefixes.forEach(prefix -> family.addQualifierPrefixes(bytes(prefix)));
        return family.build();
    }

    private void grant(String resource) {
        StoredPolicy policy = new StoredPolicy();
        policy.setBindings(List.of(Map.of("role", "roles/bigtable.reader",
                "members", List.of("user:someone@example.com"))));
        iam.setPolicy(resource, policy);
    }

    private void tableMutate(String key, Mutation... mutations) {
        data.mutateRow(MutateRowRequest.newBuilder().setTableName(TABLE).setRowKey(bytes(key))
                .addAllMutations(List.of(mutations)).build());
    }

    private void viewMutate(String key, Mutation... mutations) {
        data.mutateRow(MutateRowRequest.newBuilder().setAuthorizedViewName(VIEW).setRowKey(bytes(key))
                .addAllMutations(List.of(mutations)).build());
    }

    private static CheckAndMutateRowRequest checkAndMutate(String key, RowFilter predicate, Mutation onMatch) {
        return CheckAndMutateRowRequest.newBuilder().setAuthorizedViewName(VIEW).setRowKey(bytes(key))
                .setPredicateFilter(predicate).addTrueMutations(onMatch).build();
    }

    private List<Row> read(ReadRowsRequest request) {
        RecordingStreamObserver<ReadRowsResponse> observer = new RecordingStreamObserver<>(Integer.MAX_VALUE);
        data.readRows(request, FeatureFlags.getDefaultInstance(), observer).run();
        assertNull(observer.error);
        assertTrue(observer.completed);
        return ReadRowsAssembler.rows(observer.messages, false);
    }

    private static MutateRowsRequest.Entry entry(String key, Mutation... mutations) {
        return MutateRowsRequest.Entry.newBuilder().setRowKey(bytes(key)).addAllMutations(List.of(mutations)).build();
    }

    private static Mutation set(String family, String qualifier, String value) {
        return set(family, qualifier, bytes(value));
    }

    private static Mutation set(String family, String qualifier, ByteString value) {
        return Mutation.newBuilder().setSetCell(Mutation.SetCell.newBuilder().setFamilyName(family)
                .setColumnQualifier(bytes(qualifier)).setTimestampMicros(1000).setValue(value)).build();
    }

    /** An AddToCell ({@code add}) or a MergeToCell of the agg family. */
    private static Mutation aggregate(boolean add, String qualifier, long input) {
        Value column = Value.newBuilder().setRawValue(bytes(qualifier)).build();
        Value timestamp = Value.newBuilder().setRawTimestampMicros(1000).build();
        Value value = add ? Value.newBuilder().setIntValue(input).build() : Value.newBuilder()
                .setBytesValue(ByteString.copyFrom(ByteBuffer.allocate(Long.BYTES).putLong(input).array())).build();
        return add
                ? Mutation.newBuilder().setAddToCell(Mutation.AddToCell.newBuilder().setFamilyName("agg")
                        .setColumnQualifier(column).setTimestamp(timestamp).setInput(value)).build()
                : Mutation.newBuilder().setMergeToCell(Mutation.MergeToCell.newBuilder().setFamilyName("agg")
                        .setColumnQualifier(column).setTimestamp(timestamp).setInput(value)).build();
    }

    private static Mutation deleteColumn(String family, String qualifier) {
        return Mutation.newBuilder().setDeleteFromColumn(Mutation.DeleteFromColumn.newBuilder()
                .setFamilyName(family).setColumnQualifier(bytes(qualifier))).build();
    }

    private static CreateTableRequest.Split split(String key) {
        return CreateTableRequest.Split.newBuilder().setKey(bytes(key)).build();
    }

    private static ByteString bytes(String s) {
        return ByteString.copyFrom(s, StandardCharsets.UTF_8);
    }

    private static void assertCode(Status.Code expected, Executable call) {
        assertEquals(expected, assertThrows(GcpException.class, call).getGrpcCode());
    }

    private static String notFound(Executable call) {
        GcpException e = assertThrows(GcpException.class, call);
        assertEquals(Status.Code.NOT_FOUND, e.getGrpcCode());
        return e.getMessage();
    }

    /** A competing operation on a thread of its own. */
    private record Competing(FutureTask<Void> task, Thread thread) {
    }

    private static Competing start(Runnable call) {
        FutureTask<Void> task = new FutureTask<>(call, null);
        Thread thread = new Thread(task, "competing");
        thread.start();
        return new Competing(task, thread);
    }

    private static void awaitQueuedOn(ReentrantReadWriteLock lock, Competing competing) {
        await(() -> lock.hasQueuedThread(competing.thread()), "queued on the table lock");
    }

    private static void await(BooleanSupplier condition, String what) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                fail("never " + what);
            }
            Thread.onSpinWait();
        }
    }

    private static GcpException failure(Competing competing) {
        ExecutionException e = assertThrows(ExecutionException.class,
                () -> competing.task().get(10, TimeUnit.SECONDS));
        return assertInstanceOf(GcpException.class, e.getCause());
    }
}
