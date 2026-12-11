package io.floci.gcp.services.pubsub;

import com.google.protobuf.ByteString;
import com.google.pubsub.v1.PublishRequest;
import com.google.pubsub.v1.PublisherGrpc;
import com.google.pubsub.v1.PubsubMessage;
import com.google.pubsub.v1.PullRequest;
import com.google.pubsub.v1.PullResponse;
import com.google.pubsub.v1.SubscriberGrpc;
import com.google.pubsub.v1.Subscription;
import com.google.pubsub.v1.Topic;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class PubSubLargeMessageIntegrationTest {

    private static final String TOPIC = "projects/pubsub-large-message/topics/large";
    private static final String SUBSCRIPTION = "projects/pubsub-large-message/subscriptions/large";

    @TestHTTPResource
    URI endpoint;

    private ManagedChannel channel;

    @BeforeEach
    void openChannel() {
        channel = ManagedChannelBuilder.forAddress(endpoint.getHost(), endpoint.getPort()).usePlaintext()
                .maxInboundMessageSize(20 * 1024 * 1024).build();
    }

    @AfterEach
    void closeChannel() throws InterruptedException {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }

    @Test
    void nineMegabyteMessageIsPublishedAndPulledOverGrpc() {
        PublisherGrpc.PublisherBlockingStub publisher = PublisherGrpc.newBlockingStub(channel)
                .withDeadlineAfter(30, TimeUnit.SECONDS);
        SubscriberGrpc.SubscriberBlockingStub subscriber = SubscriberGrpc.newBlockingStub(channel)
                .withDeadlineAfter(30, TimeUnit.SECONDS);
        publisher.createTopic(Topic.newBuilder().setName(TOPIC).build());
        subscriber.createSubscription(Subscription.newBuilder().setName(SUBSCRIPTION).setTopic(TOPIC).build());
        ByteString data = ByteString.copyFrom(new byte[9_000_000]);

        publisher.publish(PublishRequest.newBuilder().setTopic(TOPIC)
                .addMessages(PubsubMessage.newBuilder().setData(data)).build());

        PullResponse pulled = subscriber.pull(PullRequest.newBuilder()
                .setSubscription(SUBSCRIPTION).setMaxMessages(1).build());
        assertEquals(1, pulled.getReceivedMessagesCount());
        assertEquals(data, pulled.getReceivedMessages(0).getMessage().getData());
    }
}
