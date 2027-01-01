package io.floci.gcp.services.pubsub;

import com.google.protobuf.Empty;
import com.google.protobuf.FieldMask;
import com.google.protobuf.util.Durations;
import com.google.pubsub.v1.DeleteTopicRequest;
import com.google.pubsub.v1.DetachSubscriptionRequest;
import com.google.pubsub.v1.DetachSubscriptionResponse;
import com.google.pubsub.v1.GetTopicRequest;
import com.google.pubsub.v1.ListTopicSnapshotsRequest;
import com.google.pubsub.v1.ListTopicSnapshotsResponse;
import com.google.pubsub.v1.ListTopicSubscriptionsRequest;
import com.google.pubsub.v1.ListTopicSubscriptionsResponse;
import com.google.pubsub.v1.ListTopicsRequest;
import com.google.pubsub.v1.ListTopicsResponse;
import com.google.pubsub.v1.MessageStoragePolicy;
import com.google.pubsub.v1.PublishRequest;
import com.google.pubsub.v1.PublishResponse;
import com.google.pubsub.v1.PublisherGrpc;
import com.google.pubsub.v1.Topic;
import com.google.pubsub.v1.UpdateTopicRequest;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.GcpGrpcController;
import io.floci.gcp.core.common.GcpResourceNames;
import io.floci.gcp.core.common.PageToken;
import io.floci.gcp.services.pubsub.model.StoredTopic;
import io.grpc.stub.StreamObserver;
import org.jboss.logging.Logger;

import java.text.ParseException;
import java.util.List;

public class PubSubPublisherController extends PublisherGrpc.PublisherImplBase {

    private static final Logger LOG = Logger.getLogger(PubSubPublisherController.class);
    // Pub/Sub's limit on the serialized size of a PublishRequest.
    private static final int MAX_PUBLISH_REQUEST_BYTES = 10_000_000;

    private final PubSubService service;

    PubSubPublisherController(PubSubService service) {
        this.service = service;
    }

    @Override
    public void createTopic(Topic request, StreamObserver<Topic> responseObserver) {
        LOG.infof("createTopic name=%s", request.getName());
        try {
            PubSubResourceName.TOPIC.requireValid(request.getName());
            ResourceLabels.requireValid(request.getLabelsMap());
            TopicKmsKey.requireValid(request.getKmsKeyName());
            if (request.hasMessageRetentionDuration()) {
                MessageRetention.requireInRange(request.getMessageRetentionDuration());
            }
            StoredTopic stored = service.createTopic(request.getName(), request.getLabelsMap(),
                    request.hasMessageRetentionDuration()
                            ? Durations.toString(request.getMessageRetentionDuration()) : null,
                    TopicMessageStoragePolicy.toStored(request), TopicSchemaSettings.fromProto(request),
                    request.getKmsKeyName());
            responseObserver.onNext(buildTopic(stored));
            responseObserver.onCompleted();
        } catch (Exception e) {
            LOG.warnf("createTopic failed: %s", e.getMessage());
            GcpGrpcController.grpcError(responseObserver, e);
        }
    }

    @Override
    public void getTopic(GetTopicRequest request, StreamObserver<Topic> responseObserver) {
        LOG.debugf("getTopic name=%s", request.getTopic());
        try {
            StoredTopic stored = service.getTopic(request.getTopic());
            responseObserver.onNext(buildTopic(stored));
            responseObserver.onCompleted();
        } catch (Exception e) {
            LOG.warnf("getTopic failed: %s", e.getMessage());
            GcpGrpcController.grpcError(responseObserver, e);
        }
    }

    @Override
    public void listTopics(ListTopicsRequest request, StreamObserver<ListTopicsResponse> responseObserver) {
        LOG.debugf("listTopics project=%s", request.getProject());
        try {
            String project = GcpResourceNames.projectIdOf(request.getProject());
            List<StoredTopic> all = service.listTopics(project);
            PageToken.Page<StoredTopic> page = PageToken.paginate(all,
                    request.getPageSize(), request.getPageToken());
            ListTopicsResponse.Builder response = ListTopicsResponse.newBuilder();
            for (StoredTopic t : page.items()) {
                response.addTopics(buildTopic(t));
            }
            if (page.nextPageToken() != null) {
                response.setNextPageToken(page.nextPageToken());
            }
            responseObserver.onNext(response.build());
            responseObserver.onCompleted();
        } catch (Exception e) {
            LOG.warnf("listTopics failed: %s", e.getMessage());
            GcpGrpcController.grpcError(responseObserver, e);
        }
    }

    @Override
    public void deleteTopic(DeleteTopicRequest request, StreamObserver<Empty> responseObserver) {
        LOG.infof("deleteTopic name=%s", request.getTopic());
        try {
            service.deleteTopic(request.getTopic());
            responseObserver.onNext(Empty.getDefaultInstance());
            responseObserver.onCompleted();
        } catch (Exception e) {
            LOG.warnf("deleteTopic failed: %s", e.getMessage());
            GcpGrpcController.grpcError(responseObserver, e);
        }
    }

