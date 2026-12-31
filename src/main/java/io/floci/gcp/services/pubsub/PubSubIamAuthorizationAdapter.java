package io.floci.gcp.services.pubsub;

import com.google.protobuf.Message;
import com.google.pubsub.v1.AcknowledgeRequest;
import com.google.pubsub.v1.CommitSchemaRequest;
import com.google.pubsub.v1.CreateSchemaRequest;
import com.google.pubsub.v1.CreateSnapshotRequest;
import com.google.pubsub.v1.DeleteSchemaRequest;
import com.google.pubsub.v1.DeleteSchemaRevisionRequest;
import com.google.pubsub.v1.DeleteSnapshotRequest;
import com.google.pubsub.v1.DeleteSubscriptionRequest;
import com.google.pubsub.v1.DeleteTopicRequest;
import com.google.pubsub.v1.DetachSubscriptionRequest;
import com.google.pubsub.v1.GetSchemaRequest;
import com.google.pubsub.v1.GetSnapshotRequest;
import com.google.pubsub.v1.GetSubscriptionRequest;
import com.google.pubsub.v1.GetTopicRequest;
import com.google.pubsub.v1.ListSchemaRevisionsRequest;
import com.google.pubsub.v1.ListSchemasRequest;
import com.google.pubsub.v1.ListSnapshotsRequest;
import com.google.pubsub.v1.ListSubscriptionsRequest;
import com.google.pubsub.v1.ListTopicSnapshotsRequest;
import com.google.pubsub.v1.ListTopicSubscriptionsRequest;
import com.google.pubsub.v1.ListTopicsRequest;
import com.google.pubsub.v1.ModifyAckDeadlineRequest;
import com.google.pubsub.v1.ModifyPushConfigRequest;
import com.google.pubsub.v1.PublishRequest;
import com.google.pubsub.v1.PullRequest;
import com.google.pubsub.v1.RollbackSchemaRequest;
import com.google.pubsub.v1.SeekRequest;
import com.google.pubsub.v1.StreamingPullRequest;
import com.google.pubsub.v1.Subscription;
import com.google.pubsub.v1.Topic;
import com.google.pubsub.v1.UpdateSnapshotRequest;
import com.google.pubsub.v1.UpdateSubscriptionRequest;
import com.google.pubsub.v1.UpdateTopicRequest;
import com.google.pubsub.v1.ValidateMessageRequest;
import com.google.pubsub.v1.ValidateSchemaRequest;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.GcpResourceNames;
import io.floci.gcp.core.common.JsonNodes;
import io.floci.gcp.core.common.ProjectRegistry;
import io.floci.gcp.services.iam.IamResource;
import io.floci.gcp.services.iam.authorization.IamAuthorizationAdapter;
import io.floci.gcp.services.iam.authorization.IamOperation;
import io.floci.gcp.services.iam.authorization.IamPermissionCheck;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@ApplicationScoped
public class PubSubIamAuthorizationAdapter implements IamAuthorizationAdapter {
    private static final String SERVICE = "pubsub.googleapis.com";
    private static final Set<String> TOPIC_PERMISSIONS = Set.of(
            "pubsub.topics.create", "pubsub.topics.get", "pubsub.topics.list",
            "pubsub.topics.update", "pubsub.topics.delete", "pubsub.topics.publish",
            "pubsub.topics.attachSubscription", "pubsub.topics.detachSubscription",
            "pubsub.topics.getIamPolicy", "pubsub.topics.setIamPolicy");
    private static final Set<String> SUBSCRIPTION_PERMISSIONS = Set.of(
            "pubsub.subscriptions.create", "pubsub.subscriptions.get", "pubsub.subscriptions.list",
            "pubsub.subscriptions.update", "pubsub.subscriptions.delete",
            "pubsub.subscriptions.consume", "pubsub.subscriptions.getIamPolicy",
            "pubsub.subscriptions.setIamPolicy");
    private static final Set<String> SNAPSHOT_PERMISSIONS = Set.of(
            "pubsub.snapshots.create", "pubsub.snapshots.get", "pubsub.snapshots.list",
            "pubsub.snapshots.update", "pubsub.snapshots.delete", "pubsub.snapshots.seek",
            "pubsub.snapshots.getIamPolicy", "pubsub.snapshots.setIamPolicy");
    private static final Set<String> SCHEMA_PERMISSIONS = Set.of(
            "pubsub.schemas.attach", "pubsub.schemas.commit", "pubsub.schemas.create",
            "pubsub.schemas.delete", "pubsub.schemas.get", "pubsub.schemas.list",
            "pubsub.schemas.listRevisions", "pubsub.schemas.rollback", "pubsub.schemas.validate",
            "pubsub.schemas.getIamPolicy", "pubsub.schemas.setIamPolicy");
    private static final Set<String> ADMIN_PERMISSIONS = union(TOPIC_PERMISSIONS,
            SUBSCRIPTION_PERMISSIONS, SNAPSHOT_PERMISSIONS, SCHEMA_PERMISSIONS);
    // The editor roles read the policy of a schema, and of no other Pub/Sub resource.
    private static final Set<String> EDITOR_PERMISSIONS = ADMIN_PERMISSIONS.stream()
            .filter(permission -> !permission.endsWith("IamPolicy")
                    || permission.equals("pubsub.schemas.getIamPolicy"))
            .collect(Collectors.toUnmodifiableSet());
    private static final Set<String> VIEWER_PERMISSIONS = Set.of(
            "pubsub.topics.get", "pubsub.topics.list",
            "pubsub.subscriptions.get", "pubsub.subscriptions.list",
            "pubsub.snapshots.get", "pubsub.snapshots.list",
            "pubsub.schemas.get", "pubsub.schemas.list", "pubsub.schemas.listRevisions",
            "pubsub.schemas.validate");
    private static final Set<String> BASIC_VIEWER_PERMISSIONS = withPermissions(
            VIEWER_PERMISSIONS, "pubsub.snapshots.seek", "pubsub.schemas.attach",
            "pubsub.schemas.getIamPolicy");

