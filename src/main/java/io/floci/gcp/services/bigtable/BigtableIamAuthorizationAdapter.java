package io.floci.gcp.services.bigtable;

import com.google.bigtable.admin.v2.CheckConsistencyRequest;
import com.google.bigtable.admin.v2.CreateTableRequest;
import com.google.bigtable.admin.v2.DeleteTableRequest;
import com.google.bigtable.admin.v2.DropRowRangeRequest;
import com.google.bigtable.admin.v2.GenerateConsistencyTokenRequest;
import com.google.bigtable.admin.v2.GetTableRequest;
import com.google.bigtable.admin.v2.ListTablesRequest;
import com.google.bigtable.admin.v2.ModifyColumnFamiliesRequest;
import com.google.bigtable.admin.v2.UpdateTableRequest;
import com.google.bigtable.v2.CheckAndMutateRowRequest;
import com.google.bigtable.v2.MutateRowRequest;
import com.google.bigtable.v2.MutateRowsRequest;
import com.google.bigtable.v2.PingAndWarmRequest;
import com.google.bigtable.v2.ReadModifyWriteRowRequest;
import com.google.bigtable.v2.ReadRowsRequest;
import com.google.bigtable.v2.SampleRowKeysRequest;
import com.google.iam.v1.GetIamPolicyRequest;
import com.google.iam.v1.SetIamPolicyRequest;
import com.google.iam.v1.TestIamPermissionsRequest;
import com.google.protobuf.Message;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.iam.IamPolicy;
import io.floci.gcp.services.iam.IamResource;
import io.floci.gcp.services.iam.authorization.IamAuthorizationAdapter;
import io.floci.gcp.services.iam.authorization.IamOperation;
import io.floci.gcp.services.iam.authorization.IamPermissionCheck;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * IAM for Cloud Bigtable tables, from https://docs.cloud.google.com/bigtable/docs/access-control: the permission
 * of each table admin and data RPC, and the table permissions of the predefined and basic roles. Policies can be
 * set on tables (through {@code BigtableTableAdmin}) and projects; instances are implicit, so they have none, and
 * a table inherits its project's bindings.
 */
@ApplicationScoped
public class BigtableIamAuthorizationAdapter implements IamAuthorizationAdapter {

    static final String SERVICE = "bigtableadmin.googleapis.com";
    static final Set<String> NOT_GRANTABLE = Set.of("allUsers", "allAuthenticatedUsers");

    private static final Pattern INSTANCE = Pattern.compile("projects/[^/:]+/instances/[^/:]+");
    private static final Pattern TABLE = Pattern.compile("projects/[^/:]+/instances/[^/:]+/tables/[^/:]+");

    private static final Set<String> VIEWER = Set.of(
            "bigtable.instances.get", "bigtable.instances.list",
            "bigtable.tables.checkConsistency", "bigtable.tables.generateConsistencyToken",
            "bigtable.tables.get", "bigtable.tables.getIamPolicy", "bigtable.tables.list");
    private static final Set<String> READER = Set.of(
            "bigtable.instances.get", "bigtable.instances.list", "bigtable.instances.ping",
            "bigtable.tables.checkConsistency", "bigtable.tables.generateConsistencyToken",
            "bigtable.tables.get", "bigtable.tables.list", "bigtable.tables.readRows",
            "bigtable.tables.sampleRowKeys");
    private static final Set<String> USER = Set.of(
            "bigtable.instances.get", "bigtable.instances.list", "bigtable.instances.ping",
            "bigtable.tables.checkConsistency", "bigtable.tables.generateConsistencyToken",
            "bigtable.tables.get", "bigtable.tables.list", "bigtable.tables.mutateRows",
            "bigtable.tables.readRows", "bigtable.tables.sampleRowKeys");
    private static final Set<String> EDITOR = Set.of(
            "bigtable.instances.get", "bigtable.instances.list", "bigtable.instances.ping",
            "bigtable.tables.checkConsistency", "bigtable.tables.create", "bigtable.tables.delete",
            "bigtable.tables.generateConsistencyToken", "bigtable.tables.get", "bigtable.tables.getIamPolicy",
            "bigtable.tables.list", "bigtable.tables.mutateRows", "bigtable.tables.readRows",
            "bigtable.tables.sampleRowKeys", "bigtable.tables.undelete", "bigtable.tables.update");
    private static final Set<String> ADMIN = Set.of(
            "bigtable.instances.get", "bigtable.instances.list", "bigtable.instances.ping",
            "bigtable.tables.checkConsistency", "bigtable.tables.create", "bigtable.tables.delete",
            "bigtable.tables.generateConsistencyToken", "bigtable.tables.get", "bigtable.tables.getIamPolicy",
            "bigtable.tables.list", "bigtable.tables.mutateRows", "bigtable.tables.readRows",
            "bigtable.tables.sampleRowKeys", "bigtable.tables.setIamPolicy", "bigtable.tables.undelete",
            "bigtable.tables.update");
    /** roles/viewer also reads rows, unlike roles/bigtable.viewer. */
    private static final Set<String> BASIC_VIEWER = Set.of(
            "bigtable.instances.get", "bigtable.instances.list", "bigtable.instances.ping",
            "bigtable.tables.checkConsistency", "bigtable.tables.generateConsistencyToken",
            "bigtable.tables.get", "bigtable.tables.getIamPolicy", "bigtable.tables.list",
            "bigtable.tables.readRows", "bigtable.tables.sampleRowKeys");

