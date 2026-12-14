package io.floci.gcp.services.secretmanager;

import com.google.cloud.audit.AuthorizationInfo.PermissionType;
import com.google.cloud.secretmanager.v1.AccessSecretVersionRequest;
import com.google.cloud.secretmanager.v1.AddSecretVersionRequest;
import com.google.cloud.secretmanager.v1.CreateSecretRequest;
import com.google.cloud.secretmanager.v1.DeleteSecretRequest;
import com.google.cloud.secretmanager.v1.DestroySecretVersionRequest;
import com.google.cloud.secretmanager.v1.DisableSecretVersionRequest;
import com.google.cloud.secretmanager.v1.EnableSecretVersionRequest;
import com.google.cloud.secretmanager.v1.GetSecretRequest;
import com.google.cloud.secretmanager.v1.GetSecretVersionRequest;
import com.google.cloud.secretmanager.v1.ListSecretVersionsRequest;
import com.google.cloud.secretmanager.v1.ListSecretsRequest;
import com.google.cloud.secretmanager.v1.UpdateSecretRequest;
import com.google.iam.v1.GetIamPolicyRequest;
import com.google.iam.v1.SetIamPolicyRequest;
import com.google.iam.v1.TestIamPermissionsRequest;
import com.google.protobuf.Message;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.JsonNodes;
import io.floci.gcp.services.iam.IamResource;
import io.floci.gcp.services.iam.authorization.AuditRequest;
import io.floci.gcp.services.iam.authorization.AuditedMethod;
import io.floci.gcp.services.iam.authorization.IamAuthorizationAdapter;
import io.floci.gcp.services.iam.authorization.IamOperation;
import io.floci.gcp.services.iam.authorization.IamPermissionCheck;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

@ApplicationScoped
public class SecretManagerIamAuthorizationAdapter implements IamAuthorizationAdapter {
    private static final String SERVICE = "secretmanager.googleapis.com";
    private static final Pattern REGIONAL = Pattern.compile("projects/[^/]+/locations/[^/]+(/secrets/[^/]+(/versions/[^/]+)?)?");
    private static final Set<String> POLICY_METHODS = Set.of("GetIamPolicy", "SetIamPolicy", "TestIamPermissions");
    private static final Set<String> VIEWER = Set.of(
            "secretmanager.secrets.get", "secretmanager.secrets.getIamPolicy",
            "secretmanager.secrets.list",
            "secretmanager.versions.get", "secretmanager.versions.list");
    private static final Set<String> ADMIN = Set.of(
            "secretmanager.secrets.create", "secretmanager.secrets.get", "secretmanager.secrets.list",
            "secretmanager.secrets.update", "secretmanager.secrets.delete",
            "secretmanager.secrets.getIamPolicy", "secretmanager.secrets.setIamPolicy",
            "secretmanager.versions.add", "secretmanager.versions.get", "secretmanager.versions.list",
            "secretmanager.versions.access", "secretmanager.versions.enable",
            "secretmanager.versions.disable", "secretmanager.versions.destroy");
    private static final Set<String> EDITOR = Set.of(
            "secretmanager.secrets.create", "secretmanager.secrets.get", "secretmanager.secrets.list",
            "secretmanager.secrets.update", "secretmanager.secrets.delete",
            "secretmanager.secrets.getIamPolicy", "secretmanager.versions.add",
            "secretmanager.versions.get", "secretmanager.versions.list",
            "secretmanager.versions.enable", "secretmanager.versions.disable",
            "secretmanager.versions.destroy");

    @Override
    public String serviceName() {
        return "secretmanager";
    }

    @Override
    public Set<Class<?>> restControllers() {
        return Set.of(SecretManagerHttpController.class);
    }

    @Override
    public Set<String> grpcServices() {
        return Set.of("google.cloud.secretmanager.v1.SecretManagerService");
    }