    private final PubSubService service;
    private final ProjectRegistry projects;

    @Inject
    public PubSubIamAuthorizationAdapter(PubSubService service, ProjectRegistry projects) {
        this.service = service;
        this.projects = projects;
    }

    @Override
    public String serviceName() {
        return "pubsub";
    }

    @Override
    public Set<Class<?>> restControllers() {
        return Set.of(PubSubRestController.class, PubSubSchemaRestController.class);
    }

    @Override
    public Set<String> grpcServices() {
        return Set.of("google.pubsub.v1.Publisher", "google.pubsub.v1.Subscriber",
                "google.pubsub.v1.SchemaService");
    }

    @Override
    public Optional<GrpcStreamAuthorization> grpcStreamAuthorization(String method) {
        if (!method.equals("StreamingPull")) {
            return Optional.empty();
        }
        return Optional.of((message, previous) -> {
            StreamingPullRequest request = (StreamingPullRequest) message;
            String subscription = request.getSubscription();
            if (previous == null) {
                if (subscription.isBlank()) {
                    throw GcpException.invalidArgument("StreamingPull requires a subscription in its first request");
                }
                return new IamOperation("streamingPull", subscription);
            }
            if (!subscription.isBlank()) {
                throw GcpException.invalidArgument("You must only set the subscription on the initial request.");
            }
            return previous;
        });
    }

    @Override
    public Set<String> encodedPathParameters() {
        return Set.of("schema");
    }

