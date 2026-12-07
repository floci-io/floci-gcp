package io.floci.gcp.services.firebaseauth;

import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.iam.IamResource;
import io.floci.gcp.services.iam.authorization.IamAuthorizationAdapter;
import io.floci.gcp.services.iam.authorization.IamOperation;
import io.floci.gcp.services.iam.authorization.IamPermissionCheck;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Permissions per method: https://docs.cloud.google.com/identity-platform/docs/access-control. All of them are
 * checked on the project, whose policy belongs to Resource Manager.
 */
@ApplicationScoped
public class FirebaseAuthIamAuthorizationAdapter implements IamAuthorizationAdapter {

    static final String GET_HASH_CONFIG = "firebaseauth.configs.getHashConfig";
    private static final String CREATE = "firebaseauth.users.create";
    private static final String CREATE_SESSION = "firebaseauth.users.createSession";
    private static final String DELETE = "firebaseauth.users.delete";
    static final String GET = "firebaseauth.users.get";
    private static final String UPDATE = "firebaseauth.users.update";

    private static final Set<String> ADMIN = Set.of(CREATE, CREATE_SESSION, DELETE, GET, UPDATE, GET_HASH_CONFIG);
    private static final Set<String> SDK_ADMIN = Set.of(CREATE, CREATE_SESSION, DELETE, GET, UPDATE);
    private static final Set<String> VIEWER = Set.of(GET);

    private final EmulatorConfig config;

    @Inject
    public FirebaseAuthIamAuthorizationAdapter(EmulatorConfig config) {
        this.config = config;
    }

    @Override
    public String serviceName() {
        return "firebaseauth";
    }

    @Override
    public Set<Class<?>> restControllers() {
        return Set.of(FirebaseAuthController.class);
    }

    @Override
    public Set<String> grpcServices() {
        return Set.of();
    }

    @Override
    public IamOperation restOperation(String method, Map<String, String> path, JsonNode body) {
        String project = path.containsKey("project") ? path.get("project") : config.defaultProjectId();
        if (project.isBlank() || project.contains("/")) {
            throw GcpException.invalidArgument("Invalid project: " + project);
        }
        return new IamOperation(method, "projects/" + project);
    }

    @Override
    public IamOperation grpcOperation(String method, JsonNode request) {
        throw unsupported("gRPC operation " + method);
    }

    @Override
    public List<IamPermissionCheck> checks(IamOperation operation) {
        return switch (operation.name()) {
            case "signUp", "adminSignUp", "batchCreate" -> check(CREATE, operation);
            case "lookup", "adminLookup", "batchGet" -> check(GET, operation);
            case "update", "adminUpdate" -> check(UPDATE, operation);
            case "delete", "adminDelete", "batchDelete" -> check(DELETE, operation);
            case "createSessionCookie" -> check(CREATE_SESSION, operation);
            case "signInWithPassword", "signInWithCustomToken" -> List.of();
            default -> throw unsupported("operation " + operation.name());
        };
    }

    private static List<IamPermissionCheck> check(String permission, IamOperation operation) {
        return List.of(new IamPermissionCheck(permission, IamResource.project(operation.resource())));
    }

    @Override
    public Optional<IamResource> resource(String name) {
        return Optional.empty();
    }

    @Override
    public Map<String, Set<String>> roles() {
        Map<String, Set<String>> roles = new HashMap<>();
        for (String service : List.of("firebaseauth", "firebase", "identityplatform", "identitytoolkit")) {
            roles.put("roles/" + service + ".admin", ADMIN);
            roles.put("roles/" + service + ".viewer", VIEWER);
        }
        for (String service : List.of("firebaseauth", "firebase", "identitytoolkit")) {
            roles.put("roles/" + service + ".editor", ADMIN);
        }
        roles.put("roles/firebase.developAdmin", ADMIN);
        roles.put("roles/firebase.developViewer", VIEWER);
        roles.put("roles/firebase.sdkAdminServiceAgent", SDK_ADMIN);
        return roles;
    }

    @Override
    public Map<String, Set<String>> basicRoles() {
        return Map.of("roles/owner", ADMIN, "roles/editor", ADMIN, "roles/viewer", VIEWER);
    }
}
