package io.floci.gcp.services.pubsub;

import com.google.protobuf.Message;
import com.google.protobuf.util.JsonFormat;
import com.google.pubsub.v1.CommitSchemaRequest;
import com.google.pubsub.v1.CreateSnapshotRequest;
import com.google.pubsub.v1.DeleteSchemaRevisionRequest;
import com.google.pubsub.v1.GetSchemaRequest;
import com.google.pubsub.v1.Schema;
import com.google.pubsub.v1.StreamingPullRequest;
import io.floci.core.json.CoreJackson;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.iam.IamResource;
import io.floci.gcp.services.iam.authorization.IamOperation;
import io.floci.gcp.services.iam.authorization.IamPermissionCheck;
import io.floci.gcp.services.pubsub.model.StoredSubscription;
import jakarta.ws.rs.Encoded;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PubSubIamAuthorizationAdapterServiceTest {
    private static final String PROJECT = "projects/iam-inventory";
    private static final String TOPIC = PROJECT + "/topics/topic";
    private static final String SUBSCRIPTION = PROJECT + "/subscriptions/subscription";
    private static final String SNAPSHOT = PROJECT + "/snapshots/snapshot";
    private static final String SCHEMA = PROJECT + "/schemas/schema";

    @Test
    void snapshotCreatedWithoutANameIsCheckedOnTheProjectOfItsSubscription() {
        PubSubIamAuthorizationAdapter adapter = new PubSubIamAuthorizationAdapter(mock(PubSubService.class), null);
        ObjectNode json = CoreJackson.jsonMapper().createObjectNode().put("subscription", SUBSCRIPTION);

        IamOperation operation = adapter.grpcOperation("CreateSnapshot", json);

        assertEquals(new IamOperation("createSnapshot", PROJECT, SUBSCRIPTION), operation);
        assertEquals(operation, adapter.grpcOperation("CreateSnapshot",
                CreateSnapshotRequest.newBuilder().setSubscription(SUBSCRIPTION).build()));
        assertEquals(List.of(
                new IamPermissionCheck("pubsub.snapshots.create", IamResource.project(PROJECT)),
                new IamPermissionCheck("pubsub.subscriptions.consume", adapter.requireResource(SUBSCRIPTION))),
                adapter.checks(operation));
        // A name keeps the snapshot as the resource.
        assertEquals(new IamOperation("createSnapshot", SNAPSHOT, SUBSCRIPTION), adapter.grpcOperation(
                "CreateSnapshot", json.deepCopy().put("name", SNAPSHOT)));
        GcpException noProject = assertThrows(GcpException.class, () -> adapter.grpcOperation("CreateSnapshot",
                CreateSnapshotRequest.newBuilder().setSubscription("odd").build()));
        assertEquals("Subscription odd names no project", noProject.getMessage());
        assertThrows(GcpException.class, () -> adapter.grpcOperation("CreateSnapshot",
                CreateSnapshotRequest.newBuilder().setName(" ").setSubscription(SUBSCRIPTION).build()));
        assertThrows(GcpException.class, () -> adapter.grpcOperation("CreateSnapshot",
                CreateSnapshotRequest.newBuilder().setName(SNAPSHOT).build()));
    }

    @Test
    void everyImplementedRestAndGrpcHandlerHasAnAuthorizationMapping() throws Exception {
        PubSubService service = mock(PubSubService.class);
        when(service.getSubscription(SUBSCRIPTION))
                .thenReturn(new StoredSubscription(SUBSCRIPTION, TOPIC, 10));
        PubSubIamAuthorizationAdapter adapter = new PubSubIamAuthorizationAdapter(service, null);
        ObjectMapper mapper = CoreJackson.jsonMapper();
        Map<String, String> path = Map.of("project", "iam-inventory", "topic", "topic",
                "subscription", "subscription", "snapshot", "snapshot", "schema", "schema");
        ObjectNode body = mapper.createObjectNode().put("topic", TOPIC).put("subscription", SUBSCRIPTION);

        Method[] restHandlers = Stream.of(PubSubRestController.class, PubSubSchemaRestController.class)
                .flatMap(controller -> Arrays.stream(controller.getDeclaredMethods()))
                .filter(method -> method.isAnnotationPresent(Path.class)).toArray(Method[]::new);
        assertEquals(46, restHandlers.length);
        for (Method method : restHandlers) {
            IamOperation operation = adapter.restOperation(method.getName(), path, body);
            assertFalse(operation.resource().isBlank(), method.getName());
            adapter.checks(operation);
        }

        int grpcHandlers = 0;
        for (Class<?> controller : new Class<?>[] {
                PubSubPublisherController.class, PubSubSubscriberController.class,
                PubSubSchemaController.class}) {
            for (Method method : controller.getDeclaredMethods()) {
                if (!Modifier.isPublic(method.getModifiers())) {
                    continue;
                }
                String name = Character.toUpperCase(method.getName().charAt(0))
                        + method.getName().substring(1);
                ObjectNode request = mapper.createObjectNode()
                        .put("name", TOPIC).put("topic", TOPIC)
                        .put("subscription", SUBSCRIPTION).put("snapshot", SNAPSHOT)
                        .put("project", PROJECT).put("parent", PROJECT);
                if (controller == PubSubSchemaController.class) {
                    request.put("name", SCHEMA);
                }
                switch (name) {
                    case "UpdateTopic" -> request.putObject("topic").put("name", TOPIC);
                    case "UpdateSubscription" -> request.putObject("subscription").put("name", SUBSCRIPTION);
                    case "UpdateSnapshot" -> request.putObject("snapshot").put("name", SNAPSHOT);
                    case "CreateSubscription" -> request.put("name", SUBSCRIPTION);
                    case "CreateSnapshot" -> request.put("name", SNAPSHOT);
                    default -> { }
                }
                IamOperation operation = adapter.grpcOperation(name, request);
                assertFalse(operation.resource().isBlank(), name);
                adapter.checks(operation);
                Message proto;
                if (name.equals("StreamingPull")) {
                    proto = StreamingPullRequest.newBuilder().setSubscription(SUBSCRIPTION).build();
                } else {
                    Message defaultInstance = (Message) method.getParameterTypes()[0]
                            .getMethod("getDefaultInstance").invoke(null);
                    Message.Builder builder = defaultInstance.newBuilderForType();
                    JsonFormat.parser().ignoringUnknownFields().merge(request.toString(), builder);
                    proto = builder.build();
                }
                IamOperation typed = adapter.grpcOperation(name, proto);
                assertEquals(operation, typed, name);
                grpcHandlers++;
            }
        }
        assertEquals(35, grpcHandlers);
    }

    @Test
    void schemaMethodsCheckOnePermissionOnTheSchemaOrOnItsProject() {
        PubSubIamAuthorizationAdapter adapter = new PubSubIamAuthorizationAdapter(mock(PubSubService.class), null);
        Map<String, String> onTheProject = Map.of(
                "createSchema", "pubsub.schemas.create",
                "listSchemas", "pubsub.schemas.list",
                "validateSchema", "pubsub.schemas.validate",
                "validateMessage", "pubsub.schemas.validate");
        Map<String, String> onTheSchema = Map.of(
                "getSchema", "pubsub.schemas.get",
                "listSchemaRevisions", "pubsub.schemas.listRevisions",
                "commitSchema", "pubsub.schemas.commit",
                "rollbackSchema", "pubsub.schemas.rollback",
                "deleteSchemaRevision", "pubsub.schemas.delete",
                "deleteSchema", "pubsub.schemas.delete",
                "getSchemaIamPolicy", "pubsub.schemas.getIamPolicy",
                "setSchemaIamPolicy", "pubsub.schemas.setIamPolicy");
        ObjectNode none = CoreJackson.jsonMapper().createObjectNode();

        onTheProject.forEach((method, permission) -> assertEquals(
                List.of(new IamPermissionCheck(permission, IamResource.project(PROJECT))),
                adapter.checks(adapter.restOperation(method, Map.of("project", "iam-inventory"), none)), method));
        onTheSchema.forEach((method, permission) -> assertEquals(
                List.of(new IamPermissionCheck(permission, adapter.requireResource(SCHEMA))),
                adapter.checks(adapter.restOperation(method,
                        Map.of("project", "iam-inventory", "schema", "schema"), none)), method));
        assertEquals(List.of(), adapter.checks(adapter.restOperation("testSchemaIamPermissions",
                Map.of("project", "iam-inventory", "schema", "schema"), none)));
        assertEquals("pubsub.googleapis.com/Schema", adapter.requireResource(SCHEMA).type());
    }

    @Test
    void aCommitIsCheckedOnTheRequestedSchemaAndOnTheSchemaInTheBody() {
        PubSubIamAuthorizationAdapter adapter = new PubSubIamAuthorizationAdapter(mock(PubSubService.class), null);
        String other = PROJECT + "/schemas/other";
        IamPermissionCheck onRequested = new IamPermissionCheck("pubsub.schemas.commit",
                adapter.requireResource(SCHEMA));
        IamPermissionCheck onOther = new IamPermissionCheck("pubsub.schemas.commit", adapter.requireResource(other));

        assertEquals(List.of(onRequested, onOther), commitChecks(adapter, other));
        assertEquals(List.of(onRequested, onOther), commitChecks(adapter, other + "@1a2b3c4d"));
        assertEquals(List.of(onRequested), commitChecks(adapter, SCHEMA));
        assertEquals(List.of(onRequested), commitChecks(adapter, ""));
        assertEquals(List.of(onRequested), commitChecks(adapter, "nope"));
    }

    private static List<IamPermissionCheck> commitChecks(PubSubIamAuthorizationAdapter adapter, String schemaName) {
        CommitSchemaRequest request = CommitSchemaRequest.newBuilder().setName(SCHEMA)
                .setSchema(Schema.newBuilder().setName(schemaName)).build();
        ObjectNode body = CoreJackson.jsonMapper().createObjectNode();
        body.putObject("schema").put("name", schemaName);
        List<IamPermissionCheck> checks = adapter.checks(adapter.grpcOperation("CommitSchema", request));
        assertEquals(checks, adapter.checks(adapter.restOperation("commitSchema",
                Map.of("project", "iam-inventory", "schema", "schema"), body)), schemaName);
        return checks;
    }

    @Test
    void theAdapterGetsEveryPathParameterThatAControllerTakesAsSent() {
        PubSubIamAuthorizationAdapter adapter = new PubSubIamAuthorizationAdapter(mock(PubSubService.class), null);

        Set<String> taken = adapter.restControllers().stream()
                .flatMap(controller -> Arrays.stream(controller.getDeclaredMethods()))
                .flatMap(method -> Arrays.stream(method.getParameters()))
                .filter(parameter -> parameter.isAnnotationPresent(Encoded.class))
                .map(parameter -> parameter.getAnnotation(PathParam.class).value())
                .collect(Collectors.toSet());

        assertEquals(taken, adapter.encodedPathParameters());
    }

    @Test
    void theSchemaCollectionAndAnEmptyIdAreRefusedAsNames() {
        PubSubIamAuthorizationAdapter adapter = new PubSubIamAuthorizationAdapter(mock(PubSubService.class), null);

        for (String name : List.of(PROJECT + "/schemas", PROJECT + "/schemas/")) {
            GcpException refused = assertThrows(GcpException.class, () -> adapter.resource(name), name);
            assertEquals("INVALID_ARGUMENT", refused.getGcpStatus(), name);
            assertTrue(refused.getMessage().startsWith("Invalid resource name given (name=" + name + ")"),
                    refused.getMessage());
        }
    }

    @Test
    void aSchemaNameWithARevisionIsCheckedOnTheSchema() {
        PubSubIamAuthorizationAdapter adapter = new PubSubIamAuthorizationAdapter(mock(PubSubService.class), null);
        ObjectNode none = CoreJackson.jsonMapper().createObjectNode();

        assertEquals(SCHEMA, adapter.restOperation("getSchema",
                Map.of("project", "iam-inventory", "schema", "schema@1a2b3c4d"), none).resource());
        assertEquals(SCHEMA, adapter.grpcOperation("DeleteSchemaRevision",
                DeleteSchemaRevisionRequest.newBuilder().setName(SCHEMA + "@1a2b3c4d").build()).resource());
        assertEquals(SCHEMA, adapter.grpcOperation("GetSchema",
                GetSchemaRequest.newBuilder().setName(SCHEMA + "@1a2b3c4d").build()).resource());
    }

    @Test
    void domainScopedProjectNamesKeepTheirProject() {
        PubSubIamAuthorizationAdapter adapter = new PubSubIamAuthorizationAdapter(mock(PubSubService.class), null);
        ObjectNode none = CoreJackson.jsonMapper().createObjectNode();
        String project = "projects/example.com:p";
        String schema = project + "/schemas/states";

        assertEquals(List.of(new IamPermissionCheck("pubsub.schemas.create", IamResource.project(project))),
                adapter.checks(adapter.restOperation("createSchema", Map.of("project", "example.com:p"), none)));
        IamResource get = adapter.checks(adapter.grpcOperation("GetSchema",
                GetSchemaRequest.newBuilder().setName(schema + "@1a2b3c4d").build())).getFirst().resource();
        assertEquals(schema, get.name());
        assertEquals(schema, get.policyResource());
        assertEquals(project, get.projectResource());
        assertEquals(get, adapter.checks(adapter.restOperation("getSchemaIamPolicy",
                Map.of("project", "example.com:p", "schema", "states"), none)).getFirst().resource());
    }

    @Test
    void aPolicyMethodRefusesASchemaNameWithARevisionBeforeItChecksTheCaller() {
        PubSubIamAuthorizationAdapter adapter = new PubSubIamAuthorizationAdapter(mock(PubSubService.class), null);

        for (String method : List.of("GetIamPolicy", "SetIamPolicy")) {
            GcpException refused = assertThrows(GcpException.class,
                    () -> adapter.checks(new IamOperation(method, SCHEMA + "@1a2b3c4d")), method);
            assertEquals("INVALID_ARGUMENT", refused.getGcpStatus(), method);
            assertEquals("Invalid resource name given (name=" + SCHEMA + "@1a2b3c4d). Refer to "
                    + "https://cloud.google.com/pubsub/docs/pubsub-basics#resource_names for more information.",
                    refused.getMessage(), method);
        }
    }

    @Test
    void rolesHoldTheSchemaPermissionsPubSubGivesThem() {
        PubSubIamAuthorizationAdapter adapter = new PubSubIamAuthorizationAdapter(mock(PubSubService.class), null);
        Set<String> all = Set.of("attach", "commit", "create", "delete", "get", "getIamPolicy", "list",
                "listRevisions", "rollback", "setIamPolicy", "validate");
        Set<String> withoutPolicyWrites = all.stream().filter(name -> !name.equals("setIamPolicy"))
                .collect(Collectors.toSet());

        assertEquals(all, schemaPermissions(adapter.roles().get("roles/pubsub.admin")));
        assertEquals(withoutPolicyWrites, schemaPermissions(adapter.roles().get("roles/pubsub.editor")));
        assertEquals(Set.of("get", "list", "listRevisions", "validate"),
                schemaPermissions(adapter.roles().get("roles/pubsub.viewer")));
        assertEquals(Set.of(), schemaPermissions(adapter.roles().get("roles/pubsub.publisher")));
        assertEquals(Set.of(), schemaPermissions(adapter.roles().get("roles/pubsub.subscriber")));
        assertEquals(all, schemaPermissions(adapter.basicRoles().get("roles/owner")));
        assertEquals(withoutPolicyWrites, schemaPermissions(adapter.basicRoles().get("roles/editor")));
        assertEquals(Set.of("attach", "get", "getIamPolicy", "list", "listRevisions", "validate"),
                schemaPermissions(adapter.basicRoles().get("roles/viewer")));
    }

    private static Set<String> schemaPermissions(Set<String> permissions) {
        return permissions.stream().filter(permission -> permission.startsWith("pubsub.schemas."))
                .map(permission -> permission.substring("pubsub.schemas.".length())).collect(Collectors.toSet());
    }
}