    @Override
    public IamOperation restOperation(String method, Map<String, String> path, JsonNode body) {
        String project = "projects/" + required(path.get("project"), "project");
        String topic = path.containsKey("topic") ? project + "/topics/" + path.get("topic") : project;
        String subscription = path.containsKey("subscription")
                ? project + "/subscriptions/" + path.get("subscription") : project;
        String snapshot = path.containsKey("snapshot") ? project + "/snapshots/" + path.get("snapshot") : project;
        return switch (method) {
            case "createTopic", "getTopic", "updateTopic", "deleteTopic", "publish", "listTopicSnapshots",
                    "listTopicSubscriptions",
                    "getTopicIamPolicy", "setTopicIamPolicy", "testTopicIamPermissions" ->
                    new IamOperation(method, topic);
            case "listTopics" -> new IamOperation(method, project);
            case "createSubscription" -> new IamOperation(method, subscription,
                    required(JsonNodes.text(body.path("topic")), "topic"));
            case "getSubscription", "updateSubscription", "deleteSubscription", "pull", "acknowledge",
                    "modifyAckDeadline", "modifyPushConfig", "detachSubscription",
                    "getSubscriptionIamPolicy", "setSubscriptionIamPolicy",
                    "testSubscriptionIamPermissions" -> new IamOperation(method, subscription);
            case "listSubscriptions" -> new IamOperation(method, project);
            case "seek" -> new IamOperation(method, subscription, JsonNodes.text(body.path("snapshot")));
            case "createSnapshot" -> new IamOperation(method, snapshot,
                    required(JsonNodes.text(body.path("subscription")), "subscription"));
            case "getSnapshot", "updateSnapshot", "deleteSnapshot",
                    "getSnapshotIamPolicy", "setSnapshotIamPolicy", "testSnapshotIamPermissions" ->
                    new IamOperation(method, snapshot);
            case "listSnapshots" -> new IamOperation(method, project);
            case "createSchema", "listSchemas", "validateSchema", "validateMessage" ->
                    new IamOperation(method, project);
            case "getSchema", "listSchemaRevisions", "rollbackSchema", "deleteSchemaRevision", "deleteSchema" ->
                    new IamOperation(method,
                            schema(project + "/schemas/" + required(path.get("schema"), "schema")));
            case "commitSchema" -> new IamOperation(method,
                    schema(project + "/schemas/" + required(path.get("schema"), "schema")),
                    canonical(JsonNodes.text(body.path("schema").path("name"))));
            case "getSchemaIamPolicy", "setSchemaIamPolicy", "testSchemaIamPermissions" ->
                    new IamOperation(method, project + "/schemas/" + required(path.get("schema"), "schema"));
            default -> throw unsupported("REST operation " + method);
        };
    }

    @Override
    public IamOperation grpcOperation(String method, JsonNode request) {
        return switch (method) {
            case "CreateTopic" -> new IamOperation("createTopic", required(JsonNodes.text(request.path("name")), "name"));
            case "GetTopic" -> named("getTopic", request, "topic");
            case "ListTopics" -> named("listTopics", request, "project");
            case "UpdateTopic" -> new IamOperation("updateTopic",
                    required(JsonNodes.text(request.path("topic").path("name")), "topic.name"));
            case "DeleteTopic" -> named("deleteTopic", request, "topic");
            case "Publish" -> named("publish", request, "topic");
            case "ListTopicSubscriptions" -> named("listTopicSubscriptions", request, "topic");
            case "ListTopicSnapshots" -> named("listTopicSnapshots", request, "topic");
            case "DetachSubscription" -> new IamOperation("detachSubscription",
                    required(JsonNodes.text(request.path("subscription")), "subscription"));
            case "CreateSubscription" -> new IamOperation("createSubscription",
                    required(JsonNodes.text(request.path("name")), "name"),
                    required(JsonNodes.text(request.path("topic")), "topic"));
            case "GetSubscription" -> named("getSubscription", request, "subscription");
            case "ListSubscriptions" -> named("listSubscriptions", request, "project");
            case "UpdateSubscription" -> new IamOperation("updateSubscription",
                    required(JsonNodes.text(request.path("subscription").path("name")), "subscription.name"));
            case "DeleteSubscription" -> named("deleteSubscription", request, "subscription");
            case "Pull" -> named("pull", request, "subscription");
            case "Acknowledge" -> named("acknowledge", request, "subscription");
            case "ModifyPushConfig" -> named("modifyPushConfig", request, "subscription");
            case "ModifyAckDeadline" -> named("modifyAckDeadline", request, "subscription");
            case "StreamingPull" -> named("streamingPull", request, "subscription");
            case "CreateSnapshot" -> createSnapshot(JsonNodes.text(request.path("name")),
                    JsonNodes.text(request.path("subscription")));
            case "GetSnapshot" -> named("getSnapshot", request, "snapshot");
            case "ListSnapshots" -> named("listSnapshots", request, "project");
            case "UpdateSnapshot" -> new IamOperation("updateSnapshot",
                    required(JsonNodes.text(request.path("snapshot").path("name")), "snapshot.name"));
            case "DeleteSnapshot" -> named("deleteSnapshot", request, "snapshot");
            case "Seek" -> new IamOperation("seek", required(JsonNodes.text(request.path("subscription")),
                    "subscription"), JsonNodes.text(request.path("snapshot")));
            case "CreateSchema" -> named("createSchema", request, "parent");
            case "ListSchemas" -> named("listSchemas", request, "parent");
            case "ValidateSchema" -> named("validateSchema", request, "parent");
            case "ValidateMessage" -> named("validateMessage", request, "parent");
            case "GetSchema" -> schemaNamed("getSchema", request);
            case "ListSchemaRevisions" -> schemaNamed("listSchemaRevisions", request);
            case "CommitSchema" -> new IamOperation("commitSchema",
                    schema(required(JsonNodes.text(request.path("name")), "name")),
                    canonical(JsonNodes.text(request.path("schema").path("name"))));
            case "RollbackSchema" -> schemaNamed("rollbackSchema", request);
            case "DeleteSchemaRevision" -> schemaNamed("deleteSchemaRevision", request);
            case "DeleteSchema" -> schemaNamed("deleteSchema", request);
            default -> throw unsupported("gRPC operation " + method);
        };
    }

