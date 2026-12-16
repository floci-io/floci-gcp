package io.floci.gcp.services.bigtable;

import com.google.bigtable.admin.v2.BigtableTableAdminGrpc;
import com.google.bigtable.admin.v2.ListTablesRequest;
import com.google.bigtable.v2.BigtableGrpc;
import com.google.bigtable.v2.PingAndWarmRequest;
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
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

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
    void tableAdminServiceIsBound() {
        BigtableTableAdminGrpc.BigtableTableAdminBlockingStub admin = BigtableTableAdminGrpc.newBlockingStub(channel)
                .withDeadlineAfter(30, TimeUnit.SECONDS);
        StatusRuntimeException e = assertThrows(StatusRuntimeException.class,
                () -> admin.listTables(ListTablesRequest.newBuilder().setParent(INSTANCE).build()));

        assertEquals(Status.Code.UNIMPLEMENTED, e.getStatus().getCode());
        assertEquals("Method google.bigtable.admin.v2.BigtableTableAdmin/ListTables is unimplemented",
                e.getStatus().getDescription());
    }
}
