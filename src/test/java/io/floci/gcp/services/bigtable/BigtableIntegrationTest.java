package io.floci.gcp.services.bigtable;

import com.google.bigtable.admin.v2.BigtableTableAdminGrpc;
import com.google.bigtable.admin.v2.ColumnFamily;
import com.google.bigtable.admin.v2.CreateTableRequest;
import com.google.bigtable.admin.v2.DeleteTableRequest;
import com.google.bigtable.admin.v2.DropRowRangeRequest;
import com.google.bigtable.admin.v2.GcRule;
import com.google.bigtable.admin.v2.GetTableRequest;
import com.google.bigtable.admin.v2.ListTablesRequest;
import com.google.bigtable.admin.v2.ListTablesResponse;
import com.google.bigtable.admin.v2.Table;
import com.google.bigtable.admin.v2.UpdateTableRequest;
import com.google.bigtable.v2.BigtableGrpc;
import com.google.bigtable.v2.FeatureFlags;
import com.google.bigtable.v2.MutateRowRequest;
import com.google.bigtable.v2.MutateRowsRequest;
import com.google.bigtable.v2.MutateRowsResponse;
import com.google.bigtable.v2.Mutation;
import com.google.bigtable.v2.PingAndWarmRequest;
import com.google.bigtable.v2.ReadRowsRequest;
import com.google.bigtable.v2.ReadRowsResponse;
import com.google.bigtable.v2.Row;
import com.google.bigtable.v2.SampleRowKeysRequest;
import com.google.bigtable.v2.SampleRowKeysResponse;
import com.google.longrunning.Operation;
import com.google.protobuf.ByteString;
import com.google.protobuf.FieldMask;
import com.google.protobuf.InvalidProtocolBufferException;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.MetadataUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Bigtable data and table-admin gRPC services on the shared port. */
@QuarkusTest
class BigtableIntegrationTest {

    private static final String INSTANCE = "projects/bigtable-it/instances/i1";

    @TestHTTPResource
    URI endpoint;

    private ManagedChannel channel;

    @BeforeEach
    void connect() {
        channel = ManagedChannelBuilder.forAddress(endpoint.getHost(), endpoint.getPort()).usePlaintext().build();
    }

    @AfterEach
    void disconnect() throws InterruptedException {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }

    @Test
    void dataRoundTripsRowsOverGrpc() {
        BigtableGrpc.BigtableBlockingStub data = BigtableGrpc.newBlockingStub(channel)
                .withDeadlineAfter(30, TimeUnit.SECONDS);
        String table = createTable("data");
        ByteString large = ByteString.copyFrom(new byte[BigtableReadRowsStream.MAX_CHUNK_VALUE_BYTES * 2 + 3]);

        data.pingAndWarm(PingAndWarmRequest.newBuilder().setName(INSTANCE).build());
        MutateRowsResponse mutated = data.mutateRows(MutateRowsRequest.newBuilder().setTableName(table)
                .addEntries(MutateRowsRequest.Entry.newBuilder().setRowKey(ByteString.copyFromUtf8("k1"))
                        .addMutations(set(large)))
                .addEntries(MutateRowsRequest.Entry.newBuilder().setRowKey(ByteString.copyFromUtf8("k2"))
                        .addMutations(set(ByteString.copyFromUtf8("v"))))
                .build()).next();
        StatusRuntimeException emptyKey = assertThrows(StatusRuntimeException.class, () -> data.mutateRows(
                MutateRowsRequest.newBuilder().setTableName(table).addEntries(MutateRowsRequest.Entry.newBuilder()
                        .setRowKey(ByteString.EMPTY).addMutations(set(ByteString.copyFromUtf8("v")))).build()).next());
        data.mutateRow(MutateRowRequest.newBuilder().setTableName(table).setRowKey(ByteString.copyFromUtf8("k3"))
                .addMutations(set(ByteString.copyFromUtf8("v"))).build());
        List<Row> rows = ReadRowsAssembler.rows(readAll(data.readRows(ReadRowsRequest.newBuilder()
                .setTableName(table).build())), false);
        List<SampleRowKeysResponse> samples = readAll(data.sampleRowKeys(SampleRowKeysRequest.newBuilder()
                .setTableName(table).build()));
        StatusRuntimeException unknownFamily = assertThrows(StatusRuntimeException.class, () -> data.mutateRow(
                MutateRowRequest.newBuilder().setTableName(table).setRowKey(ByteString.copyFromUtf8("k1"))
                        .addMutations(Mutation.newBuilder().setDeleteFromFamily(Mutation.DeleteFromFamily
                                .newBuilder().setFamilyName("zz"))).build()));

        assertEquals(List.of(0, 0), mutated.getEntriesList().stream()
                .map(entry -> entry.getStatus().getCode()).toList());
        assertEquals(Status.Code.INVALID_ARGUMENT, emptyKey.getStatus().getCode());
        assertEquals(List.of("k1", "k2", "k3"), rows.stream().map(row -> row.getKey().toStringUtf8()).toList());
        assertEquals(large, rows.getFirst().getFamilies(0).getColumns(0).getCells(0).getValue());
        assertEquals(ByteString.EMPTY, samples.getLast().getRowKey());
        assertEquals(Status.Code.NOT_FOUND, unknownFamily.getStatus().getCode());
    }