    @Override
    public IamOperation grpcOperation(String method, Message request) {
        return switch (method) {
            case "CreateTopic" -> new IamOperation("createTopic", required(((Topic) request).getName(), "name"));
            case "GetTopic" -> new IamOperation("getTopic", required(((GetTopicRequest) request).getTopic(), "topic"));
            case "ListTopics" -> new IamOperation("listTopics", required(((ListTopicsRequest) request).getProject(), "project"));
            case "UpdateTopic" -> new IamOperation("updateTopic", required(((UpdateTopicRequest) request).getTopic().getName(), "topic.name"));
            case "DeleteTopic" -> new IamOperation("deleteTopic", required(((DeleteTopicRequest) request).getTopic(), "topic"));
            case "Publish" -> new IamOperation("publish", required(((PublishRequest) request).getTopic(), "topic"));
            case "ListTopicSubscriptions" -> new IamOperation("listTopicSubscriptions", required(((ListTopicSubscriptionsRequest) request).getTopic(), "topic"));
            case "ListTopicSnapshots" -> new IamOperation("listTopicSnapshots", required(((ListTopicSnapshotsRequest) request).getTopic(), "topic"));
            case "DetachSubscription" -> new IamOperation("detachSubscription", required(((DetachSubscriptionRequest) request).getSubscription(), "subscription"));
            case "CreateSubscription" -> {
                Subscription subscription = (Subscription) request;
                yield new IamOperation("createSubscription", required(subscription.getName(), "name"), required(subscription.getTopic(), "topic"));
            }
            case "GetSubscription" -> new IamOperation("getSubscription", required(((GetSubscriptionRequest) request).getSubscription(), "subscription"));
            case "ListSubscriptions" -> new IamOperation("listSubscriptions", required(((ListSubscriptionsRequest) request).getProject(), "project"));
            case "UpdateSubscription" -> new IamOperation("updateSubscription", required(((UpdateSubscriptionRequest) request).getSubscription().getName(), "subscription.name"));
            case "DeleteSubscription" -> new IamOperation("deleteSubscription", required(((DeleteSubscriptionRequest) request).getSubscription(), "subscription"));
            case "Pull" -> new IamOperation("pull", required(((PullRequest) request).getSubscription(), "subscription"));
            case "Acknowledge" -> new IamOperation("acknowledge", required(((AcknowledgeRequest) request).getSubscription(), "subscription"));
            case "ModifyPushConfig" -> new IamOperation("modifyPushConfig", required(((ModifyPushConfigRequest) request).getSubscription(), "subscription"));
            case "ModifyAckDeadline" -> new IamOperation("modifyAckDeadline", required(((ModifyAckDeadlineRequest) request).getSubscription(), "subscription"));
            case "StreamingPull" -> new IamOperation("streamingPull", ((StreamingPullRequest) request).getSubscription());
            case "CreateSnapshot" -> createSnapshot(((CreateSnapshotRequest) request).getName(),
                    ((CreateSnapshotRequest) request).getSubscription());
            case "GetSnapshot" -> new IamOperation("getSnapshot", required(((GetSnapshotRequest) request).getSnapshot(), "snapshot"));
            case "ListSnapshots" -> new IamOperation("listSnapshots", required(((ListSnapshotsRequest) request).getProject(), "project"));
            case "UpdateSnapshot" -> new IamOperation("updateSnapshot", required(((UpdateSnapshotRequest) request).getSnapshot().getName(), "snapshot.name"));
            case "DeleteSnapshot" -> new IamOperation("deleteSnapshot", required(((DeleteSnapshotRequest) request).getSnapshot(), "snapshot"));
            case "Seek" -> new IamOperation("seek", required(((SeekRequest) request).getSubscription(), "subscription"), ((SeekRequest) request).getSnapshot());
            case "CreateSchema" -> new IamOperation("createSchema", required(((CreateSchemaRequest) request).getParent(), "parent"));
            case "ListSchemas" -> new IamOperation("listSchemas", required(((ListSchemasRequest) request).getParent(), "parent"));
            case "ValidateSchema" -> new IamOperation("validateSchema", required(((ValidateSchemaRequest) request).getParent(), "parent"));
            case "ValidateMessage" -> new IamOperation("validateMessage", required(((ValidateMessageRequest) request).getParent(), "parent"));
            case "GetSchema" -> new IamOperation("getSchema", schema(required(((GetSchemaRequest) request).getName(), "name")));
            case "ListSchemaRevisions" -> new IamOperation("listSchemaRevisions", schema(required(((ListSchemaRevisionsRequest) request).getName(), "name")));
            case "CommitSchema" -> new IamOperation("commitSchema", schema(required(((CommitSchemaRequest) request).getName(), "name")), canonical(((CommitSchemaRequest) request).getSchema().getName()));
            case "RollbackSchema" -> new IamOperation("rollbackSchema", schema(required(((RollbackSchemaRequest) request).getName(), "name")));
            case "DeleteSchemaRevision" -> new IamOperation("deleteSchemaRevision", schema(required(((DeleteSchemaRevisionRequest) request).getName(), "name")));
            case "DeleteSchema" -> new IamOperation("deleteSchema", schema(required(((DeleteSchemaRequest) request).getName(), "name")));
            default -> throw unsupported("gRPC operation " + method);
        };
    }

