package io.floci.gcp.services.pubsub;

import com.google.iam.v1.SetIamPolicyRequest;
import com.google.iam.v1.TestIamPermissionsRequest;
import com.google.protobuf.ByteString;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Timestamp;
import com.google.protobuf.util.Timestamps;
import com.google.pubsub.v1.AcknowledgeRequest;
import com.google.pubsub.v1.BigQueryConfig;
import com.google.pubsub.v1.CloudStorageConfig;
import com.google.pubsub.v1.CreateSnapshotRequest;
import com.google.pubsub.v1.ModifyAckDeadlineRequest;
import com.google.pubsub.v1.ModifyPushConfigRequest;
import com.google.pubsub.v1.PublishRequest;
import com.google.pubsub.v1.PubsubMessage;
import com.google.pubsub.v1.PullRequest;
import com.google.pubsub.v1.PushConfig;
import com.google.pubsub.v1.ReceivedMessage;
import com.google.pubsub.v1.SeekRequest;
import com.google.pubsub.v1.Snapshot;
import com.google.pubsub.v1.Subscription;
import com.google.pubsub.v1.Topic;
import com.google.pubsub.v1.UpdateSnapshotRequest;
import com.google.pubsub.v1.UpdateSubscriptionRequest;
import com.google.pubsub.v1.UpdateTopicRequest;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.MediaTypes;
import io.floci.gcp.core.common.PageToken;
import io.floci.gcp.core.common.ProjectRegistry;
import io.floci.gcp.core.common.ProtoJsonBytes;
import io.floci.gcp.core.common.RestFieldNames;
import io.floci.gcp.services.iam.IamPolicyCodec;
import io.floci.gcp.services.iam.IamService;
import io.floci.gcp.services.pubsub.model.StoredSnapshot;
import io.floci.gcp.services.pubsub.model.StoredSubscription;
import io.floci.gcp.services.pubsub.model.StoredTopic;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.math.BigDecimal;
import java.text.ParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Path("/v1/projects/{project}")
@ApplicationScoped
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class PubSubRestController {

    private static final Logger LOG = Logger.getLogger(PubSubRestController.class);
    // TopicMessageStoragePolicy, TopicSchemaSettings and SubscriptionExpiration read both spellings themselves,
    // because their error texts print the name as sent.
    private static final Set<String> READ_AS_SENT = Set.of(
            "google.pubsub.v1.Topic.message_storage_policy", "google.pubsub.v1.Topic.schema_settings",
            "google.pubsub.v1.Subscription.expiration_policy", "google.pubsub.v1.Subscription.retry_policy");

    private final PubSubService service;
    private final IamService iamService;
    private final ProjectRegistry projects;

    PubSubRestController() {
        this.service = null;
        this.iamService = null;
        this.projects = null;
    }

    @Inject
    public PubSubRestController(PubSubService service, IamService iamService, ProjectRegistry projects) {
        this.service = service;
        this.iamService = iamService;
        this.projects = projects;
    }

    @PUT
    @Path("/topics/{topic}")
    public Response createTopic(@PathParam("project") String project,
                                @PathParam("topic") String topicId,
                                Map<String, Object> body) {
        body = jsonNames(body, Topic.getDescriptor());
        String name = topicName(project, topicId);
        LOG.infof("REST create Pub/Sub topic name=%s", name);
        StoredTopic topic = service.createTopic(name, labels(body, "", Topic.getDescriptor()),
                messageRetention(body, "message_retention_duration"),
                TopicMessageStoragePolicy.fromRest(body, ""), schemaSettings(body, ""),
                TopicKmsKey.fromRest(body, ""));
        return Response.ok(topicResponse(topic)).build();
    }

    @GET
    @Path("/topics/{topic}")
    public Response getTopic(@PathParam("project") String project,
                             @PathParam("topic") String topicId) {
        return Response.ok(topicResponse(service.getTopic(topicName(project, topicId)))).build();
    }

    @GET
    @Path("/topics")
    public Response listTopics(@PathParam("project") String project,
                               @QueryParam("pageSize") @DefaultValue("0") int pageSize,
                               @QueryParam("pageToken") String pageToken) {
        PageToken.Page<StoredTopic> page = PageToken.paginate(
                service.listTopics(project), pageSize, pageToken);
        return listResponse("topics", page.items().stream().map(this::topicResponse).toList(),
                page.nextPageToken());
    }

    @PATCH
    @Path("/topics/{topic}")
    public Response updateTopic(@PathParam("project") String project,
                                @PathParam("topic") String topicId,
                                @QueryParam("updateMask") String updateMask,
                                @QueryParam("update_mask") String protoUpdateMask,
                                Map<String, Object> body) {
        body = jsonNames(body, UpdateTopicRequest.getDescriptor());
        Map<String, Object> topicBody = updateResource(body, UpdateTopicRequest.getDescriptor(), "topic");
        StoredTopic topic = service.updateTopic(topicName(project, topicId),
                labels(topicBody, "topic", Topic.getDescriptor()),
                messageRetention(topicBody, "topic.message_retention_duration"),
                TopicMessageStoragePolicy.fromRest(topicBody, "topic"),
                schemaSettings(topicBody, "topic"),
                TopicKmsKey.fromRest(topicBody, "topic"),
                updateMaskPaths(updateMask(body, updateMask, protoUpdateMask)));
        return Response.ok(topicResponse(topic)).build();
    }

    @DELETE
    @Path("/topics/{topic}")
    @Consumes(MediaType.WILDCARD)
    public Response deleteTopic(@PathParam("project") String project,
                                @PathParam("topic") String topicId) {
        service.deleteTopic(topicName(project, topicId));
        return Response.ok(Map.of()).build();
    }

    @POST
    @Path("/topics/{topic}:publish")
    public Response publish(@PathParam("project") String project,
                            @PathParam("topic") String topicId,
                            Map<String, Object> body) {
        List<PubsubMessage> messages = messages(jsonNames(body, PublishRequest.getDescriptor()));
        List<String> ids = service.publishRequest(topicName(project, topicId), messages);
        return Response.ok(Map.of("messageIds", ids)).build();
    }

    @PUT
    @Path("/subscriptions/{subscription}")
    public Response createSubscription(@PathParam("project") String project,
                                       @PathParam("subscription") String subscriptionId,
                                       Map<String, Object> body) {
        body = jsonNames(body, Subscription.getDescriptor());
        String name = subscriptionName(project, subscriptionId);
        String topic = canonical(stringValue(body, "topic"));
        LOG.infof("REST create Pub/Sub subscription name=%s topic=%s", name, topic);
        Map<String, String> labels = labels(body, "", Subscription.getDescriptor());
        Map<String, Object> retryPolicy = SubscriptionRetryPolicy.fromRest(body, "");
        PubSubService.PushOidcToken pushOidcToken = pushOidcToken(body, "push_config");
        CloudStorageConfig cloudStorageConfig = CloudStorageExport.fromRest(body, "");
        service.requireNamesOfNewSubscription(name, topic);
        ResourceLabels.requireValid(labels);
        Map<String, Object> expirationPolicy = SubscriptionExpiration.fromRest(body, "");
        String messageRetention = messageRetention(body, "message_retention_duration");
        // Before the range of the retry policy, which Pub/Sub checks after these.
        SubscriptionExpiration.requireValid(expirationPolicy, messageRetention);
        StoredSubscription subscription = service.createSubscription(
                name,
                topic,
                int32Value(body, "ackDeadlineSeconds", "ack_deadline_seconds"),
                labels,
                booleanValue(body, "retainAckedMessages"),
                messageRetention,
                stringValue(body, "filter"),
                cloudStorageConfig == null ? pushEndpoint(body) : pushEndpointNextToExport(body),
                pushOidcToken,
                pushAttributes(body, "push_config"),
                pushWrapper(body, "push_config"),
                bigQueryConfig(body, "bigquery_config"),
                cloudStorageConfig,
                expirationPolicy,
                SubscriptionRetryPolicy.toStored(retryPolicy),
                canonical(deadLetterTopic(body)),
                maxDeliveryAttempts(body, "dead_letter_policy"),
                booleanValue(body, "enableMessageOrdering"),
                booleanValue(body, "enableExactlyOnceDelivery"));
        return Response.ok(subscriptionResponse(subscription, PushAttributes.ofCreated(subscription))).build();
    }

    @GET
    @Path("/subscriptions/{subscription}")
    public Response getSubscription(@PathParam("project") String project,
                                    @PathParam("subscription") String subscriptionId) {
        return Response.ok(subscriptionResponse(
                service.getSubscription(subscriptionName(project, subscriptionId)))).build();
    }

    @GET
    @Path("/subscriptions")
    public Response listSubscriptions(@PathParam("project") String project,
                                      @QueryParam("pageSize") @DefaultValue("0") int pageSize,
                                      @QueryParam("pageToken") String pageToken) {
        PageToken.Page<StoredSubscription> page = PageToken.paginate(
                service.listSubscriptions(project), pageSize, pageToken);
        return listResponse("subscriptions",
                page.items().stream().map(this::subscriptionResponse).toList(),
                page.nextPageToken());
    }

    @PATCH
    @Path("/subscriptions/{subscription}")
    public Response updateSubscription(@PathParam("project") String project,
                                       @PathParam("subscription") String subscriptionId,
                                       @QueryParam("updateMask") String updateMask,
                                       @QueryParam("update_mask") String protoUpdateMask,
                                       Map<String, Object> body) {
        body = jsonNames(body, UpdateSubscriptionRequest.getDescriptor());
        Map<String, Object> subscriptionBody = updateResource(body, UpdateSubscriptionRequest.getDescriptor(),
                "subscription");
        List<String> maskPaths = updateMaskPaths(updateMask(body, updateMask, protoUpdateMask));
        Map<String, String> labels = labels(subscriptionBody, "subscription", Subscription.getDescriptor());
        Map<String, Object> retryPolicy = SubscriptionRetryPolicy.fromRest(subscriptionBody, "subscription");
        PubSubService.PushOidcToken pushOidcToken = pushOidcToken(subscriptionBody, "subscription.push_config");
        CloudStorageConfig cloudStorageConfig = CloudStorageExport.fromRest(subscriptionBody, "subscription");
        service.requireSubscriptionName(subscriptionName(project, subscriptionId));
        ResourceLabels.requireValid(labels);
        Map<String, String> pushAttributes = pushAttributes(subscriptionBody, "subscription.push_config");
        int maxDeliveryAttempts = maxDeliveryAttempts(subscriptionBody, "subscription.dead_letter_policy");
        SubscriptionRetryPolicy.requireValid(retryPolicy);
        StoredSubscription subscription = service.updateSubscription(
                subscriptionName(project, subscriptionId),
                int32Value(subscriptionBody, "ackDeadlineSeconds", "subscription.ack_deadline_seconds"),
                labels,
                optionalBooleanValue(subscriptionBody, "retainAckedMessages"),
                messageRetention(subscriptionBody, "subscription.message_retention_duration"),
                stringValue(subscriptionBody, "filter"),
                pushEndpoint(subscriptionBody),
                pushOidcToken,
                pushAttributes,
                pushWrapper(subscriptionBody, "subscription.push_config"),
                bigQueryConfig(subscriptionBody, "subscription.bigquery_config"),
                cloudStorageConfig,
                SubscriptionExpiration.fromRest(subscriptionBody, "subscription"),
                retryPolicy,
                canonical(deadLetterTopic(subscriptionBody)),
                maxDeliveryAttempts == 0 ? null : maxDeliveryAttempts,
                optionalBooleanValue(subscriptionBody, "enableExactlyOnceDelivery"),
                maskPaths);
        boolean attributesMasked = PushAttributes.masked(maskPaths);
        return Response.ok(subscriptionResponse(subscription,
                PushAttributes.ofUpdated(attributesMasked, pushAttributes, subscription))).build();
    }

    @DELETE
    @Path("/subscriptions/{subscription}")
    @Consumes(MediaType.WILDCARD)
    public Response deleteSubscription(@PathParam("project") String project,
                                       @PathParam("subscription") String subscriptionId) {
        service.deleteSubscription(subscriptionName(project, subscriptionId));
        return Response.ok(Map.of()).build();
    }

    @POST
    @Path("/subscriptions/{subscription}:pull")
    public Response pull(@PathParam("project") String project,
                         @PathParam("subscription") String subscriptionId,
                         Map<String, Object> body) {
        body = jsonNames(body, PullRequest.getDescriptor());
        List<Map<String, Object>> messages = service.pull(
                        subscriptionName(project, subscriptionId), int32Value(body, "maxMessages", "max_messages"))
                .stream()
                .map(PubSubRestController::receivedMessageResponse)
                .toList();
        return Response.ok(messages.isEmpty() ? Map.of() : Map.of("receivedMessages", messages)).build();
    }

    @POST
    @Path("/subscriptions/{subscription}:acknowledge")
    public Response acknowledge(@PathParam("project") String project,
                                @PathParam("subscription") String subscriptionId,
                                Map<String, Object> body) {
        body = jsonNames(body, AcknowledgeRequest.getDescriptor());
        service.acknowledge(subscriptionName(project, subscriptionId),
                JsonStringList.read(value(body, "ackIds"), "ack_ids"));
        return Response.ok(Map.of()).build();
    }

    @POST
    @Path("/subscriptions/{subscription}:modifyAckDeadline")
    public Response modifyAckDeadline(@PathParam("project") String project,
                                      @PathParam("subscription") String subscriptionId,
                                      Map<String, Object> body) {
        body = jsonNames(body, ModifyAckDeadlineRequest.getDescriptor());
        service.modifyAckDeadline(subscriptionName(project, subscriptionId),
                JsonStringList.read(value(body, "ackIds"), "ack_ids"),
                int32Value(body, "ackDeadlineSeconds", "ack_deadline_seconds"));
        return Response.ok(Map.of()).build();
    }

    @POST
    @Path("/subscriptions/{subscription}:seek")
    public Response seek(@PathParam("project") String project,
                         @PathParam("subscription") String subscriptionId,
                         Map<String, Object> body) {
        RestFieldNames.requireKnown(body, SeekRequest.getDescriptor(), "");
        String time = stringValue(body, "time");
        String snapshot = canonical(stringValue(body, "snapshot"));
        service.seek(subscriptionName(project, subscriptionId),
                snapshot == null || snapshot.isBlank() ? null : snapshot,
                time == null || time.isBlank() ? null : timestamp(time, "time"));
        return Response.ok(Map.of()).build();
    }

    @POST
    @Path("/subscriptions/{subscription}:modifyPushConfig")
    public Response modifyPushConfig(@PathParam("project") String project,
                                     @PathParam("subscription") String subscriptionId,
                                     Map<String, Object> body) {
        body = jsonNames(body, ModifyPushConfigRequest.getDescriptor());
        String endpoint = pushEndpoint(body);
        if (endpoint == null && value(body, "pushConfig") instanceof Map<?, ?>) {
            endpoint = "";
        }
        service.modifyPushConfig(subscriptionName(project, subscriptionId), endpoint,
                pushOidcToken(body, "push_config"), pushAttributes(body, "push_config"),
                pushWrapper(body, "push_config"));
        return Response.ok(Map.of()).build();
    }

    @POST
    @Path("/subscriptions/{subscription}:detach")
    @Consumes(MediaType.WILDCARD)
    public Response detachSubscription(@PathParam("project") String project,
                                       @PathParam("subscription") String subscriptionId) {
        service.detachSubscription(subscriptionName(project, subscriptionId));
        return Response.ok(Map.of()).build();
    }

    // ── Snapshots ──────────────────────────────────────────────────────────────

    @PUT
    @Path("/snapshots/{snapshot}")
    public Response createSnapshot(@PathParam("project") String project,
                                   @PathParam("snapshot") String snapshotId,
                                   Map<String, Object> body) {
        RestFieldNames.requireKnown(body, CreateSnapshotRequest.getDescriptor(), "");
        Map<String, String> labels = snapshotLabels(body, "", CreateSnapshotRequest.getDescriptor());
        String subscription = canonical(stringValue(body, "subscription"));
        return Response.ok(snapshotResponse(service.createSnapshot(snapshotName(project, snapshotId),
                subscription, labels))).build();
    }

    @GET
    @Path("/snapshots/{snapshot}")
    public Response getSnapshot(@PathParam("project") String project,
                                @PathParam("snapshot") String snapshotId) {
        return Response.ok(snapshotResponse(service.getSnapshot(snapshotName(project, snapshotId)))).build();
    }

    @GET
    @Path("/snapshots")
    public Response listSnapshots(@PathParam("project") String project,
                                  @QueryParam("pageSize") @DefaultValue("0") int pageSize,
                                  @QueryParam("pageToken") String pageToken) {
        PageToken.Page<StoredSnapshot> page = PageToken.paginate(service.listSnapshots(project), pageSize, pageToken);
        return listResponse("snapshots", page.items().stream().map(this::snapshotResponse).toList(),
                page.nextPageToken());
    }

    @PATCH
    @Path("/snapshots/{snapshot}")
    public Response updateSnapshot(@PathParam("project") String project,
                                   @PathParam("snapshot") String snapshotId,
                                   @QueryParam("updateMask") String updateMask,
                                   @QueryParam("update_mask") String protoUpdateMask,
                                   Map<String, Object> body) {
        body = jsonNames(body, UpdateSnapshotRequest.getDescriptor());
        Map<String, Object> snapshotBody = updateResource(body, UpdateSnapshotRequest.getDescriptor(), "snapshot");
        String expireTime = stringValue(snapshotBody, "expireTime");
        if (expireTime != null) {
            // It cannot change, but Pub/Sub still refuses a malformed one.
            timestamp(expireTime, "expireTime");
        }
        StoredSnapshot snapshot = service.updateSnapshot(snapshotName(project, snapshotId),
                snapshotLabels(snapshotBody, "snapshot", Snapshot.getDescriptor()),
                PubSubService.protoMaskPaths(updateMaskPaths(updateMask(body, updateMask, protoUpdateMask))));
        return Response.ok(snapshotResponse(snapshot)).build();
    }

    @DELETE
    @Path("/snapshots/{snapshot}")
    @Consumes(MediaType.WILDCARD)
    public Response deleteSnapshot(@PathParam("project") String project,
                                   @PathParam("snapshot") String snapshotId) {
        service.deleteSnapshot(snapshotName(project, snapshotId));
        return Response.ok(Map.of()).build();
    }

    @GET
    @Path("/topics/{topic}/snapshots")
    public Response listTopicSnapshots(@PathParam("project") String project,
                                       @PathParam("topic") String topicId,
                                       @QueryParam("pageSize") @DefaultValue("0") int pageSize,
                                       @QueryParam("pageToken") String pageToken) {
        PageToken.Page<String> page = PageToken.paginate(
                service.listTopicSnapshots(topicName(project, topicId)), pageSize, pageToken);
        return listResponse("snapshots", page.items(), page.nextPageToken());
    }

    @GET
    @Path("/topics/{topic}/subscriptions")
    public Response listTopicSubscriptions(@PathParam("project") String project,
                                           @PathParam("topic") String topicId,
                                           @QueryParam("pageSize") @DefaultValue("0") int pageSize,
                                           @QueryParam("pageToken") String pageToken) {
        PageToken.Page<String> page = PageToken.paginate(
                service.listTopicSubscriptions(topicName(project, topicId)), pageSize, pageToken);
        return listResponse("subscriptions", page.items(), page.nextPageToken());
    }

    // ── IAM policies (google.iam.v1.IAMPolicy mixin) ───────────────────────────
    // More-literal templates win over /topics/{topic} etc. during JAX-RS sorting,
    // the same mechanism the :publish and :pull routes rely on.

    @GET
    @Path("/topics/{topic}:getIamPolicy")
    public Response getTopicIamPolicy(@PathParam("project") String project,
                                      @PathParam("topic") String topicId) {
        return Response.ok(iamService.getPolicy(topicName(project, topicId))).build();
    }

    @POST
    @Path("/topics/{topic}:setIamPolicy")
    public Response setTopicIamPolicy(@PathParam("project") String project,
                                      @PathParam("topic") String topicId,
                                      Map<String, Object> body) {
        return setIamPolicy(topicName(project, topicId), body);
    }

    @POST
    @Path("/topics/{topic}:testIamPermissions")
    public Response testTopicIamPermissions(@PathParam("project") String project,
                                            @PathParam("topic") String topicId,
                                            Map<String, Object> body) {
        return testIamPermissions(topicName(project, topicId), body);
    }

    @GET
    @Path("/subscriptions/{subscription}:getIamPolicy")
    public Response getSubscriptionIamPolicy(@PathParam("project") String project,
                                             @PathParam("subscription") String subscriptionId) {
        return Response.ok(iamService.getPolicy(subscriptionName(project, subscriptionId))).build();
    }

    @POST
    @Path("/subscriptions/{subscription}:setIamPolicy")
    public Response setSubscriptionIamPolicy(@PathParam("project") String project,
                                             @PathParam("subscription") String subscriptionId,
                                             Map<String, Object> body) {
        return setIamPolicy(subscriptionName(project, subscriptionId), body);
    }

    @POST
    @Path("/subscriptions/{subscription}:testIamPermissions")
    public Response testSubscriptionIamPermissions(@PathParam("project") String project,
                                                   @PathParam("subscription") String subscriptionId,
                                                   Map<String, Object> body) {
        return testIamPermissions(subscriptionName(project, subscriptionId), body);
    }

    @GET
    @Path("/snapshots/{snapshot}:getIamPolicy")
    public Response getSnapshotIamPolicy(@PathParam("project") String project,
                                         @PathParam("snapshot") String snapshotId) {
        return Response.ok(iamService.getPolicy(snapshotName(project, snapshotId))).build();
    }

    @POST
    @Path("/snapshots/{snapshot}:setIamPolicy")
    public Response setSnapshotIamPolicy(@PathParam("project") String project,
                                         @PathParam("snapshot") String snapshotId,
                                         Map<String, Object> body) {
        return setIamPolicy(snapshotName(project, snapshotId), body);
    }

    @POST
    @Path("/snapshots/{snapshot}:testIamPermissions")
    public Response testSnapshotIamPermissions(@PathParam("project") String project,
                                               @PathParam("snapshot") String snapshotId,
                                               Map<String, Object> body) {
        return testIamPermissions(snapshotName(project, snapshotId), body);
    }

    @SuppressWarnings("unchecked")
    private Response setIamPolicy(String resource, Map<String, Object> body) {
        LOG.infof("REST setIamPolicy resource=%s", resource);
        RestFieldNames.requireKnown(body, SetIamPolicyRequest.getDescriptor(), "");
        Map<String, Object> policyMap = body != null ? (Map<String, Object>) body.get("policy") : null;
        return Response.ok(iamService.setPolicy(resource, IamPolicyCodec.fromJsonMap(policyMap))).build();
    }

    private Response testIamPermissions(String resource, Map<String, Object> body) {
        RestFieldNames.requireKnown(body, TestIamPermissionsRequest.getDescriptor(), "");
        List<String> granted = iamService.testPermissions(resource,
                JsonStringList.read(value(body, "permissions"), "permissions"));
        return Response.ok(Map.of("permissions", granted)).build();
    }

    private static String topicName(String project, String topicId) {
        return "projects/" + project + "/topics/" + topicId;
    }

    private static String snapshotName(String project, String snapshotId) {
        return "projects/" + project + "/snapshots/" + snapshotId;
    }

    private static String subscriptionName(String project, String subscriptionId) {
        return "projects/" + project + "/subscriptions/" + subscriptionId;
    }

    private Map<String, Object> snapshotResponse(StoredSnapshot snapshot) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("name", snapshot.getName());
        response.put("topic", service.servedTopic(snapshot));
        if (snapshot.getExpireTime() != null) {
            response.put("expireTime", snapshot.getExpireTime());
        }
        if (snapshot.getLabels() != null && !snapshot.getLabels().isEmpty()) {
            response.put("labels", snapshot.getLabels());
        }
        return response;
    }

    private static Timestamp timestamp(String value, String field) {
        try {
            return Timestamps.parse(value);
        } catch (ParseException e) {
            throw GcpException.invalidArgument("Invalid " + field + ": " + value);
        }
    }

    // Pub/Sub leaves an empty list out of the answer.
    static Response listResponse(String field, List<?> items, String nextPageToken) {
        Map<String, Object> response = new LinkedHashMap<>();
        if (!items.isEmpty()) {
            response.put(field, items);
        }
        if (nextPageToken != null) {
            response.put("nextPageToken", nextPageToken);
        }
        return Response.ok(response).build();
    }

    private Map<String, Object> topicResponse(StoredTopic topic) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("name", topic.getName());
        if (topic.getLabels() != null) {
            response.put("labels", topic.getLabels());
        }
        if (topic.getMessageRetentionDuration() != null) {
            response.put("messageRetentionDuration", topic.getMessageRetentionDuration());
        }
        if (topic.getMessageStoragePolicy() != null) {
            response.put("messageStoragePolicy", topic.getMessageStoragePolicy());
        }
        TopicSchemaSettings.Values schemaSettings = service.shownSchemaSettings(topic);
        if (schemaSettings != null) {
            response.put("schemaSettings", TopicSchemaSettings.toRest(schemaSettings));
        }
        if (topic.getKmsKeyName() != null) {
            response.put("kmsKeyName", topic.getKmsKeyName());
        }
        return response;
    }

    private Map<String, Object> subscriptionResponse(StoredSubscription subscription) {
        return subscriptionResponse(subscription, null);
    }

    private Map<String, Object> subscriptionResponse(StoredSubscription subscription,
            Map<String, String> pushAttributes) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("name", subscription.getName());
        response.put("topic", service.servedTopic(subscription));
        response.put("ackDeadlineSeconds", subscription.getAckDeadlineSeconds());
        response.put("retainAckedMessages", subscription.isRetainAckedMessages());
        response.put("enableMessageOrdering", subscription.isEnableMessageOrdering());
        response.put("enableExactlyOnceDelivery", subscription.isEnableExactlyOnceDelivery());
        response.put("detached", subscription.isDetached());
        if (subscription.getLabels() != null) {
            response.put("labels", subscription.getLabels());
        }
        response.put("messageRetentionDuration", MessageRetention.ofSubscription(
                subscription.getMessageRetentionDuration(), subscription.getExpirationPolicy()));
        if (subscription.getFilter() != null) {
            response.put("filter", subscription.getFilter());
        }
        if (subscription.hasPushEndpoint()) {
            Map<String, Object> pushConfig = new LinkedHashMap<>();
            pushConfig.put("pushEndpoint", subscription.getPushEndpoint());
            if (subscription.getPushOidcServiceAccountEmail() != null) {
                Map<String, Object> oidcToken = new LinkedHashMap<>();
                oidcToken.put("serviceAccountEmail", subscription.getPushOidcServiceAccountEmail());
                if (subscription.getPushOidcAudience() != null) {
                    oidcToken.put("audience", subscription.getPushOidcAudience());
                }
                pushConfig.put("oidcToken", oidcToken);
            }
            addAttributesAndWrapper(pushConfig, pushAttributes, subscription);
            response.put("pushConfig", pushConfig);
        } else if (subscription.getBigQueryConfig() == null) {
            Map<String, Object> pushConfig = new LinkedHashMap<>();
            addAttributesAndWrapper(pushConfig, pushAttributes, subscription);
            response.put("pushConfig", pushConfig);
        }
        String subscriptionState = "ACTIVE";
        if (subscription.getBigQueryConfig() != null) {
            // The state is the service's, never one a client sent.
            BigQueryConfig.State state = service.bigQueryState(subscription);
            Map<String, Object> bigQueryConfig = new LinkedHashMap<>(
                    BigQueryExportConfig.fromRest(subscription.getBigQueryConfig()).toStored());
            bigQueryConfig.put("state", state.name());
            response.put("bigqueryConfig", bigQueryConfig);
            if (state != BigQueryConfig.State.ACTIVE) {
                subscriptionState = "RESOURCE_ERROR";
            }
        }
        if (subscription.getCloudStorageConfig() != null) {
            CloudStorageConfig.State state = service.cloudStorageState(subscription);
            Map<String, Object> cloudStorageConfig = new LinkedHashMap<>(subscription.getCloudStorageConfig());
            cloudStorageConfig.put("state", state.name());
            response.put("cloudStorageConfig", cloudStorageConfig);
            if (state != CloudStorageConfig.State.ACTIVE) {
                subscriptionState = "RESOURCE_ERROR";
            }
        }
        response.put("expirationPolicy", SubscriptionExpiration.served(subscription.getExpirationPolicy()));
        if (subscription.getRetryPolicy() != null) {
            response.put("retryPolicy", SubscriptionRetryPolicy.served(subscription.getRetryPolicy()));
        }
        if (subscription.getDeadLetterTopic() != null) {
            response.put("deadLetterPolicy", Map.of(
                    "deadLetterTopic", subscription.getDeadLetterTopic(),
                    "maxDeliveryAttempts", subscription.getMaxDeliveryAttempts()));
        }
        String topicRetention = service.topicMessageRetention(subscription);
        if (topicRetention != null) {
            response.put("topicMessageRetentionDuration", topicRetention);
        }
        response.put("state", subscriptionState);
        return response;
    }

    private static Map<String, Object> receivedMessageResponse(ReceivedMessage received) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("ackId", received.getAckId());
        response.put("message", messageResponse(received.getMessage()));
        if (received.getDeliveryAttempt() > 0) {
            response.put("deliveryAttempt", received.getDeliveryAttempt());
        }
        return response;
    }

    private static Map<String, Object> messageResponse(PubsubMessage message) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("messageId", message.getMessageId());
        response.put("data", Base64.getEncoder().encodeToString(message.getData().toByteArray()));
        if (!message.getAttributesMap().isEmpty()) {
            response.put("attributes", message.getAttributesMap());
        }
        if (!message.getOrderingKey().isEmpty()) {
            response.put("orderingKey", message.getOrderingKey());
        }
        return response;
    }

    private static List<PubsubMessage> messages(Map<String, Object> body) {
        Object raw = value(body, "messages");
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<PubsubMessage> messages = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i) instanceof Map<?, ?> map) {
                PubsubMessage.Builder builder = PubsubMessage.newBuilder();
                String data = stringValue(map, "data");
                if (data != null) {
                    builder.setData(ByteString.copyFrom(ProtoJsonBytes.decode(data, "messages[" + i + "].data")));
                }
                builder.putAllAttributes(messageAttributes(map));
                String orderingKey = stringValue(map, "orderingKey");
                if (orderingKey != null) {
                    builder.setOrderingKey(orderingKey);
                }
                messages.add(builder.build());
            }
        }
        return messages;
    }

    // Pub/Sub reads a null attribute value as an empty string.
    private static Map<String, String> messageAttributes(Map<?, ?> message) {
        Map<String, String> attributes = new LinkedHashMap<>();
        if (value(message, "attributes") instanceof Map<?, ?> raw) {
            for (Map.Entry<?, ?> entry : raw.entrySet()) {
                attributes.put(String.valueOf(entry.getKey()),
                        entry.getValue() == null ? "" : entry.getValue().toString());
            }
        }
        return attributes;
    }

    private static List<String> updateMaskPaths(String updateMask) {
        if (updateMask == null || updateMask.isBlank()) {
            return List.of();
        }
        return java.util.Arrays.stream(updateMask.split(","))
                .map(String::trim)
                .filter(path -> !path.isEmpty())
                .toList();
    }

    // Pub/Sub applies every mask of a request, the ones in the query and the one in the body.
    private static String updateMask(Map<String, Object> body, String jsonQueryMask, String protoQueryMask) {
        List<String> masks = new ArrayList<>();
        for (String mask : new String[] {jsonQueryMask, protoQueryMask, stringValue(body, "updateMask")}) {
            if (mask != null && !mask.isBlank()) {
                masks.add(mask);
            }
        }
        return String.join(",", masks);
    }

    /** The resource in the body of an update, empty without one. A field of the resource beside it is refused. */
    private static Map<String, Object> updateResource(Map<String, Object> body, Descriptor request, String name) {
        Object sent = value(body, name);
        if (sent != null) {
            RestMessage.fields(sent, name, "", request.findFieldByName(name));
        }
        Map<String, Object> resource = objectMap(body, name);
        return resource == null ? Map.of() : resource;
    }

    private static String pushEndpoint(Map<String, Object> body) {
        Map<String, Object> pushConfig = objectMap(body, "pushConfig");
        return pushConfig == null ? null : stringValue(pushConfig, "pushEndpoint");
    }

    // Pub/Sub refuses any push config next to a Cloud Storage config, so one without an endpoint is not null here.
    private static String pushEndpointNextToExport(Map<String, Object> body) {
        String endpoint = pushEndpoint(body);
        return endpoint == null && value(body, "pushConfig") != null ? "" : endpoint;
    }

    private static Map<String, String> pushAttributes(Map<String, Object> body, String pushConfigPath) {
        Map<String, Object> pushConfig = objectMap(body, "pushConfig");
        return pushConfig == null ? null : PushAttributes.fromJson(pushConfig.get("attributes"), pushConfigPath);
    }

    private static Map<String, Object> pushWrapper(Map<String, Object> body, String pushConfigPath) {
        return PushWrapper.fromRest(objectMap(body, "pushConfig"), pushConfigPath);
    }

    private static void addAttributesAndWrapper(Map<String, Object> pushConfig, Map<String, String> pushAttributes,
            StoredSubscription subscription) {
        if (pushAttributes != null) {
            pushConfig.put("attributes", pushAttributes);
        }
        if (subscription.getPushWrapper() != null) {
            pushConfig.putAll(subscription.getPushWrapper());
        }
    }

    private static PubSubService.PushOidcToken pushOidcToken(Map<String, Object> body, String pushConfigPath) {
        Map<String, Object> pushConfig = objectMap(body, "pushConfig");
        Object raw = pushConfig == null ? null : pushConfig.get("oidcToken");
        if (raw == null) {
            return null;
        }
        String path = pushConfigPath + ".oidc_token";
        Map<?, ?> token = RestMessage.fields(raw, "oidcToken", pushConfigPath,
                PushConfig.getDescriptor().findFieldByName("oidc_token"));
        for (Map.Entry<?, ?> entry : token.entrySet()) {
            switch (String.valueOf(entry.getKey())) {
                case "serviceAccountEmail" -> BigQueryExportConfig.requireString(
                        entry.getValue(), path, "serviceAccountEmail", "service_account_email");
                case "audience" -> BigQueryExportConfig.requireString(entry.getValue(), path, "audience", "audience");
                default -> throw RestMessage.unknownName(entry.getKey(), path);
            }
        }
        return PubSubService.PushOidcToken.of(
                (String) token.get("serviceAccountEmail"), (String) token.get("audience"));
    }

    // A request's config is read strictly, so a value of the wrong JSON type is refused instead of coerced.
    private static Map<String, Object> bigQueryConfig(Map<String, Object> body, String configPath) {
        Map<String, Object> config = objectMap(body, "bigqueryConfig");
        if (config == null) {
            return value(body, "bigqueryConfig") instanceof Map<?, ?> ? Map.of() : null;
        }
        BigQueryExportConfig.requireRestTypes(config, configPath);
        return config;
    }

    private static int maxDeliveryAttempts(Map<String, Object> body, String policyPath) {
        Map<String, Object> deadLetterPolicy = objectMap(body, "deadLetterPolicy");
        return deadLetterPolicy == null ? 0
                : int32Value(deadLetterPolicy, "maxDeliveryAttempts", policyPath + ".max_delivery_attempts");
    }

    private static Map<String, Object> jsonNames(Map<String, Object> body, Descriptor type) {
        RestFieldNames.requireKnown(body, type, "");
        return RestFieldNames.toJsonNames(body, type, READ_AS_SENT);
    }

    private TopicSchemaSettings.Values schemaSettings(Map<?, ?> topic, String topicPath) {
        TopicSchemaSettings.Values sent = TopicSchemaSettings.fromRest(topic, topicPath);
        return sent == null ? null : new TopicSchemaSettings.Values(
                canonical(sent.schema()), sent.encoding(), sent.firstRevisionId(), sent.lastRevisionId());
    }

    private String canonical(String resource) {
        return projects == null ? resource : projects.canonicalResourceName(resource);
    }

    // Null without a policy. A policy without a topic gives an empty name, which the service refuses.
    private static String deadLetterTopic(Map<String, Object> body) {
        if (!(value(body, "deadLetterPolicy") instanceof Map<?, ?> deadLetterPolicy)) {
            return null;
        }
        String topic = stringValue(deadLetterPolicy, "deadLetterTopic");
        return topic == null ? "" : topic;
    }

    // Pub/Sub ignores a null label of a topic or a subscription. For a snapshot it is an empty value.
    private static Map<String, String> labels(Map<?, ?> body, String path, Descriptor message) {
        return JsonStringMap.readWithoutNulls(value(body, "labels"), path, "labels", message);
    }

    private static Map<String, String> snapshotLabels(Map<?, ?> body, String path, Descriptor message) {
        return JsonStringMap.read(value(body, "labels"), path, "labels", message);
    }

    private static Map<String, Object> objectMap(Map<String, Object> body, String key) {
        Object raw = value(body, key);
        if (!(raw instanceof Map<?, ?> map) || map.isEmpty()) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (entry.getKey() != null) {
                out.put(entry.getKey().toString(), entry.getValue());
            }
        }
        return out;
    }

    private static String messageRetention(Map<?, ?> body, String path) {
        return RestDuration.read(value(body, "messageRetentionDuration"), path, "messageRetentionDuration");
    }

    private static String stringValue(Map<?, ?> body, String key) {
        Object value = value(body, key);
        return value == null ? null : value.toString();
    }

    // proto3 JSON: a missing or null int32 is 0, a numeric string or an integral float is accepted,
    // anything else is rejected the way GCP does ("Invalid value at 'field' (TYPE_INT32), literal").
    private static int int32Value(Map<String, Object> body, String key, String protoField) {
        Object value = value(body, key);
        if (value == null) {
            return 0;
        }
        try {
            if (!(value instanceof Number) && !(value instanceof String)) {
                throw new NumberFormatException();
            }
            return new BigDecimal(value.toString()).intValueExact();
        } catch (NumberFormatException | ArithmeticException e) {
            String literal = value instanceof String ? "\"" + value + "\"" : String.valueOf(value);
            throw GcpException.invalidArgument("Invalid value at '" + protoField + "' (TYPE_INT32), " + literal);
        }
    }

    private static boolean booleanValue(Map<String, Object> body, String key) {
        return Boolean.TRUE.equals(value(body, key));
    }

    private static Boolean optionalBooleanValue(Map<String, Object> body, String key) {
        Object value = value(body, key);
        return value instanceof Boolean bool ? bool : null;
    }

    private static Object value(Map<?, ?> body, String key) {
        return body == null ? null : body.get(key);
    }
}
