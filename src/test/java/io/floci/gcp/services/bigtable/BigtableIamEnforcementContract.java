package io.floci.gcp.services.bigtable;

import com.google.bigtable.admin.v2.AuthorizedView;
import com.google.bigtable.admin.v2.BigtableTableAdminGrpc;
import com.google.bigtable.admin.v2.ColumnFamily;
import com.google.bigtable.admin.v2.CreateAuthorizedViewRequest;
import com.google.bigtable.admin.v2.CreateBackupRequest;
import com.google.bigtable.admin.v2.CreateTableRequest;
import com.google.bigtable.admin.v2.DeleteAuthorizedViewRequest;
import com.google.bigtable.admin.v2.DeleteTableRequest;
import com.google.bigtable.admin.v2.GetAuthorizedViewRequest;
import com.google.bigtable.admin.v2.GetTableRequest;
import com.google.bigtable.admin.v2.ListAuthorizedViewsRequest;
import com.google.bigtable.admin.v2.ListTablesRequest;
import com.google.bigtable.admin.v2.Table;
import com.google.bigtable.v2.BigtableGrpc;
import com.google.bigtable.v2.CheckAndMutateRowRequest;
import com.google.bigtable.v2.MutateRowRequest;
import com.google.bigtable.v2.Mutation;
import com.google.bigtable.v2.PingAndWarmRequest;
import com.google.bigtable.v2.ReadChangeStreamRequest;
import com.google.bigtable.v2.ReadModifyWriteRowRequest;
import com.google.bigtable.v2.ReadModifyWriteRule;
import com.google.bigtable.v2.ReadRowsRequest;
import com.google.bigtable.v2.ReadRowsResponse;
import com.google.bigtable.v2.RowSet;
import com.google.bigtable.v2.SampleRowKeysRequest;
import com.google.iam.v1.Binding;
import com.google.iam.v1.GetIamPolicyRequest;
import com.google.iam.v1.IAMPolicyGrpc;
import com.google.iam.v1.Policy;
import com.google.iam.v1.SetIamPolicyRequest;
import com.google.iam.v1.TestIamPermissionsRequest;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import io.floci.gcp.services.credentials.CredentialTokenService;
import io.floci.gcp.services.iam.IamRoleService;
import io.floci.gcp.services.iam.IamService;
import io.floci.gcp.services.iam.model.StoredPolicy;
import io.grpc.Channel;
import io.grpc.ClientInterceptors;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.MetadataUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Bigtable table admin and data RPCs, called over gRPC with an emulator-issued service-account credential, with
 * IAM enforcement on and off. Setup and side-effect checks go to the services directly, without a credential.
 */
abstract class BigtableIamEnforcementContract {
    @Inject
    BigtableTableService tables;
    @Inject
    BigtableDataService data;
    @Inject
    BigtableAuthorizedViewService views;
    @Inject
    IamService policies;
    @Inject
    IamRoleService roles;
    @Inject
    CredentialTokenService tokens;
    @TestHTTPResource
    URI endpoint;

    String project;
    String instance;
    String member;
    ManagedChannel channel;
    BigtableGrpc.BigtableBlockingStub caller;
    BigtableTableAdminGrpc.BigtableTableAdminBlockingStub callerAdmin;
    Channel callerChannel;

    abstract boolean enforced();