    @Override
    public List<IamPermissionCheck> checks(IamOperation operation) {
        if (operation.name().equals("detachSubscription")) {
            String topic = service.getSubscription(operation.resource()).getTopic();
            return List.of(new IamPermissionCheck("pubsub.topics.detachSubscription",
                    requireResource(topic)));
        }
        IamResource target = requireResource(operation.resource());
        String permission = switch (operation.name()) {
            case "createTopic" -> "pubsub.topics.create";
            case "getTopic" -> "pubsub.topics.get";
            case "listTopics" -> "pubsub.topics.list";
            case "updateTopic" -> "pubsub.topics.update";
            case "deleteTopic" -> "pubsub.topics.delete";
            case "publish" -> "pubsub.topics.publish";
            case "listTopicSubscriptions", "listTopicSnapshots" -> "pubsub.topics.get";
            case "createSubscription" -> "pubsub.subscriptions.create";
            case "getSubscription" -> "pubsub.subscriptions.get";
            case "listSubscriptions" -> "pubsub.subscriptions.list";
            case "updateSubscription", "modifyPushConfig" -> "pubsub.subscriptions.update";
            case "deleteSubscription" -> "pubsub.subscriptions.delete";
            case "pull", "acknowledge", "modifyAckDeadline", "streamingPull" ->
                    "pubsub.subscriptions.consume";
            case "createSnapshot" -> "pubsub.snapshots.create";
            case "getSnapshot" -> "pubsub.snapshots.get";
            case "listSnapshots" -> "pubsub.snapshots.list";
            case "updateSnapshot" -> "pubsub.snapshots.update";
            case "deleteSnapshot" -> "pubsub.snapshots.delete";
            case "seek" -> "pubsub.subscriptions.consume";
            case "createSchema" -> "pubsub.schemas.create";
            case "listSchemas" -> "pubsub.schemas.list";
            case "validateSchema", "validateMessage" -> "pubsub.schemas.validate";
            case "getSchema" -> "pubsub.schemas.get";
            case "listSchemaRevisions" -> "pubsub.schemas.listRevisions";
            case "commitSchema" -> "pubsub.schemas.commit";
            case "rollbackSchema" -> "pubsub.schemas.rollback";
            case "deleteSchema", "deleteSchemaRevision" -> "pubsub.schemas.delete";
            case "getTopicIamPolicy", "GetIamPolicy" -> policyPermission(target, "getIamPolicy");
            case "setTopicIamPolicy", "SetIamPolicy" -> policyPermission(target, "setIamPolicy");
            case "getSubscriptionIamPolicy", "getSnapshotIamPolicy", "getSchemaIamPolicy" ->
                    policyPermission(target, "getIamPolicy");
            case "setSubscriptionIamPolicy", "setSnapshotIamPolicy", "setSchemaIamPolicy" ->
                    policyPermission(target, "setIamPolicy");
            case "testTopicIamPermissions", "testSubscriptionIamPermissions",
                    "testSnapshotIamPermissions", "testSchemaIamPermissions", "TestIamPermissions" -> null;
            default -> throw unsupported("operation " + operation.name());
        };
        if (permission == null) {
            return List.of();
        }
        IamResource primaryTarget = switch (operation.name()) {
            case "createSubscription", "createSnapshot" ->
                    IamResource.project(target.projectResource());
            default -> target;
        };
        IamPermissionCheck primary = new IamPermissionCheck(permission, primaryTarget);
        if (operation.name().equals("createSubscription")) {
            return List.of(primary, new IamPermissionCheck("pubsub.topics.attachSubscription",
                    requireResource(operation.relatedResource())));
        }
        if (operation.name().equals("createSnapshot")) {
            return List.of(primary, new IamPermissionCheck("pubsub.subscriptions.consume",
                    requireResource(operation.relatedResource())));
        }
        if (operation.name().equals("commitSchema")) {
            // The revision goes to the schema that the body names, which can be another one than the request names.
            return Stream.concat(Stream.of(target), committed(operation.relatedResource()).stream()).distinct()
                    .map(schema -> new IamPermissionCheck(permission, schema)).toList();
        }
        if (operation.name().equals("seek") && !operation.relatedResource().isEmpty()) {
            return List.of(primary, new IamPermissionCheck("pubsub.snapshots.seek",
                    requireResource(operation.relatedResource())));
        }
        return List.of(primary);
    }

