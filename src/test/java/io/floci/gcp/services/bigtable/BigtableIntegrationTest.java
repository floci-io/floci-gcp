package io.floci.gcp.services.bigtable;

import com.google.bigtable.admin.v2.BigtableTableAdminGrpc;
import com.google.bigtable.admin.v2.ColumnFamily;
import com.google.bigtable.admin.v2.CreateTableRequest;
import com.google.bigtable.admin.v2.DeleteTableRequest;
import com.google.bigtable.admin.v2.GcRule;
import com.google.bigtable.admin.v2.GetTableRequest;
import com.google.bigtable.admin.v2.ListTablesRequest;
import com.google.bigtable.admin.v2.ListTablesResponse;
import com.google.bigtable.admin.v2.Table;
import com.google.bigtable.admin.v2.UpdateTableRequest;
import com.google.bigtable.v2.BigtableGrpc;
import com.google.bigtable.v2.PingAndWarmRequest;
import com.google.longrunning.Operation;
import com.google.protobuf.FieldMask;
import com.google.protobuf.InvalidProtocolBufferException;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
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
    void dataServiceIsBound() {
        BigtableGrpc.BigtableBlockingStub data = BigtableGrpc.newBlockingStub(channel)
                .withDeadlineAfter(30, TimeUnit.SECONDS);
        StatusRuntimeException e = assertThrows(StatusRuntimeException.class,
                () -> data.pingAndWarm(PingAndWarmRequest.newBuilder().setName(INSTANCE).build()));

        assertEquals(Status.Code.UNIMPLEMENTED, e.getStatus().getCode());
        assertEquals("Method google.bigtable.v2.Bigtable/PingAndWarm is unimplemented", e.getStatus().getDescription());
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
}