    private static final Set<String> POLICY_METHODS = Set.of("GetIamPolicy", "SetIamPolicy", "TestIamPermissions");

    @Override
    public String serviceName() {
        return "bigtable";
    }

    @Override
    public Set<Class<?>> restControllers() {
        return Set.of();
    }

    @Override
    public Set<String> grpcServices() {
        return Set.of("google.bigtable.v2.Bigtable", "google.bigtable.admin.v2.BigtableTableAdmin");
    }

    @Override
    public IamOperation restOperation(String method, Map<String, String> path, JsonNode body) {
        throw unsupported("REST operation " + method);
    }

    @Override
    public IamOperation grpcOperation(String method, JsonNode request) {
        throw unsupported("gRPC operation " + method);
    }

    @Override
    public IamOperation grpcOperation(String method, Message request) {
        String target = switch (request) {
            case CreateTableRequest value -> value.getParent();
            case ListTablesRequest value -> value.getParent();
            case GetTableRequest value -> value.getName();
            case UpdateTableRequest value -> value.getTable().getName();
            case DeleteTableRequest value -> value.getName();
            case ModifyColumnFamiliesRequest value -> value.getName();
            case DropRowRangeRequest value -> value.getName();
            case GenerateConsistencyTokenRequest value -> value.getName();
            case CheckConsistencyRequest value -> value.getName();
            case GetIamPolicyRequest value -> value.getResource();
            case SetIamPolicyRequest value -> value.getResource();
            case TestIamPermissionsRequest value -> value.getResource();
            default -> switch (request) {
                // Resolved as the data service does, so an evaluated caller gets the same errors as any other.
                case MutateRowRequest value -> BigtableDataService.dataTableName(value.getTableName(),
                        value.getAuthorizedViewName(), "");
                case MutateRowsRequest value -> BigtableDataService.dataTableName(value.getTableName(),
                        value.getAuthorizedViewName(), "");
                case ReadRowsRequest value -> BigtableDataService.dataTableName(value.getTableName(),
                        value.getAuthorizedViewName(), value.getMaterializedViewName());
                case SampleRowKeysRequest value -> BigtableDataService.dataTableName(value.getTableName(),
                        value.getAuthorizedViewName(), value.getMaterializedViewName());
                case CheckAndMutateRowRequest value -> BigtableDataService.dataTableName(value.getTableName(),
                        value.getAuthorizedViewName(), "");
                case ReadModifyWriteRowRequest value -> BigtableDataService.dataTableName(value.getTableName(),
                        value.getAuthorizedViewName(), "");
                case PingAndWarmRequest value -> value.getName();
                // The interceptor maps a request before it knows whether the caller is evaluated, so an RPC floci
                // does not implement answers as the controller would, for every caller.
                default -> throw BigtableErrors.unimplemented("Method " + serviceOf(request) + "/" + method
                        + " is unimplemented");
            };
        };
        return new IamOperation(method, target);
    }