    @Override
    public IamOperation restOperation(String method, Map<String, String> path, JsonNode body) {
        String project = "projects/" + path.get("project");
        String secretId = path.get("secretId");
        String secret = secretId == null ? project : project + "/secrets/" + secretId;
        String version = path.get("version");
        String target = version == null ? secret : secret + "/versions/" + version;
        return new IamOperation(capitalize(method), target);
    }

    @Override
    public IamOperation grpcOperation(String method, JsonNode request) {
        String target = switch (method) {
            case "CreateSecret", "ListSecrets" -> JsonNodes.text(request.path("parent"));
            case "AddSecretVersion", "ListSecretVersions" -> JsonNodes.text(request.path("parent"));
            case "UpdateSecret" -> JsonNodes.text(request.path("secret").path("name"));
            case "GetIamPolicy", "SetIamPolicy", "TestIamPermissions" -> JsonNodes.text(request.path("resource"));
            default -> JsonNodes.text(request.path("name"));
        };
        return new IamOperation(method, target);
    }

    @Override
    public IamOperation grpcOperation(String method, Message request) {
        String target = switch (request) {
            case CreateSecretRequest value -> value.getParent();
            case ListSecretsRequest value -> value.getParent();
            case AddSecretVersionRequest value -> value.getParent();
            case ListSecretVersionsRequest value -> value.getParent();
            case UpdateSecretRequest value -> value.getSecret().getName();
            case GetIamPolicyRequest value -> value.getResource();
            case SetIamPolicyRequest value -> value.getResource();
            case TestIamPermissionsRequest value -> value.getResource();
            default -> switch (request) {
                case GetSecretRequest value -> value.getName();
                case DeleteSecretRequest value -> value.getName();
                case GetSecretVersionRequest value -> value.getName();
                case AccessSecretVersionRequest value -> value.getName();
                case EnableSecretVersionRequest value -> value.getName();
                case DisableSecretVersionRequest value -> value.getName();
                case DestroySecretVersionRequest value -> value.getName();
                default -> throw unsupported("operation " + method);
            };
        };
        return new IamOperation(method, target);
    }

    /**
     * The Data Access methods of https://docs.cloud.google.com/secret-manager/docs/audit-logging, with their
     * permission types: AccessSecretVersion is DATA_READ, the metadata reads ADMIN_READ. Entries name an
     * {@code audited_resource} with {@code method}, {@code project_id} and {@code service}, as captured
     * AccessSecretVersion entries do; the secret payload is never recorded.
     */
    @Override
    public Optional<AuditedMethod> auditedMethod(IamOperation operation, AuditRequest request) {
        PermissionType permissionType = switch (operation.name()) {
            case "AccessSecretVersion" -> PermissionType.DATA_READ;
            case "GetSecret", "GetSecretVersion", "ListSecrets", "ListSecretVersions", "GetIamPolicy" ->
                    PermissionType.ADMIN_READ;
            default -> null;
        };
        if (permissionType == null || !operation.resource().startsWith("projects/")) {
            return Optional.empty();
        }
        String project = operation.resource().split("/")[1];
        String methodName = "google.cloud.secretmanager.v1.SecretManagerService." + operation.name();
        // GetIamPolicy takes google.iam.v1.GetIamPolicyRequest (google/cloud/secretmanager/v1/service.proto).
        Map<String, Object> audited = AuditedMethod.request("GetIamPolicy".equals(operation.name())
                ? "google.iam.v1.GetIamPolicyRequest"
                : "google.cloud.secretmanager.v1." + operation.name() + "Request", null);
        audited.put(switch (operation.name()) {
            case "ListSecrets", "ListSecretVersions" -> "parent";
            case "GetIamPolicy" -> "resource";
            default -> "name";
        }, operation.resource());
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("method", methodName);
        labels.put("project_id", project);
        labels.put("service", SERVICE);
        return Optional.of(new AuditedMethod(SERVICE, methodName, operation.resource(), "projects/" + project,
                "audited_resource", labels, audited, null, permissionType));
    }

