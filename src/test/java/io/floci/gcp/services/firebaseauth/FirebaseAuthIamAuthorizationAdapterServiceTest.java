package io.floci.gcp.services.firebaseauth;

import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.JacksonConfig;
import io.floci.gcp.services.iam.IamRoleCatalog;
import io.floci.gcp.services.iam.authorization.IamAuthorizationRegistry;
import io.floci.gcp.services.iam.authorization.IamOperation;
import io.floci.gcp.services.iam.authorization.IamPermissionCheck;
import jakarta.ws.rs.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class FirebaseAuthIamAuthorizationAdapterServiceTest {

    private static final Map<String, List<String>> PERMISSIONS = Map.ofEntries(
            Map.entry("signUp", List.of("firebaseauth.users.create")),
            Map.entry("adminSignUp", List.of("firebaseauth.users.create")),
            Map.entry("batchCreate", List.of("firebaseauth.users.create")),
            Map.entry("lookup", List.of("firebaseauth.users.get")),
            Map.entry("adminLookup", List.of("firebaseauth.users.get")),
            Map.entry("batchGet", List.of("firebaseauth.users.get")),
            Map.entry("update", List.of("firebaseauth.users.update")),
            Map.entry("adminUpdate", List.of("firebaseauth.users.update")),
            Map.entry("delete", List.of("firebaseauth.users.delete")),
            Map.entry("adminDelete", List.of("firebaseauth.users.delete")),
            Map.entry("batchDelete", List.of("firebaseauth.users.delete")),
            Map.entry("createSessionCookie", List.of("firebaseauth.users.createSession")),
            Map.entry("signInWithPassword", List.of()),
            Map.entry("signInWithCustomToken", List.of()));

    private FirebaseAuthIamAuthorizationAdapter adapter;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.defaultProjectId()).thenReturn("default-project");
        adapter = new FirebaseAuthIamAuthorizationAdapter(config);
    }

    @Test
    void everyHandlerChecksItsPermissionOnTheProject() {
        Map<String, Method> handlers = Arrays.stream(FirebaseAuthController.class.getDeclaredMethods())
                .filter(method -> method.isAnnotationPresent(Path.class))
                .collect(Collectors.toMap(Method::getName, method -> method));
        assertEquals(PERMISSIONS.keySet(), handlers.keySet());

        handlers.forEach((name, method) -> {
            boolean projectInPath = method.getAnnotation(Path.class).value().contains("{project}");
            IamOperation operation = adapter.restOperation(name,
                    projectInPath ? Map.of("project", "p") : Map.of(), JacksonConfig.jsonMapper().createObjectNode());
            List<IamPermissionCheck> checks = adapter.checks(operation);

            assertEquals(PERMISSIONS.get(name), checks.stream().map(IamPermissionCheck::permission).toList(), name);
            checks.forEach(check -> assertEquals(projectInPath ? "projects/p" : "projects/default-project",
                    check.resource().name(), name));
        });
    }

    @Test
    void unmappedOperationFailsClosed() {
        assertThrows(GcpException.class, () -> adapter.checks(new IamOperation("queryAccounts", "projects/p")));
    }

    @Test
    void rolesGrantOnlyTheirFirebaseAuthPermissions() {
        IamRoleCatalog catalog = new IamRoleCatalog(new IamAuthorizationRegistry(List.of(adapter)));
        Set<String> all = Set.of("firebaseauth.users.create", "firebaseauth.users.createSession",
                "firebaseauth.users.delete", "firebaseauth.users.get", "firebaseauth.users.update",
                "firebaseauth.configs.getHashConfig");
        for (String role : List.of("firebaseauth.admin", "firebaseauth.editor", "firebase.admin", "firebase.editor",
                "firebase.developAdmin", "identityplatform.admin", "identitytoolkit.admin", "identitytoolkit.editor",
                "owner", "editor")) {
            all.forEach(permission -> assertTrue(catalog.grants("roles/" + role, permission), role + permission));
        }
        for (String role : List.of("firebaseauth.viewer", "firebase.viewer", "firebase.developViewer",
                "identityplatform.viewer", "identitytoolkit.viewer", "viewer")) {
            all.forEach(permission -> assertEquals(permission.equals("firebaseauth.users.get"),
                    catalog.grants("roles/" + role, permission), role + permission));
        }
        all.forEach(permission -> assertEquals(!permission.equals("firebaseauth.configs.getHashConfig"),
                catalog.grants("roles/firebase.sdkAdminServiceAgent", permission), permission));
    }
}