    @Override
    public List<IamPermissionCheck> checks(IamOperation operation) {
        if (POLICY_METHODS.contains(operation.name())) {
            // A name the RPC rejects, or a backup or schema bundle, fails as the RPC would.
            BigtableTableService.requirePolicyTable(operation.resource());
        }
        List<String> permissions = switch (operation.name()) {
            case "CreateTable" -> List.of("bigtable.tables.create");
            case "ListTables" -> List.of("bigtable.tables.list");
            case "GetTable" -> List.of("bigtable.tables.get");
            case "UpdateTable", "ModifyColumnFamilies" -> List.of("bigtable.tables.update");
            case "DeleteTable" -> List.of("bigtable.tables.delete");
            case "DropRowRange", "MutateRow", "MutateRows" -> List.of("bigtable.tables.mutateRows");
            case "GenerateConsistencyToken" -> List.of("bigtable.tables.generateConsistencyToken");
            case "CheckConsistency" -> List.of("bigtable.tables.checkConsistency");
            case "GetIamPolicy" -> List.of("bigtable.tables.getIamPolicy");
            case "SetIamPolicy" -> List.of("bigtable.tables.setIamPolicy");
            case "ReadRows" -> List.of("bigtable.tables.readRows");
            case "SampleRowKeys" -> List.of("bigtable.tables.sampleRowKeys");
            // "Conditional writes (CheckAndMutateRow) and read-modify-write operations (ReadModifyWriteRow)
            // require" both.
            case "CheckAndMutateRow", "ReadModifyWriteRow" ->
                    List.of("bigtable.tables.readRows", "bigtable.tables.mutateRows");
            case "PingAndWarm" -> List.of("bigtable.instances.ping");
            case "TestIamPermissions" -> List.of();
            default -> throw unsupported("operation " + operation.name());
        };
        if (permissions.isEmpty()) {
            requireResource(operation.resource());
            return List.of();
        }
        IamResource target = switch (operation.name()) {
            case "CreateTable", "ListTables", "PingAndWarm" -> instance(operation.resource());
            default -> requireResource(operation.resource());
        };
        return permissions.stream().map(permission -> new IamPermissionCheck(permission, target)).toList();
    }

    @Override
    public Optional<IamResource> resource(String name) {
        if (name == null || !TABLE.matcher(name).matches()) {
            return Optional.empty();
        }
        return Optional.of(IamResource.projectChild(SERVICE, "Table", name, name));
    }

    /** Bigtable has no {@code google.iam.v1.IAMPolicy} mixin; table policies go through BigtableTableAdmin. */
    @Override
    public boolean supportsIamPolicyMethod(String method, String resource) {
        return false;
    }

    @Override
    public void validatePolicy(String resource, IamPolicy policy) {
        policy.bindings().forEach(binding -> binding.members().forEach(BigtableIamAuthorizationAdapter::checkMember));
    }

    @Override
    public Map<String, Set<String>> roles() {
        return Map.of(
                "roles/bigtable.admin", ADMIN,
                "roles/bigtable.editor", EDITOR,
                "roles/bigtable.user", USER,
                "roles/bigtable.reader", READER,
                "roles/bigtable.viewer", VIEWER);
    }

    @Override
    public Map<String, Set<String>> basicRoles() {
        return Map.of("roles/owner", ADMIN, "roles/editor", EDITOR, "roles/viewer", BASIC_VIEWER);
    }

    /** "In Bigtable, you cannot grant access to" allUsers or allAuthenticatedUsers. */
    static void checkMember(String member) {
        if (NOT_GRANTABLE.contains(member)) {
            throw GcpException.invalidArgument("Member " + member
                    + " is invalid due to membership type restrictions on the resource.");
        }
    }

    /** An instance has no policy of its own in floci: its checks use the project's bindings. */
    private IamResource instance(String name) {
        if (name == null || !INSTANCE.matcher(name).matches()) {
            throw unsupported("resource " + name);
        }
        return IamResource.projectChild(SERVICE, "Instance", name, IamResource.projectName(name));
    }

    /** The full name of the gRPC service whose request this is, as grpc-java names it in UNIMPLEMENTED errors. */
    private static String serviceOf(Message request) {
        return request.getDescriptorForType().getFile().getPackage().equals("google.bigtable.v2")
                ? "google.bigtable.v2.Bigtable" : "google.bigtable.admin.v2.BigtableTableAdmin";
    }
}