    @Test
    void mutateRowsAnswersAboveTheClientMessageLimitArriveInSeveralMessages() {
        BigtableGrpc.BigtableBlockingStub data = BigtableGrpc.newBlockingStub(channel)
                .withDeadlineAfter(30, TimeUnit.SECONDS);
        String table = createTable("big-batch");
        // Each status names its 4 KiB row key: about 4.2 MiB in all, over the channel's default 4 MiB limit.
        MutateRowsRequest.Builder request = MutateRowsRequest.newBuilder().setTableName(table);
        for (int i = 0; i < 1000; i++) {
            request.addEntries(MutateRowsRequest.Entry.newBuilder()
                    .setRowKey(ByteString.copyFromUtf8(String.format("%04d", i) + "k".repeat(4092)))
                    .addMutations(Mutation.newBuilder().setDeleteFromFamily(Mutation.DeleteFromFamily.newBuilder()
                            .setFamilyName("zz"))));
        }

        List<MutateRowsResponse> responses = readAll(data.mutateRows(request.build()));

        assertTrue(responses.size() > 1);
        assertEquals(1000, responses.stream().mapToInt(MutateRowsResponse::getEntriesCount).sum());
    }

    @Test
    void aRowLargerThanTheDefaultClientMessageLimitArrivesInOneResponse() throws InterruptedException {
        String table = createTable("big-row");
        ByteString large = ByteString.copyFrom(new byte[5 << 20]);
        BigtableGrpc.newBlockingStub(channel).withDeadlineAfter(30, TimeUnit.SECONDS).mutateRow(MutateRowRequest
                .newBuilder().setTableName(table).setRowKey(ByteString.copyFromUtf8("k1")).addMutations(set(large))
                .build());
        // Bigtable answers a row in one response, so the official clients raise gRPC's 4 MiB default: Go and Java to
        // 256 MiB, Python to unlimited.
        ManagedChannel bigtableClientChannel = ManagedChannelBuilder.forAddress(endpoint.getHost(), endpoint.getPort())
                .usePlaintext().maxInboundMessageSize(256 << 20).build();
        try {
            List<ReadRowsResponse> responses = readAll(BigtableGrpc.newBlockingStub(bigtableClientChannel)
                    .withDeadlineAfter(30, TimeUnit.SECONDS)
                    .readRows(ReadRowsRequest.newBuilder().setTableName(table).build()));

            assertEquals(1, responses.size());
            assertTrue(responses.getFirst().getSerializedSize() > 4 << 20);
            List<Row> rows = ReadRowsAssembler.rows(responses, false);
            assertEquals(large, rows.getFirst().getFamilies(0).getColumns(0).getCells(0).getValue());
        } finally {
            bigtableClientChannel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void reverseScansNeedTheClientFeatureFlag() {
        String table = createTable("reversed");
        BigtableGrpc.BigtableBlockingStub data = BigtableGrpc.newBlockingStub(channel)
                .withDeadlineAfter(30, TimeUnit.SECONDS);
        for (String key : new String[] {"a", "b", "c"}) {
            data.mutateRow(MutateRowRequest.newBuilder().setTableName(table).setRowKey(ByteString.copyFromUtf8(key))
                    .addMutations(set(ByteString.copyFromUtf8(key))).build());
        }
        ReadRowsRequest reversed = ReadRowsRequest.newBuilder().setTableName(table).setReversed(true).build();
        Metadata headers = new Metadata();
        headers.put(BigtableFeatureFlags.HEADER, Base64.getUrlEncoder().withoutPadding().encodeToString(
                FeatureFlags.newBuilder().setReverseScans(true).build().toByteArray()));

        StatusRuntimeException withoutFlag = assertThrows(StatusRuntimeException.class,
                () -> data.readRows(reversed).next());
        List<Row> rows = ReadRowsAssembler.rows(readAll(data
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers)).readRows(reversed)), true);

        assertEquals(Status.Code.UNIMPLEMENTED, withoutFlag.getStatus().getCode());
        assertEquals(List.of("c", "b", "a"), rows.stream().map(row -> row.getKey().toStringUtf8()).toList());
    }

