package io.floci.gcp.services.pubsub;

import com.google.protobuf.ByteString;
import com.google.pubsub.v1.DeleteSubscriptionRequest;
import com.google.pubsub.v1.DeleteTopicRequest;
import com.google.pubsub.v1.PublishRequest;
import com.google.pubsub.v1.PublishResponse;
import com.google.pubsub.v1.PublisherGrpc;
import com.google.pubsub.v1.PubsubMessage;
import com.google.pubsub.v1.PullRequest;
import com.google.pubsub.v1.PullResponse;
import com.google.pubsub.v1.SubscriberGrpc;
import com.google.pubsub.v1.Subscription;
import com.google.pubsub.v1.Topic;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class PubSubLargeMessageIntegrationTest {

    private static final String TOPIC = "projects/pubsub-large-message/topics/large";
    private static final String SUBSCRIPTION = "projects/pubsub-large-message/subscriptions/large";
    private static final int MAX_PUBLISH_REQUEST_BYTES = 10_000_000;

    @TestHTTPResource
    URI endpoint;

    private ManagedChannel channel;
    private PublisherGrpc.PublisherBlockingStub publisher;
    private SubscriberGrpc.SubscriberBlockingStub subscriber;

    @BeforeEach
    void createTopicAndSubscription() {
        channel = ManagedChannelBuilder.forAddress(endpoint.getHost(), endpoint.getPort()).usePlaintext()
                .maxInboundMessageSize(20 * 1024 * 1024).build();
        publisher = PublisherGrpc.newBlockingStub(channel).withDeadlineAfter(30, TimeUnit.SECONDS);
        subscriber = SubscriberGrpc.newBlockingStub(channel).withDeadlineAfter(30, TimeUnit.SECONDS);
        publisher.createTopic(Topic.newBuilder().setName(TOPIC).build());
        subscriber.createSubscription(Subscription.newBuilder().setName(SUBSCRIPTION).setTopic(TOPIC).build());
    }

    @AfterEach
    void deleteTopicAndSubscription() throws InterruptedException {
        try {
            subscriber.deleteSubscription(DeleteSubscriptionRequest.newBuilder().setSubscription(SUBSCRIPTION).build());
            publisher.deleteTopic(DeleteTopicRequest.newBuilder().setTopic(TOPIC).build());
        } finally {
            channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void nineMegabyteMessageIsPublishedAndPulledOverGrpc() {
        ByteString data = ByteString.copyFrom(new byte[9_000_000]);

        publisher.publish(PublishRequest.newBuilder().setTopic(TOPIC)
                .addMessages(PubsubMessage.newBuilder().setData(data)).build());

        PullResponse pulled = subscriber.pull(PullRequest.newBuilder()
                .setSubscription(SUBSCRIPTION).setMaxMessages(1).build());
        assertEquals(1, pulled.getReceivedMessagesCount());
        assertEquals(data, pulled.getReceivedMessages(0).getMessage().getData());
    }

    @Test
    void publishRequestOfTenMillionBytesIsAccepted() {
        PublishResponse published = publisher.publish(requestOf(TOPIC, MAX_PUBLISH_REQUEST_BYTES));

        assertEquals(1, published.getMessageIdsCount());
    }

    @Test
    void publishRequestOverTenMillionBytesIsRefusedAndNotDelivered() {
        StatusRuntimeException refused = assertThrows(StatusRuntimeException.class,
                () -> publisher.publish(requestOf(TOPIC, MAX_PUBLISH_REQUEST_BYTES + 1)));

        assertEquals(Status.Code.INVALID_ARGUMENT, refused.getStatus().getCode());
        assertEquals("The value for request_size is too large. You passed 10000001 in the request,"
                + " but the maximum value is 10000000.", refused.getStatus().getDescription());

        ByteString marker = ByteString.copyFromUtf8("marker");
        publisher.publish(PublishRequest.newBuilder().setTopic(TOPIC)
                .addMessages(PubsubMessage.newBuilder().setData(marker)).build());
        PullResponse pulled = subscriber.pull(PullRequest.newBuilder()
                .setSubscription(SUBSCRIPTION).setMaxMessages(2).build());
        assertEquals(1, pulled.getReceivedMessagesCount());
        assertEquals(marker, pulled.getReceivedMessages(0).getMessage().getData());
    }

    @Test
    void publishRequestOverTenMillionBytesToAMissingTopicIsNotFound() {
        String missing = "projects/pubsub-large-message/topics/missing";

        StatusRuntimeException refused = assertThrows(StatusRuntimeException.class,
                () -> publisher.publish(requestOf(missing, MAX_PUBLISH_REQUEST_BYTES + 1)));

        assertEquals(Status.Code.NOT_FOUND, refused.getStatus().getCode());
    }

    private static PublishRequest requestOf(String topic, int serializedSize) {
        int dataSize = serializedSize;
        PublishRequest request;
        do {
            request = PublishRequest.newBuilder().setTopic(topic)
                    .addMessages(PubsubMessage.newBuilder().setData(ByteString.copyFrom(new byte[dataSize]))).build();
            dataSize -= request.getSerializedSize() - serializedSize;
        } while (request.getSerializedSize() != serializedSize);
        return request;
    }
}
