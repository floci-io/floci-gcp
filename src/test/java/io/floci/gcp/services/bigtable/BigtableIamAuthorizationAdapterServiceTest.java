package io.floci.gcp.services.bigtable;

import com.google.bigtable.admin.v2.AuthorizedView;
import com.google.bigtable.admin.v2.CreateAuthorizedViewRequest;
import com.google.bigtable.admin.v2.CreateBackupRequest;
import com.google.bigtable.admin.v2.CreateTableRequest;
import com.google.bigtable.admin.v2.Table;
import com.google.bigtable.admin.v2.UpdateAuthorizedViewRequest;
import com.google.bigtable.admin.v2.UpdateTableRequest;
import com.google.bigtable.v2.MutateRowRequest;
import com.google.bigtable.v2.PingAndWarmRequest;
import com.google.bigtable.v2.ReadChangeStreamRequest;
import com.google.bigtable.v2.ReadRowsRequest;
import com.google.bigtable.v2.SampleRowKeysRequest;
import com.google.iam.v1.Binding;
import com.google.iam.v1.Policy;
import com.google.iam.v1.SetIamPolicyRequest;
import com.google.iam.v1.TestIamPermissionsRequest;
import io.floci.core.storage.InMemoryStorage;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.iam.IamResource;
import io.floci.gcp.services.iam.IamResourceHierarchy;
import io.floci.gcp.services.iam.IamServices;
import io.floci.gcp.services.iam.authorization.IamOperation;
import io.floci.gcp.services.iam.authorization.IamPermissionCheck;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BigtableIamAuthorizationAdapterServiceTest {
    private static final String PROJECT = "projects/p";
    private static final String INSTANCE = PROJECT + "/instances/i";
    private static final String TABLE = INSTANCE + "/tables/t";
    private static final String VIEW = TABLE + "/authorizedViews/v";
    private final BigtableIamAuthorizationAdapter adapter = new BigtableIamAuthorizationAdapter();

    @Test
    void grpcRequestsMapToTheirTableOrInstance() {
        assertEquals(new IamOperation("CreateTable", INSTANCE), adapter.grpcOperation("CreateTable",
                CreateTableRequest.newBuilder().setParent(INSTANCE).setTableId("t").build()));
        assertEquals(new IamOperation("UpdateTable", TABLE), adapter.grpcOperation("UpdateTable",
                UpdateTableRequest.newBuilder().setTable(Table.newBuilder().setName(TABLE)).build()));
        assertEquals(new IamOperation("ReadRows", TABLE), adapter.grpcOperation("ReadRows",
                ReadRowsRequest.newBuilder().setTableName(TABLE).build()));
        assertEquals(new IamOperation("PingAndWarm", INSTANCE), adapter.grpcOperation("PingAndWarm",
                PingAndWarmRequest.newBuilder().setName(INSTANCE).build()));

        assertEquals(new IamOperation("MutateRow", VIEW), adapter.grpcOperation("MutateRow",
                MutateRowRequest.newBuilder().setAuthorizedViewName(VIEW).build()));
        assertEquals(new IamOperation("CreateAuthorizedView", TABLE), adapter.grpcOperation("CreateAuthorizedView",
                CreateAuthorizedViewRequest.newBuilder().setParent(TABLE).build()));
        assertEquals(new IamOperation("UpdateAuthorizedView", VIEW), adapter.grpcOperation("UpdateAuthorizedView",
                UpdateAuthorizedViewRequest.newBuilder().setAuthorizedView(AuthorizedView.newBuilder()
                        .setName(VIEW)).build()));
        GcpException backup = assertThrows(GcpException.class,
                () -> adapter.grpcOperation("CreateBackup", CreateBackupRequest.getDefaultInstance()));
        assertEquals(Status.Code.UNIMPLEMENTED, backup.getGrpcCode());
        assertEquals("Method google.bigtable.admin.v2.BigtableTableAdmin/CreateBackup is unimplemented",
                backup.getMessage());
        GcpException changes = assertThrows(GcpException.class,
                () -> adapter.grpcOperation("ReadChangeStream", ReadChangeStreamRequest.getDefaultInstance()));
        assertEquals("Method google.bigtable.v2.Bigtable/ReadChangeStream is unimplemented", changes.getMessage());

        assertEquals(Status.Code.UNIMPLEMENTED, assertThrows(GcpException.class, () -> adapter.checks(
                new IamOperation("GetIamPolicy", INSTANCE + "/clusters/c/backups/b"))).getGrpcCode());
        assertEquals(Status.Code.INVALID_ARGUMENT, assertThrows(GcpException.class, () -> adapter.checks(
                new IamOperation("SetIamPolicy", INSTANCE + "/tables/"))).getGrpcCode());
        String backupsInstanceTable = PROJECT + "/instances/backups/tables/t";
        assertEquals(List.of(new IamPermissionCheck("bigtable.tables.getIamPolicy",
                        adapter.resource(backupsInstanceTable).orElseThrow())),
                adapter.checks(new IamOperation("GetIamPolicy", backupsInstanceTable)));
    }

    @Test
    void dataRequestsFailAsTheDataServiceDoesBeforeAnyCheck() {
        String materializedView = INSTANCE + "/materializedViews/m";
        GcpException readView = assertThrows(GcpException.class, () -> adapter.grpcOperation("ReadRows",
                ReadRowsRequest.newBuilder().setMaterializedViewName(materializedView).build()));
        assertEquals(Status.Code.UNIMPLEMENTED, readView.getGrpcCode());
        GcpException sampleView = assertThrows(GcpException.class, () -> adapter.grpcOperation("SampleRowKeys",
                SampleRowKeysRequest.newBuilder().setMaterializedViewName(materializedView).build()));
        assertEquals(Status.Code.UNIMPLEMENTED, sampleView.getGrpcCode());
        GcpException noTable = assertThrows(GcpException.class, () -> adapter.grpcOperation("ReadRows",
                ReadRowsRequest.getDefaultInstance()));
        assertEquals(Status.Code.INVALID_ARGUMENT, noTable.getGrpcCode());
        GcpException malformed = assertThrows(GcpException.class, () -> adapter.grpcOperation("MutateRow",
                MutateRowRequest.newBuilder().setTableName("t").build()));
        assertEquals(Status.Code.INVALID_ARGUMENT, malformed.getGrpcCode());
    }

    @Test
    void viewAdminRequestsWithNamesTheRpcRejectsFailAsTheRpcDoes() {
        for (IamOperation operation : List.of(new IamOperation("GetAuthorizedView", TABLE + "/authorizedViews/"),
                new IamOperation("UpdateAuthorizedView", ""),
                new IamOperation("DeleteAuthorizedView", TABLE + "/authorizedViews/v:x"),
                new IamOperation("CreateAuthorizedView", VIEW),
                new IamOperation("ListAuthorizedViews", INSTANCE))) {
            GcpException error = assertThrows(GcpException.class, () -> adapter.checks(operation),
                    operation.toString());
            assertEquals(Status.Code.INVALID_ARGUMENT, error.getGrpcCode(), operation.toString());
        }
    }

    @Test
    void everyImplementedMethodHasItsDocumentedPermissions() {
        Map<String, List<String>> permissions = Map.ofEntries(
                Map.entry("CreateTable", List.of("bigtable.tables.create")),
                Map.entry("ListTables", List.of("bigtable.tables.list")),
                Map.entry("GetTable", List.of("bigtable.tables.get")),
                Map.entry("UpdateTable", List.of("bigtable.tables.update")),
                Map.entry("DeleteTable", List.of("bigtable.tables.delete")),
                Map.entry("ModifyColumnFamilies", List.of("bigtable.tables.update")),
                Map.entry("DropRowRange", List.of("bigtable.tables.mutateRows")),
                Map.entry("GenerateConsistencyToken", List.of("bigtable.tables.generateConsistencyToken")),
                Map.entry("CheckConsistency", List.of("bigtable.tables.checkConsistency")),
                Map.entry("GetIamPolicy", List.of("bigtable.tables.getIamPolicy")),
                Map.entry("SetIamPolicy", List.of("bigtable.tables.setIamPolicy")),
                Map.entry("MutateRow", List.of("bigtable.tables.mutateRows")),
                Map.entry("MutateRows", List.of("bigtable.tables.mutateRows")),
                Map.entry("ReadRows", List.of("bigtable.tables.readRows")),
                Map.entry("SampleRowKeys", List.of("bigtable.tables.sampleRowKeys")),
                Map.entry("CheckAndMutateRow", List.of("bigtable.tables.readRows", "bigtable.tables.mutateRows")),
                Map.entry("ReadModifyWriteRow", List.of("bigtable.tables.readRows", "bigtable.tables.mutateRows")),
                Map.entry("PingAndWarm", List.of("bigtable.instances.ping")),
                Map.entry("CreateAuthorizedView", List.of("bigtable.authorizedViews.create", "bigtable.tables.readRows",
                        "bigtable.tables.mutateRows")),
                Map.entry("ListAuthorizedViews", List.of("bigtable.authorizedViews.list")),
                Map.entry("GetAuthorizedView", List.of("bigtable.authorizedViews.get")),
                Map.entry("UpdateAuthorizedView", List.of("bigtable.authorizedViews.update")),
                Map.entry("DeleteAuthorizedView", List.of("bigtable.authorizedViews.delete")));
        for (Map.Entry<String, List<String>> entry : permissions.entrySet()) {
            String resource = switch (entry.getKey()) {
                case "CreateTable", "ListTables", "PingAndWarm" -> INSTANCE;
                case "GetAuthorizedView", "UpdateAuthorizedView", "DeleteAuthorizedView" -> VIEW;
                default -> TABLE;
            };
            List<IamPermissionCheck> checks = adapter.checks(new IamOperation(entry.getKey(), resource));
            assertEquals(entry.getValue(), checks.stream().map(IamPermissionCheck::permission).toList(),
                    entry.getKey());
            for (IamPermissionCheck check : checks) {
                assertEquals(resource, check.resource().name(), entry.getKey());
            }
        }
        assertEquals(List.of(), adapter.checks(new IamOperation("TestIamPermissions", TABLE)));
        assertEquals(List.of(), adapter.checks(new IamOperation("TestIamPermissions", VIEW)));
        Map<String, List<String>> viewPermissions = Map.of(
                "MutateRow", List.of("bigtable.authorizedViews.mutateRows"),
                "MutateRows", List.of("bigtable.authorizedViews.mutateRows"),
                "ReadRows", List.of("bigtable.authorizedViews.readRows"),
                "SampleRowKeys", List.of("bigtable.authorizedViews.sampleRowKeys"),
                "CheckAndMutateRow", List.of("bigtable.authorizedViews.readRows", "bigtable.authorizedViews.mutateRows"),
                "ReadModifyWriteRow",
                List.of("bigtable.authorizedViews.readRows", "bigtable.authorizedViews.mutateRows"),
                "GetIamPolicy", List.of("bigtable.authorizedViews.getIamPolicy"),
                "SetIamPolicy", List.of("bigtable.authorizedViews.setIamPolicy"));
        viewPermissions.forEach((method, expected) -> assertEquals(expected,
                adapter.checks(new IamOperation(method, VIEW)).stream().map(IamPermissionCheck::permission).toList(),
                method));
        assertThrows(GcpException.class, () -> adapter.checks(new IamOperation("DropRowRange", VIEW)));
        assertThrows(GcpException.class, () -> adapter.checks(new IamOperation("GetIamPolicy", INSTANCE)));
        assertThrows(GcpException.class, () -> adapter.checks(new IamOperation("CreateTable", TABLE)));
        assertThrows(GcpException.class, () -> adapter.checks(new IamOperation("UnknownMethod", TABLE)));

        Set<String> implemented = new HashSet<>(grpcMethods(BigtableController.class));
        implemented.addAll(grpcMethods(BigtableTableAdminController.class));
        implemented.remove("TestIamPermissions");
        assertEquals(permissions.keySet(), implemented);
    }

    @Test
    void tablesHaveTheirOwnPolicyAndInstancesUseTheProjects() {
        IamResource table = adapter.requireResource(TABLE);
        assertEquals("bigtableadmin.googleapis.com/Table", table.type());
        assertEquals(TABLE, table.policyResource());
        assertEquals(PROJECT, table.projectResource());

        IamResource instance = adapter.checks(new IamOperation("ListTables", INSTANCE)).getFirst().resource();
        assertEquals("bigtableadmin.googleapis.com/Instance", instance.type());
        assertEquals(INSTANCE, instance.name());
        assertEquals(PROJECT, instance.policyResource());
    }

    @Test
    void viewsInheritTheirTablesPolicyAndTheProjects() {
        IamResource view = adapter.requireResource(VIEW);
        assertEquals("bigtableadmin.googleapis.com/AuthorizedView", view.type());
        assertEquals(VIEW, view.policyResource());
        assertEquals(List.of(TABLE), view.parentPolicyResources());
        assertEquals(List.of(VIEW, TABLE, PROJECT), new IamResourceHierarchy().policyResourcesFor(view));
    }

    @Test
    void domainScopedProjectNamesKeepTheirProject() {
        String project = "projects/example.com:p";
        String instance = project + "/instances/i";
        String table = instance + "/tables/t";

        IamResource read = adapter.checks(new IamOperation("ReadRows", table)).getFirst().resource();
        assertEquals(table, read.name());
        assertEquals(table, read.policyResource());
        assertEquals(project, read.projectResource());
        IamResource create = adapter.checks(new IamOperation("CreateTable", instance)).getFirst().resource();
        assertEquals(instance, create.name());
        assertEquals(project, create.policyResource());
        assertTrue(adapter.resource(table).isPresent());
        IamResource view = adapter.requireResource(table + "/authorizedViews/v");
        assertEquals(table + "/authorizedViews/v", view.policyResource());
        assertEquals(List.of(table), view.parentPolicyResources());
        assertEquals(project, view.projectResource());
    }

    @Test
    void rolesGrantOnlyPermissionsTheAdapterChecks() {
        Set<String> checked = Set.of("bigtable.authorizedViews.create", "bigtable.authorizedViews.delete",
                "bigtable.authorizedViews.get", "bigtable.authorizedViews.getIamPolicy",
                "bigtable.authorizedViews.list", "bigtable.authorizedViews.mutateRows",
                "bigtable.authorizedViews.readRows", "bigtable.authorizedViews.sampleRowKeys",
                "bigtable.authorizedViews.setIamPolicy", "bigtable.authorizedViews.update",
                "bigtable.instances.get", "bigtable.instances.list", "bigtable.instances.ping",
                "bigtable.tables.checkConsistency", "bigtable.tables.create", "bigtable.tables.delete",
                "bigtable.tables.generateConsistencyToken", "bigtable.tables.get", "bigtable.tables.getIamPolicy",
                "bigtable.tables.list", "bigtable.tables.mutateRows", "bigtable.tables.readRows",
                "bigtable.tables.sampleRowKeys", "bigtable.tables.setIamPolicy", "bigtable.tables.undelete",
                "bigtable.tables.update");
        adapter.roles().forEach((role, granted) -> assertTrue(checked.containsAll(granted), role));
        adapter.basicRoles().forEach((role, granted) -> assertTrue(checked.containsAll(granted), role));
        assertTrue(adapter.basicRoles().get("roles/viewer").contains("bigtable.tables.readRows"));
        assertTrue(!adapter.roles().get("roles/bigtable.viewer").contains("bigtable.tables.readRows"));
    }

    @Test
    void publicPrincipalsCannotBeGranted() {
        BigtableTableService tables = new BigtableTableService(new InMemoryStorage<>(),
                new BigtableRowStore(new InMemoryStorage<>()), new BigtableLocks(), IamServices.inMemory());
        tables.createTable(CreateTableRequest.newBuilder().setParent(INSTANCE).setTableId("t")
                .setTable(Table.getDefaultInstance()).build());
        for (String member : List.of("allUsers", "allAuthenticatedUsers")) {
            GcpException error = assertThrows(GcpException.class, () -> tables.setIamPolicy(
                    SetIamPolicyRequest.newBuilder().setResource(TABLE).setPolicy(Policy.newBuilder().addBindings(
                            Binding.newBuilder().setRole("roles/bigtable.reader").addMembers(member))).build()));
            assertEquals(Status.Code.INVALID_ARGUMENT, error.getGrpcCode(), member);
            assertEquals("Member " + member + " is invalid due to membership type restrictions on the resource.",
                    error.getMessage());
        }
    }

    @Test
    void testIamPermissionsChecksThePermissionsButNotTheResource() {
        BigtableTableService tables = new BigtableTableService(new InMemoryStorage<>(),
                new BigtableRowStore(new InMemoryStorage<>()), new BigtableLocks(), IamServices.inMemory());

        assertEquals(List.of("bigtable.tables.readRows"), tables.testIamPermissions(TestIamPermissionsRequest
                .newBuilder().setResource(TABLE).addPermissions("bigtable.tables.readRows").build())
                .getPermissionsList());
        assertEquals("Permission bigtable.instances.get is not valid for this resource.", invalid(() ->
                tables.testIamPermissions(TestIamPermissionsRequest.newBuilder().setResource(TABLE)
                        .addPermissions("bigtable.instances.get").build())));
        assertEquals("Permission bigtable.tables.get is not valid for this resource.", invalid(() ->
                tables.testIamPermissions(TestIamPermissionsRequest.newBuilder().setResource(VIEW)
                        .addPermissions("bigtable.tables.get").build())));
        assertEquals("The permission bigtable.* is invalid.", invalid(() -> tables.testIamPermissions(
                TestIamPermissionsRequest.newBuilder().setResource(TABLE).addPermissions("bigtable.*").build())));
        for (String permission : List.of("bigtable.tables.create", "bigtable.tables.list", "bigtable.tables.undelete",
                "bigtable.tables.readChangeStream", "bigtable.tables.bogus")) {
            assertEquals("Permission " + permission + " is not valid for this resource.", invalid(() ->
                    tables.testIamPermissions(TestIamPermissionsRequest.newBuilder().setResource(TABLE)
                            .addPermissions(permission).build())));
        }
        List<String> accepted = List.of("bigtable.tables.checkConsistency", "bigtable.tables.delete",
                "bigtable.tables.generateConsistencyToken", "bigtable.tables.get", "bigtable.tables.getIamPolicy",
                "bigtable.tables.mutateRows", "bigtable.tables.readRows", "bigtable.tables.sampleRowKeys",
                "bigtable.tables.setIamPolicy", "bigtable.tables.update");
        assertEquals(accepted, tables.testIamPermissions(TestIamPermissionsRequest.newBuilder().setResource(TABLE)
                .addAllPermissions(accepted).build()).getPermissionsList());
        List<String> viewPermissions = List.of("bigtable.authorizedViews.delete", "bigtable.authorizedViews.get",
                "bigtable.authorizedViews.getIamPolicy", "bigtable.authorizedViews.mutateRows",
                "bigtable.authorizedViews.readRows", "bigtable.authorizedViews.sampleRowKeys",
                "bigtable.authorizedViews.setIamPolicy", "bigtable.authorizedViews.update");
        assertEquals(viewPermissions, tables.testIamPermissions(TestIamPermissionsRequest.newBuilder()
                .setResource(VIEW).addAllPermissions(viewPermissions).build()).getPermissionsList());
        List<String> onTable = List.of("bigtable.authorizedViews.create", "bigtable.authorizedViews.list",
                "bigtable.authorizedViews.readRows");
        assertEquals(onTable, tables.testIamPermissions(TestIamPermissionsRequest.newBuilder().setResource(TABLE)
                .addAllPermissions(onTable).build()).getPermissionsList());
        for (String permission : List.of("bigtable.authorizedViews.create", "bigtable.authorizedViews.list",
                "bigtable.authorizedViews.bogus")) {
            assertEquals("Permission " + permission + " is not valid for this resource.", invalid(() ->
                    tables.testIamPermissions(TestIamPermissionsRequest.newBuilder().setResource(VIEW)
                            .addPermissions(permission).build())));
        }
    }

    private static String invalid(Executable call) {
        GcpException error = assertThrows(GcpException.class, call);
        assertEquals(Status.Code.INVALID_ARGUMENT, error.getGrpcCode());
        return error.getMessage();
    }

    private static Set<String> grpcMethods(Class<?> controller) {
        return Arrays.stream(controller.getDeclaredMethods())
                .filter(method -> Modifier.isPublic(method.getModifiers()))
                .filter(method -> method.getParameterCount() == 2
                        && StreamObserver.class.isAssignableFrom(method.getParameterTypes()[1]))
                .map(method -> Character.toUpperCase(method.getName().charAt(0)) + method.getName().substring(1))
                .collect(Collectors.toSet());
    }
}