    @Test
    void dropRowRangeDeletesRows() {
        String table = createTable("drop");
        BigtableGrpc.BigtableBlockingStub data = BigtableGrpc.newBlockingStub(channel)
                .withDeadlineAfter(30, TimeUnit.SECONDS);
        for (String key : new String[] {"a1", "a2", "b1"}) {
            data.mutateRow(MutateRowRequest.newBuilder().setTableName(table).setRowKey(ByteString.copyFromUtf8(key))
                    .addMutations(set(ByteString.copyFromUtf8(key))).build());
        }

        BigtableTableAdminGrpc.newBlockingStub(channel).withDeadlineAfter(30, TimeUnit.SECONDS)
                .dropRowRange(DropRowRangeRequest.newBuilder().setName(table)
                        .setRowKeyPrefix(ByteString.copyFromUtf8("a")).build());

        List<Row> rows = ReadRowsAssembler.rows(readAll(data.readRows(ReadRowsRequest.newBuilder()
                .setTableName(table).build())), false);
        assertEquals(List.of("b1"), rows.stream().map(row -> row.getKey().toStringUtf8()).toList());
    }

    @Test
    void tableAdminRoundTripsATable() throws InvalidProtocolBufferException {
        BigtableTableAdminGrpc.BigtableTableAdminBlockingStub admin = BigtableTableAdminGrpc.newBlockingStub(channel)
                .withDeadlineAfter(30, TimeUnit.SECONDS);
        String name = INSTANCE + "/tables/round-trip";

        Table created = admin.createTable(CreateTableRequest.newBuilder().setParent(INSTANCE).setTableId("round-trip")
                .setTable(Table.newBuilder().putColumnFamilies("cf", ColumnFamily.newBuilder()
                        .setGcRule(GcRule.newBuilder().setMaxNumVersions(1)).build()))
                .build());
        Operation protect = admin.updateTable(UpdateTableRequest.newBuilder()
                .setTable(Table.newBuilder().setName(name).setDeletionProtection(true))
                .setUpdateMask(FieldMask.newBuilder().addPaths("deletion_protection")).build());
        StatusRuntimeException protectedDelete = assertThrows(StatusRuntimeException.class,
                () -> admin.deleteTable(DeleteTableRequest.newBuilder().setName(name).build()));
        admin.updateTable(UpdateTableRequest.newBuilder().setTable(Table.newBuilder().setName(name))
                .setUpdateMask(FieldMask.newBuilder().addPaths("deletion_protection")).build());
        admin.deleteTable(DeleteTableRequest.newBuilder().setName(name).build());
        StatusRuntimeException missing = assertThrows(StatusRuntimeException.class,
                () -> admin.getTable(GetTableRequest.newBuilder().setName(name).build()));

        assertEquals(name, created.getName());
        assertEquals(1, created.getColumnFamiliesOrThrow("cf").getGcRule().getMaxNumVersions());
        assertTrue(protect.getDone());
        assertTrue(protect.getResponse().unpack(Table.class).getDeletionProtection());
        assertEquals(Status.Code.FAILED_PRECONDITION, protectedDelete.getStatus().getCode());
        assertEquals(Status.Code.NOT_FOUND, missing.getStatus().getCode());
        assertEquals("table \"" + name + "\" not found", missing.getStatus().getDescription());
    }

    @Test
    void tableAdminListsTablesOfTheInstance() {
        BigtableTableAdminGrpc.BigtableTableAdminBlockingStub admin = BigtableTableAdminGrpc.newBlockingStub(channel)
                .withDeadlineAfter(30, TimeUnit.SECONDS);
        String instance = "projects/bigtable-it/instances/list";
        for (String id : new String[] {"b", "a"}) {
            admin.createTable(CreateTableRequest.newBuilder().setParent(instance).setTableId(id)
                    .setTable(Table.getDefaultInstance()).build());
        }

        ListTablesResponse response = admin.listTables(ListTablesRequest.newBuilder().setParent(instance).build());

        assertEquals(List.of(instance + "/tables/a", instance + "/tables/b"),
                response.getTablesList().stream().map(Table::getName).toList());
    }

    private String createTable(String tableId) {
        return BigtableTableAdminGrpc.newBlockingStub(channel).withDeadlineAfter(30, TimeUnit.SECONDS)
                .createTable(CreateTableRequest.newBuilder()
                        .setParent(INSTANCE).setTableId(tableId)
                        .setTable(Table.newBuilder().putColumnFamilies("cf", ColumnFamily.getDefaultInstance()))
                        .build()).getName();
    }

    private static Mutation set(ByteString value) {
        return Mutation.newBuilder().setSetCell(Mutation.SetCell.newBuilder().setFamilyName("cf")
                .setColumnQualifier(ByteString.copyFromUtf8("q")).setTimestampMicros(1000).setValue(value)).build();
    }

    private static <T> List<T> readAll(Iterator<T> responses) {
        List<T> all = new ArrayList<>();
        responses.forEachRemaining(all::add);
        return all;
    }
}