    @Override
    public void publish(PublishRequest request, StreamObserver<PublishResponse> responseObserver) {
        LOG.infof("publish topic=%s count=%d", request.getTopic(), request.getMessagesCount());
        if (service.hasSchemaSettings(request.getTopic())) {
            // Checking the messages against the revisions of the schema can take long.
            GcpGrpcController.respondBlocking(responseObserver, () -> publish(request));
            return;
        }
        try {
            responseObserver.onNext(publish(request));
            responseObserver.onCompleted();
        } catch (Exception e) {
            GcpGrpcController.grpcError(responseObserver, e);
        }
    }

    private PublishResponse publish(PublishRequest request) {
        try {
            int requestSize = request.getSerializedSize();
            if (requestSize > MAX_PUBLISH_REQUEST_BYTES) {
                // Pub/Sub reports a missing topic before the size.
                service.getTopic(request.getTopic());
                throw GcpException.invalidArgument("The value for request_size is too large. You passed "
                        + requestSize + " in the request, but the maximum value is "
                        + MAX_PUBLISH_REQUEST_BYTES + ".");
            }
            List<String> ids = service.publishRequest(request.getTopic(), request.getMessagesList());
            return PublishResponse.newBuilder().addAllMessageIds(ids).build();
        } catch (GcpException e) {
            LOG.warnf("publish failed: %s", e.getMessage());
            throw e;
        }
    }

    @Override
    public void updateTopic(UpdateTopicRequest request, StreamObserver<Topic> responseObserver) {
        LOG.infof("updateTopic name=%s", request.getTopic().getName());
        try {
            FieldMask mask = request.hasUpdateMask() ? request.getUpdateMask() : FieldMask.getDefaultInstance();
            StoredTopic stored = service.updateTopic(request.getTopic().getName(), request.getTopic(), mask);
            responseObserver.onNext(buildTopic(stored));
            responseObserver.onCompleted();
        } catch (Exception e) {
            LOG.warnf("updateTopic failed: %s", e.getMessage());
            GcpGrpcController.grpcError(responseObserver, e);
        }
    }

    @Override
    public void listTopicSubscriptions(ListTopicSubscriptionsRequest request,
            StreamObserver<ListTopicSubscriptionsResponse> responseObserver) {
        LOG.debugf("listTopicSubscriptions topic=%s", request.getTopic());
        try {
            List<String> names = service.listTopicSubscriptions(request.getTopic());
            responseObserver.onNext(ListTopicSubscriptionsResponse.newBuilder()
                    .addAllSubscriptions(names).build());
            responseObserver.onCompleted();
        } catch (Exception e) {
            LOG.warnf("listTopicSubscriptions failed: %s", e.getMessage());
            GcpGrpcController.grpcError(responseObserver, e);
        }
    }

    @Override
    public void listTopicSnapshots(ListTopicSnapshotsRequest request,
            StreamObserver<ListTopicSnapshotsResponse> responseObserver) {
        LOG.debugf("listTopicSnapshots topic=%s", request.getTopic());
        try {
            PageToken.Page<String> page = PageToken.paginate(service.listTopicSnapshots(request.getTopic()),
                    request.getPageSize(), request.getPageToken());
            ListTopicSnapshotsResponse.Builder response = ListTopicSnapshotsResponse.newBuilder()
                    .addAllSnapshots(page.items());
            if (page.nextPageToken() != null) {
                response.setNextPageToken(page.nextPageToken());
            }
            responseObserver.onNext(response.build());
            responseObserver.onCompleted();
        } catch (Exception e) {
            LOG.warnf("listTopicSnapshots failed: %s", e.getMessage());
            GcpGrpcController.grpcError(responseObserver, e);
        }
    }

    @Override
    public void detachSubscription(DetachSubscriptionRequest request,
            StreamObserver<DetachSubscriptionResponse> responseObserver) {
        LOG.infof("detachSubscription subscription=%s", request.getSubscription());
        try {
            service.detachSubscription(request.getSubscription());
            responseObserver.onNext(DetachSubscriptionResponse.getDefaultInstance());
            responseObserver.onCompleted();
        } catch (Exception e) {
            LOG.warnf("detachSubscription failed: %s", e.getMessage());
            GcpGrpcController.grpcError(responseObserver, e);
        }
    }

    private Topic buildTopic(StoredTopic stored) {
        Topic.Builder builder = Topic.newBuilder().setName(stored.getName());
        if (stored.getLabels() != null) {
            builder.putAllLabels(stored.getLabels());
        }
        if (stored.getMessageRetentionDuration() != null) {
            try {
                builder.setMessageRetentionDuration(Durations.parse(stored.getMessageRetentionDuration()));
            } catch (ParseException e) {
                LOG.debugf(e, "Ignoring invalid message retention duration for topic %s: %s",
                        stored.getName(), stored.getMessageRetentionDuration());
            }
        }
        MessageStoragePolicy storagePolicy = TopicMessageStoragePolicy.toProto(stored.getMessageStoragePolicy());
        if (storagePolicy != null) {
            builder.setMessageStoragePolicy(storagePolicy);
        }
        TopicSchemaSettings.Values schemaSettings = service.shownSchemaSettings(stored);
        if (schemaSettings != null) {
            builder.setSchemaSettings(TopicSchemaSettings.toProto(schemaSettings));
        }
        if (stored.getKmsKeyName() != null) {
            builder.setKmsKeyName(stored.getKmsKeyName());
        }
        return builder.build();
    }

}