    @BeforeEach
    void setup() {
        project = "projects/bt-iam-" + UUID.randomUUID().toString().substring(0, 8);
        instance = project + "/instances/i";
        String email = "caller@" + project.substring("projects/".length()) + ".iam.gserviceaccount.com";
        member = "serviceAccount:" + email;
        String credential = "Bearer " + tokens.mintImpersonatedToken(email, Instant.now().plusSeconds(300))
                .getTokenValue();
        channel = ManagedChannelBuilder.forAddress(endpoint.getHost(), endpoint.getPort()).usePlaintext().build();
        Metadata headers = new Metadata();
        headers.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), credential);
        callerChannel = ClientInterceptors.intercept(channel, MetadataUtils.newAttachHeadersInterceptor(headers));
        caller = BigtableGrpc.newBlockingStub(callerChannel).withDeadlineAfter(5, TimeUnit.SECONDS);
        callerAdmin = BigtableTableAdminGrpc.newBlockingStub(callerChannel).withDeadlineAfter(5, TimeUnit.SECONDS);
    }

    @AfterEach
    void closeChannel() throws InterruptedException {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }

    @Test
    void tableReaderReadsButCannotWriteOrReadASiblingTable() {
        String readable = createTable("readable");
        String sibling = createTable("sibling");
        data.mutateRow(setCell(readable, "r1"));
        grant(readable, "roles/bigtable.reader", null);

        assertEquals(List.of("r1"), readKeys(caller, readable));
        expectDenied(() -> caller.mutateRow(setCell(readable, "r2")));
        expectDenied(() -> readKeys(caller, sibling));
        assertEquals(enforced() ? List.of("r1") : List.of("r1", "r2"), readKeys(unauthenticatedReader(), readable));

        expectDenied(() -> callerAdmin.deleteTable(DeleteTableRequest.newBuilder().setName(readable).build()));
        assertEquals(enforced(), tables.findTable(readable) != null);
    }

    @Test
    void projectConditionScopesTableAccess() {
        String allowed = createTable("allowed");
        String excluded = createTable("excluded");
        grant(project, "roles/bigtable.user", "resource.name == '" + allowed + "'");

        caller.mutateRow(setCell(allowed, "r1"));
        assertEquals(List.of("r1"), readKeys(caller, allowed));
        expectDenied(() -> caller.mutateRow(setCell(excluded, "r1")));
        expectDenied(() -> callerAdmin.listTables(ListTablesRequest.newBuilder().setParent(instance).build()));
    }

    @Test
    void projectBindingsAreInheritedAndStayInTheirProject() {
        String table = createTable("t");
        grant(project, "roles/bigtable.admin", null);

        callerAdmin.getTable(GetTableRequest.newBuilder().setName(table).build());
        assertTrue(callerAdmin.listTables(ListTablesRequest.newBuilder().setParent(instance).build())
                .getTablesList().stream().anyMatch(t -> t.getName().equals(table)));
        caller.pingAndWarm(PingAndWarmRequest.newBuilder().setName(instance).build());
        callerAdmin.createTable(CreateTableRequest.newBuilder().setParent(instance).setTableId("created")
                .setTable(Table.newBuilder().putColumnFamilies("cf", ColumnFamily.getDefaultInstance())).build());

        String otherInstance = "projects/bt-iam-other-" + UUID.randomUUID().toString().substring(0, 8)
                + "/instances/i";
        String otherTable = createTable(otherInstance, "t");
        expectDenied(() -> callerAdmin.getTable(GetTableRequest.newBuilder().setName(otherTable).build()));
        expectDenied(() -> caller.pingAndWarm(PingAndWarmRequest.newBuilder().setName(otherInstance).build()));
    }

    @Test
    void conditionalAndReadModifyWritesNeedReadAndMutatePermissions() {
        String table = createTable("t");
        grant(table, "roles/bigtable.reader", null);
        CheckAndMutateRowRequest checkAndMutate = CheckAndMutateRowRequest.newBuilder().setTableName(table)
                .setRowKey(ByteString.copyFromUtf8("r1")).addFalseMutations(setCell(table, "r1").getMutations(0))
                .build();
        ReadModifyWriteRowRequest increment = ReadModifyWriteRowRequest.newBuilder().setTableName(table)
                .setRowKey(ByteString.copyFromUtf8("n")).addRules(ReadModifyWriteRule.newBuilder()
                        .setFamilyName("cf").setColumnQualifier(ByteString.copyFromUtf8("q")).setIncrementAmount(1))
                .build();

        expectDenied(() -> caller.checkAndMutateRow(checkAndMutate));
        expectDenied(() -> caller.readModifyWriteRow(increment));
        if (enforced()) {
            assertEquals(List.of(), readKeys(unauthenticatedReader(), table));
        }

        grant(table, "roles/bigtable.user", null);
        caller.checkAndMutateRow(checkAndMutate);
        caller.readModifyWriteRow(increment);
    }

    @Test
    void policyMethodsNeedTheirPermissionsAndTestIamPermissionsFilters() {
        String table = createTable("t");
        grant(table, "roles/bigtable.editor", null);
        List<String> requested = List.of("bigtable.tables.readRows", "bigtable.tables.setIamPolicy",
                "bigtable.tables.getIamPolicy");

        Policy current = callerAdmin.getIamPolicy(GetIamPolicyRequest.newBuilder().setResource(table).build());
        assertEquals(1, current.getBindingsCount());
        expectDenied(() -> callerAdmin.setIamPolicy(SetIamPolicyRequest.newBuilder().setResource(table)
                .setPolicy(current.toBuilder().addBindings(Binding.newBuilder().setRole("roles/bigtable.admin")
                        .addMembers(member))).build()));
        assertEquals(enforced()
                        ? List.of("bigtable.tables.readRows", "bigtable.tables.getIamPolicy") : requested,
                callerAdmin.testIamPermissions(TestIamPermissionsRequest.newBuilder().setResource(table)
                        .addAllPermissions(requested).build()).getPermissionsList());
        assertEquals(enforced() ? 1 : 2, policies.getPolicy(table).getBindings().size());
    }

    @Test
    void tablePoliciesAreNotReachableThroughTheSharedIamMixin() {
        String table = createTable("t");
        grant(project, "roles/bigtable.admin", null);

        if (enforced()) {
            StatusRuntimeException error = assertThrows(StatusRuntimeException.class,
                    () -> IAMPolicyGrpc.newBlockingStub(callerChannel).withDeadlineAfter(5, TimeUnit.SECONDS)
                            .getIamPolicy(GetIamPolicyRequest.newBuilder().setResource(table).build()));
            assertEquals(Status.Code.FAILED_PRECONDITION, error.getStatus().getCode());
        }
    }

    @Test
    void rpcsFlociDoesNotImplementAreUnimplementedForEveryCaller() {
        Channel anonymous = channel;
        for (Channel caller : List.of(callerChannel, anonymous)) {
            StatusRuntimeException backup = assertThrows(StatusRuntimeException.class,
                    () -> BigtableTableAdminGrpc.newBlockingStub(caller).withDeadlineAfter(5, TimeUnit.SECONDS)
                            .createBackup(CreateBackupRequest.newBuilder().setParent(instance + "/clusters/c")
                                    .setBackupId("b").build()));
            assertEquals(Status.Code.UNIMPLEMENTED, backup.getStatus().getCode());
            StatusRuntimeException changes = assertThrows(StatusRuntimeException.class,
                    () -> BigtableGrpc.newBlockingStub(caller).withDeadlineAfter(5, TimeUnit.SECONDS)
                            .readChangeStream(ReadChangeStreamRequest.newBuilder()
                                    .setTableName(instance + "/tables/t").build()).hasNext());
            assertEquals(Status.Code.UNIMPLEMENTED, changes.getStatus().getCode());
            String materializedView = instance + "/materializedViews/m";
            StatusRuntimeException read = assertThrows(StatusRuntimeException.class,
                    () -> BigtableGrpc.newBlockingStub(caller).withDeadlineAfter(5, TimeUnit.SECONDS)
                            .readRows(ReadRowsRequest.newBuilder().setMaterializedViewName(materializedView).build())
                            .hasNext());
            assertEquals(Status.Code.UNIMPLEMENTED, read.getStatus().getCode());
            StatusRuntimeException sample = assertThrows(StatusRuntimeException.class,
                    () -> BigtableGrpc.newBlockingStub(caller).withDeadlineAfter(5, TimeUnit.SECONDS)
                            .sampleRowKeys(SampleRowKeysRequest.newBuilder()
                                    .setMaterializedViewName(materializedView).build()).hasNext());
            assertEquals(Status.Code.UNIMPLEMENTED, sample.getStatus().getCode());
        }
        StatusRuntimeException backupPolicy = assertThrows(StatusRuntimeException.class,
                () -> callerAdmin.getIamPolicy(GetIamPolicyRequest.newBuilder()
                        .setResource(instance + "/clusters/c/backups/b").build()));
        assertEquals(Status.Code.UNIMPLEMENTED, backupPolicy.getStatus().getCode());
    }

    @Test
    void malformedDataRequestsAreInvalidForEveryCaller() {
        Channel anonymous = channel;
        for (Channel caller : List.of(callerChannel, anonymous)) {
            StatusRuntimeException noTable = assertThrows(StatusRuntimeException.class,
                    () -> BigtableGrpc.newBlockingStub(caller).withDeadlineAfter(5, TimeUnit.SECONDS)
                            .readRows(ReadRowsRequest.getDefaultInstance()).hasNext());
            assertEquals(Status.Code.INVALID_ARGUMENT, noTable.getStatus().getCode());
            StatusRuntimeException malformed = assertThrows(StatusRuntimeException.class,
                    () -> BigtableGrpc.newBlockingStub(caller).withDeadlineAfter(5, TimeUnit.SECONDS)
                            .mutateRow(MutateRowRequest.newBuilder().setTableName(instance + "/t")
                                    .setRowKey(ByteString.copyFromUtf8("r")).addMutations(Mutation.newBuilder()
                                            .setDeleteFromRow(Mutation.DeleteFromRow.getDefaultInstance()))
                                    .build()));
            assertEquals(Status.Code.INVALID_ARGUMENT, malformed.getStatus().getCode());
        }
    }

    @Test
    void viewGrantAllowsDataThroughThatViewOnly() {
        String table = createTable("t");
        String view = createView(table, "v", "r");
        String sibling = createView(table, "other", "r");
        data.mutateRow(setCell(table, "r1"));
        grant(view, "roles/bigtable.user", null);

        assertEquals(List.of("r1"), readViewKeys(caller, view));
        caller.mutateRow(viewSetCell(view, "r2"));
        expectDenied(() -> readKeys(caller, table));
        expectDenied(() -> readViewKeys(caller, sibling));
        expectDenied(() -> callerAdmin.deleteAuthorizedView(DeleteAuthorizedViewRequest.newBuilder()
                .setName(view).build()));
        assertEquals(List.of("r1", "r2"), readKeys(unauthenticatedReader(), table));
    }

    @Test
    void tableGrantsAreInheritedByItsViews() {
        String table = createTable("t");
        String view = createView(table, "v", "r");
        data.mutateRow(setCell(table, "r1"));
        grant(table, "roles/bigtable.reader", null);

        assertEquals(List.of("r1"), readViewKeys(caller, view));
        assertEquals(view, callerAdmin.getAuthorizedView(GetAuthorizedViewRequest.newBuilder().setName(view)
                .build()).getName());
        expectDenied(() -> caller.mutateRow(viewSetCell(view, "r2")));
        expectDenied(() -> callerAdmin.createAuthorizedView(CreateAuthorizedViewRequest.newBuilder()
                .setParent(table).setAuthorizedViewId("new").setAuthorizedView(AuthorizedView.newBuilder()
                        .setSubsetView(AuthorizedView.SubsetView.getDefaultInstance())).build()));
        assertEquals(enforced() ? 1 : 2, views.listAuthorizedViews(ListAuthorizedViewsRequest.newBuilder()
                .setParent(table).build()).getAuthorizedViewsCount());
    }

    @Test
    void creatingAViewNeedsTheTablesDataPermissionsToo() {
        String table = createTable("t");
        roles.create(project, "viewCreator", Map.of("title", "View creator",
                "includedPermissions", List.of("bigtable.authorizedViews.create")));
        roles.create(project, "viewCreatorWithData", Map.of("title", "View creator with data",
                "includedPermissions", List.of("bigtable.authorizedViews.create", "bigtable.tables.readRows",
                        "bigtable.tables.mutateRows")));
        CreateAuthorizedViewRequest.Builder create = CreateAuthorizedViewRequest.newBuilder().setParent(table)
                .setAuthorizedView(AuthorizedView.newBuilder()
                        .setSubsetView(AuthorizedView.SubsetView.getDefaultInstance()));

        grant(table, project + "/roles/viewCreator", null);
        expectDenied(() -> callerAdmin.createAuthorizedView(create.setAuthorizedViewId("first").build()));
        grant(table, project + "/roles/viewCreatorWithData", null);
        callerAdmin.createAuthorizedView(create.setAuthorizedViewId("second").build());

        assertEquals(enforced() ? 1 : 2, views.listAuthorizedViews(ListAuthorizedViewsRequest.newBuilder()
                .setParent(table).build()).getAuthorizedViewsCount());
    }

    @Test
    void viewPolicyMethodsNeedTheViewPermissions() {
        String table = createTable("t");
        String view = createView(table, "v", "r");
        grant(view, "roles/bigtable.viewer", null);
        List<String> requested = List.of("bigtable.authorizedViews.get", "bigtable.authorizedViews.readRows",
                "bigtable.authorizedViews.setIamPolicy");

        Policy current = callerAdmin.getIamPolicy(GetIamPolicyRequest.newBuilder().setResource(view).build());
        assertEquals(1, current.getBindingsCount());
        expectDenied(() -> callerAdmin.setIamPolicy(SetIamPolicyRequest.newBuilder().setResource(view)
                .setPolicy(current.toBuilder().addBindings(Binding.newBuilder().setRole("roles/bigtable.admin")
                        .addMembers(member))).build()));
        assertEquals(enforced() ? List.of("bigtable.authorizedViews.get") : requested,
                callerAdmin.testIamPermissions(TestIamPermissionsRequest.newBuilder().setResource(view)
                        .addAllPermissions(requested).build()).getPermissionsList());
        expectDenied(() -> callerAdmin.getIamPolicy(GetIamPolicyRequest.newBuilder().setResource(table).build()));
    }

    @Test
    void domainScopedProjectsAreCheckedLikeOthers() {
        String domainProject = "projects/example.com:bt-iam-" + UUID.randomUUID().toString().substring(0, 8);
        String domainInstance = domainProject + "/instances/i";
        String readable = createTable(domainInstance, "readable");
        String sibling = createTable(domainInstance, "sibling");
        String view = createView(sibling, "v", "r");
        data.mutateRow(setCell(readable, "r1"));
        data.mutateRow(setCell(sibling, "r1"));
        grant(readable, "roles/bigtable.reader", null);
        grant(view, "roles/bigtable.reader", null);
        grant(domainProject, "roles/bigtable.viewer", null);

        assertEquals(List.of("r1"), readKeys(caller, readable));
        expectDenied(() -> caller.mutateRow(setCell(readable, "r2")));
        expectDenied(() -> readKeys(caller, sibling));
        assertEquals(List.of("r1"), readViewKeys(caller, view));
        expectDenied(() -> caller.mutateRow(viewSetCell(view, "r2")));
        assertEquals(2, callerAdmin.listTables(ListTablesRequest.newBuilder().setParent(domainInstance).build())
                .getTablesCount());
        expectDenied(() -> caller.pingAndWarm(PingAndWarmRequest.newBuilder().setName(domainInstance).build()));
    }

    private void expectDenied(Executable call) {
        if (enforced()) {
            StatusRuntimeException error = assertThrows(StatusRuntimeException.class, call);
            assertEquals(Status.Code.PERMISSION_DENIED, error.getStatus().getCode(), error.getMessage());
        } else {
            try {
                call.execute();
            } catch (Throwable t) {
                throw new AssertionError("expected success with enforcement off", t);
            }
        }
    }

    private String createTable(String id) {
        return createTable(instance, id);
    }

    private String createTable(String instanceName, String id) {
        return tables.createTable(CreateTableRequest.newBuilder().setParent(instanceName).setTableId(id)
                .setTable(Table.newBuilder().putColumnFamilies("cf", ColumnFamily.getDefaultInstance())).build())
                .getName();
    }

    private String createView(String table, String id, String rowPrefix) {
        try {
            return views.createAuthorizedView(CreateAuthorizedViewRequest.newBuilder().setParent(table)
                    .setAuthorizedViewId(id).setAuthorizedView(AuthorizedView.newBuilder()
                            .setSubsetView(AuthorizedView.SubsetView.newBuilder()
                                    .addRowPrefixes(ByteString.copyFromUtf8(rowPrefix))
                                    .putFamilySubsets("cf", AuthorizedView.FamilySubsets.newBuilder()
                                            .addQualifierPrefixes(ByteString.EMPTY).build())))
                    .build()).getResponse().unpack(AuthorizedView.class).getName();
        } catch (InvalidProtocolBufferException e) {
            throw new AssertionError(e);
        }
    }

    private static MutateRowRequest viewSetCell(String view, String key) {
        return setCell("", key).toBuilder().clearTableName().setAuthorizedViewName(view).build();
    }

    private static List<String> readViewKeys(BigtableGrpc.BigtableBlockingStub stub, String view) {
        List<String> keys = new ArrayList<>();
        stub.readRows(ReadRowsRequest.newBuilder().setAuthorizedViewName(view).build())
                .forEachRemaining(response -> response.getChunksList().stream()
                        .filter(chunk -> !chunk.getRowKey().isEmpty())
                        .forEach(chunk -> keys.add(chunk.getRowKey().toStringUtf8())));
        return keys;
    }

    private static MutateRowRequest setCell(String table, String key) {
        return MutateRowRequest.newBuilder().setTableName(table).setRowKey(ByteString.copyFromUtf8(key))
                .addMutations(Mutation.newBuilder().setSetCell(Mutation.SetCell.newBuilder().setFamilyName("cf")
                        .setColumnQualifier(ByteString.copyFromUtf8("q")).setTimestampMicros(1000)
                        .setValue(ByteString.copyFromUtf8("v"))))
                .build();
    }

    private BigtableGrpc.BigtableBlockingStub unauthenticatedReader() {
        return BigtableGrpc.newBlockingStub(channel).withDeadlineAfter(5, TimeUnit.SECONDS);
    }

    private static List<String> readKeys(BigtableGrpc.BigtableBlockingStub stub, String table) {
        List<String> keys = new ArrayList<>();
        Iterator<ReadRowsResponse> responses = stub.readRows(ReadRowsRequest.newBuilder().setTableName(table)
                .setRows(RowSet.getDefaultInstance()).build());
        responses.forEachRemaining(response -> response.getChunksList().stream()
                .filter(chunk -> !chunk.getRowKey().isEmpty())
                .forEach(chunk -> keys.add(chunk.getRowKey().toStringUtf8())));
        return keys;
    }

    private void grant(String resource, String role, String expression) {
        StoredPolicy policy = new StoredPolicy();
        if (expression == null) {
            policy.setBindings(List.of(Map.of("role", role, "members", List.of(member))));
        } else {
            policy.setVersion(3);
            policy.setBindings(List.of(Map.of("role", role, "members", List.of(member),
                    "condition", Map.of("title", "scope", "expression", expression))));
        }
        policies.setPolicy(resource, policy);
    }
}
