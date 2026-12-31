package io.floci.gcp.services.bigtable;

import com.google.bigtable.admin.v2.AuthorizedView;
import com.google.bigtable.admin.v2.BigtableTableAdminGrpc;
import com.google.bigtable.admin.v2.CheckConsistencyRequest;
import com.google.bigtable.admin.v2.CheckConsistencyResponse;
import com.google.bigtable.admin.v2.CreateAuthorizedViewRequest;
import com.google.bigtable.admin.v2.CreateTableRequest;
import com.google.bigtable.admin.v2.DeleteAuthorizedViewRequest;
import com.google.bigtable.admin.v2.DeleteTableRequest;
import com.google.bigtable.admin.v2.DropRowRangeRequest;
import com.google.bigtable.admin.v2.GenerateConsistencyTokenRequest;
import com.google.bigtable.admin.v2.GenerateConsistencyTokenResponse;
import com.google.bigtable.admin.v2.GetAuthorizedViewRequest;
import com.google.bigtable.admin.v2.GetTableRequest;
import com.google.bigtable.admin.v2.ListAuthorizedViewsRequest;
import com.google.bigtable.admin.v2.ListAuthorizedViewsResponse;
import com.google.bigtable.admin.v2.ListTablesRequest;
import com.google.bigtable.admin.v2.ListTablesResponse;
import com.google.bigtable.admin.v2.ModifyColumnFamiliesRequest;
import com.google.bigtable.admin.v2.Table;
import com.google.bigtable.admin.v2.UpdateAuthorizedViewRequest;
import com.google.bigtable.admin.v2.UpdateTableRequest;
import com.google.iam.v1.GetIamPolicyRequest;
import com.google.iam.v1.Policy;
import com.google.iam.v1.SetIamPolicyRequest;
import com.google.iam.v1.TestIamPermissionsRequest;
import com.google.iam.v1.TestIamPermissionsResponse;
import com.google.longrunning.Operation;
import com.google.protobuf.Empty;
import io.floci.gcp.core.common.GcpGrpcController;
import io.grpc.stub.StreamObserver;

/**
 * {@code google.bigtable.admin.v2.BigtableTableAdmin}. Methods not overridden answer UNIMPLEMENTED. Every method runs
 * on a worker thread: it takes table locks, and may rewrite or drop every row of a table.
 */
public class BigtableTableAdminController extends BigtableTableAdminGrpc.BigtableTableAdminImplBase {

    private final BigtableTableService tables;
    private final BigtableAuthorizedViewService views;

    BigtableTableAdminController(BigtableTableService tables, BigtableAuthorizedViewService views) {
        this.tables = tables;
        this.views = views;
    }

    @Override
    public void createTable(CreateTableRequest request, StreamObserver<Table> responseObserver) {
        GcpGrpcController.respondBlocking(responseObserver, () -> tables.createTable(request));
    }

    @Override
    public void getTable(GetTableRequest request, StreamObserver<Table> responseObserver) {
        GcpGrpcController.respondBlocking(responseObserver, () -> tables.getTable(request));
    }

    @Override
    public void listTables(ListTablesRequest request, StreamObserver<ListTablesResponse> responseObserver) {
        GcpGrpcController.respondBlocking(responseObserver, () -> tables.listTables(request));
    }

    @Override
    public void updateTable(UpdateTableRequest request, StreamObserver<Operation> responseObserver) {
        GcpGrpcController.respondBlocking(responseObserver, () -> tables.updateTable(request));
    }

    @Override
    public void deleteTable(DeleteTableRequest request, StreamObserver<Empty> responseObserver) {
        GcpGrpcController.respondBlocking(responseObserver, () -> {
            tables.deleteTable(request);
            return Empty.getDefaultInstance();
        });
    }

    @Override
    public void modifyColumnFamilies(ModifyColumnFamiliesRequest request, StreamObserver<Table> responseObserver) {
        GcpGrpcController.respondBlocking(responseObserver, () -> tables.modifyColumnFamilies(request));
    }

    @Override
    public void dropRowRange(DropRowRangeRequest request, StreamObserver<Empty> responseObserver) {
        GcpGrpcController.respondBlocking(responseObserver, () -> {
            tables.dropRowRange(request);
            return Empty.getDefaultInstance();
        });
    }

    @Override
    public void createAuthorizedView(CreateAuthorizedViewRequest request, StreamObserver<Operation> responseObserver) {
        GcpGrpcController.respondBlocking(responseObserver, () -> views.createAuthorizedView(request));
    }

    @Override
    public void getAuthorizedView(GetAuthorizedViewRequest request, StreamObserver<AuthorizedView> responseObserver) {
        GcpGrpcController.respondBlocking(responseObserver, () -> views.getAuthorizedView(request));
    }

    @Override
    public void listAuthorizedViews(ListAuthorizedViewsRequest request,
            StreamObserver<ListAuthorizedViewsResponse> responseObserver) {
        GcpGrpcController.respondBlocking(responseObserver, () -> views.listAuthorizedViews(request));
    }

    @Override
    public void updateAuthorizedView(UpdateAuthorizedViewRequest request, StreamObserver<Operation> responseObserver) {
        GcpGrpcController.respondBlocking(responseObserver, () -> views.updateAuthorizedView(request));
    }

    @Override
    public void deleteAuthorizedView(DeleteAuthorizedViewRequest request, StreamObserver<Empty> responseObserver) {
        GcpGrpcController.respondBlocking(responseObserver, () -> {
            views.deleteAuthorizedView(request);
            return Empty.getDefaultInstance();
        });
    }

    @Override
    public void getIamPolicy(GetIamPolicyRequest request, StreamObserver<Policy> responseObserver) {
        GcpGrpcController.respondBlocking(responseObserver, () -> tables.getIamPolicy(request));
    }

    @Override
    public void setIamPolicy(SetIamPolicyRequest request, StreamObserver<Policy> responseObserver) {
        GcpGrpcController.respondBlocking(responseObserver, () -> tables.setIamPolicy(request));
    }

    @Override
    public void testIamPermissions(TestIamPermissionsRequest request,
            StreamObserver<TestIamPermissionsResponse> responseObserver) {
        GcpGrpcController.respondBlocking(responseObserver, () -> tables.testIamPermissions(request));
    }

    @Override
    public void generateConsistencyToken(GenerateConsistencyTokenRequest request,
            StreamObserver<GenerateConsistencyTokenResponse> responseObserver) {
        GcpGrpcController.respondBlocking(responseObserver, () -> tables.generateConsistencyToken(request));
    }

    @Override
    public void checkConsistency(CheckConsistencyRequest request,
            StreamObserver<CheckConsistencyResponse> responseObserver) {
        GcpGrpcController.respondBlocking(responseObserver, () -> tables.checkConsistency(request));
    }
}