    @Override
    public Optional<IamResource> resource(String name) {
        if (name == null) {
            return Optional.empty();
        }
        String[] parts = name.split("/", -1);
        if (name.matches("projects/[^/]+/schemas/?")) {
            // Pub/Sub refuses the collection and an empty ID as a schema name, whoever the caller is.
            SchemaName.parseWithoutRevision(name);
        }
        if (parts.length != 4 || !parts[0].equals("projects") || parts[1].isBlank()
                || parts[3].isBlank()) {
            return Optional.empty();
        }
        String type = switch (parts[2]) {
            case "topics" -> "Topic";
            case "subscriptions" -> "Subscription";
            case "snapshots" -> "Snapshot";
            case "schemas" -> "Schema";
            default -> null;
        };
        if (type == null) {
            return Optional.empty();
        }
        return Optional.of(IamResource.projectChild(SERVICE, type, name, name));
    }

    @Override
    public IamResource requireResource(String name) {
        if (name != null && name.matches("projects/[^/]+")) {
            return IamResource.project(name);
        }
        return IamAuthorizationAdapter.super.requireResource(name);
    }

    @Override
    public Map<String, Set<String>> roles() {
        return Map.of(
                "roles/pubsub.admin", ADMIN_PERMISSIONS,
                "roles/pubsub.editor", EDITOR_PERMISSIONS,
                "roles/pubsub.viewer", VIEWER_PERMISSIONS,
                "roles/pubsub.publisher", Set.of("pubsub.topics.publish"),
                "roles/pubsub.subscriber", Set.of("pubsub.subscriptions.consume",
                        "pubsub.topics.attachSubscription", "pubsub.snapshots.seek"));
    }