    @Override
    public Set<String> auditedOperations() {
        return Set.of("AccessSecretVersion", "GetSecret", "GetSecretVersion", "ListSecrets", "ListSecretVersions",
                "GetIamPolicy");
    }

    @Override
    public List<IamPermissionCheck> checks(IamOperation operation) {
        if (operation.resource() != null && REGIONAL.matcher(operation.resource()).matches()) {
            throw GcpException.unimplemented(SecretManagerController.REGIONAL_UNSUPPORTED);
        }
        if (POLICY_METHODS.contains(operation.name())) {
            IamResource policyTarget = requireResource(operation.resource());
            if (!policyTarget.name().equals(policyTarget.policyResource())) {
                throw unsupported("policy resource " + operation.resource());
            }
        }
        String permission = switch (operation.name()) {
            case "CreateSecret" -> "secretmanager.secrets.create";
            case "ListSecrets" -> "secretmanager.secrets.list";
            case "GetSecret" -> "secretmanager.secrets.get";
            case "UpdateSecret" -> "secretmanager.secrets.update";
            case "DeleteSecret" -> "secretmanager.secrets.delete";
            case "AddSecretVersion" -> "secretmanager.versions.add";
            case "ListSecretVersions" -> "secretmanager.versions.list";
            case "GetSecretVersion" -> "secretmanager.versions.get";
            case "AccessSecretVersion" -> "secretmanager.versions.access";
            case "EnableSecretVersion" -> "secretmanager.versions.enable";
            case "DisableSecretVersion" -> "secretmanager.versions.disable";
            case "DestroySecretVersion" -> "secretmanager.versions.destroy";
            case "GetIamPolicy" -> "secretmanager.secrets.getIamPolicy";
            case "SetIamPolicy" -> "secretmanager.secrets.setIamPolicy";
            case "TestIamPermissions", "GetIamPolicyWithPost", "SetIamPolicyWithGet",
                    "TestIamPermissionsWithGet" -> null;
            default -> throw unsupported("operation " + operation.name());
        };
        if (permission == null) {
            return List.of();
        }
        IamResource target = switch (operation.name()) {
            case "CreateSecret", "ListSecrets" -> IamResource.project(operation.resource());
            default -> requireResource(operation.resource());
        };
        return List.of(new IamPermissionCheck(permission, target));
    }

    @Override
    public Optional<IamResource> resource(String name) {
        if (name == null) {
            return Optional.empty();
        }
        if (name.matches("projects/[^/:]+/secrets/[^/:]+")) {
            return Optional.of(IamResource.projectChild(SERVICE, "Secret", name, name));
        }
        if (name.matches("projects/[^/:]+/secrets/[^/:]+/versions/[^/:]+")) {
            String secret = name.substring(0, name.indexOf("/versions/"));
            return Optional.of(IamResource.projectChild(SERVICE, "SecretVersion", name, secret));
        }
        return Optional.empty();
    }

    @Override
    public Map<String, Set<String>> roles() {
        return Map.of(
                "roles/secretmanager.admin", ADMIN,
                "roles/secretmanager.editor", EDITOR,
                "roles/secretmanager.viewer", VIEWER,
                "roles/secretmanager.secretAccessor", Set.of("secretmanager.versions.access"),
                "roles/secretmanager.secretVersionAdder", Set.of("secretmanager.versions.add"),
                "roles/secretmanager.secretVersionManager", Set.of(
                        "secretmanager.versions.add", "secretmanager.versions.get",
                        "secretmanager.versions.list", "secretmanager.versions.enable",
                        "secretmanager.versions.disable", "secretmanager.versions.destroy"));
    }

    @Override
    public Map<String, Set<String>> basicRoles() {
        return Map.of("roles/owner", ADMIN, "roles/editor", EDITOR, "roles/viewer", VIEWER);
    }

    private static String capitalize(String method) {
        return Character.toUpperCase(method.charAt(0)) + method.substring(1);
    }
}