    @Override
    public Map<String, Set<String>> basicRoles() {
        return Map.of("roles/owner", ADMIN_PERMISSIONS,
                "roles/editor", EDITOR_PERMISSIONS,
                "roles/viewer", BASIC_VIEWER_PERMISSIONS);
    }

    // Pub/Sub names a snapshot that the request does not name, in the project of the subscription.
    private static IamOperation createSnapshot(String snapshot, String subscription) {
        String source = required(subscription, "subscription");
        String project = GcpResourceNames.parseProject(source);
        if (snapshot != null && !snapshot.isEmpty()) {
            return new IamOperation("createSnapshot", required(snapshot, "name"), source);
        }
        if (project == null) {
            throw GcpException.invalidArgument("Subscription " + source + " names no project");
        }
        return new IamOperation("createSnapshot", "projects/" + project, source);
    }

    private static IamOperation named(String method, JsonNode request, String field) {
        return new IamOperation(method, required(JsonNodes.text(request.path(field)), field));
    }

    private static IamOperation schemaNamed(String method, JsonNode request) {
        return new IamOperation(method, schema(required(JsonNodes.text(request.path("name")), "name")));
    }

    /** The schema a request names, without the revision: permissions and policies belong to the schema. */
    private static String schema(String name) {
        return SchemaName.parse(name).schema();
    }

    private Optional<IamResource> committed(String name) {
        try {
            return Optional.of(requireResource(schema(name)));
        } catch (GcpException e) {
            // Nothing is committed under a name that cannot be read. The service refuses it with its own text.
            return Optional.empty();
        }
    }

    private String canonical(String name) {
        return projects == null ? name : projects.canonicalResourceName(name);
    }

    private static String required(String value, String field) {
        if (value == null || value.isBlank()) {
            throw GcpException.invalidArgument("Pub/Sub " + field + " is required");
        }
        return value;
    }

    private static String policyPermission(IamResource resource, String action) {
        String kind = switch (resource.type()) {
            case SERVICE + "/Topic" -> "topics";
            case SERVICE + "/Subscription" -> "subscriptions";
            case SERVICE + "/Snapshot" -> "snapshots";
            case SERVICE + "/Schema" -> {
                // Pub/Sub refuses a schema name with a revision before it looks at the caller.
                SchemaName.parseWithoutRevision(resource.name());
                yield "schemas";
            }
            default -> throw GcpException.invalidArgument("Unsupported Pub/Sub policy resource: " + resource.name());
        };
        return "pubsub." + kind + "." + action;
    }

    @SafeVarargs
    private static Set<String> union(Set<String>... sets) {
        HashSet<String> permissions = new HashSet<>();
        for (Set<String> set : sets) {
            permissions.addAll(set);
        }
        return Set.copyOf(permissions);
    }

    private static Set<String> withPermissions(Set<String> permissions, String... extra) {
        HashSet<String> result = new HashSet<>(permissions);
        result.addAll(List.of(extra));
        return Set.copyOf(result);
    }
}
