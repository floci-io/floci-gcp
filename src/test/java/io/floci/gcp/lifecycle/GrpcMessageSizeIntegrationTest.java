package io.floci.gcp.lifecycle;

import com.google.protobuf.ByteString;
import com.google.pubsub.v1.PublishRequest;
import com.google.pubsub.v1.PublisherGrpc;
import com.google.pubsub.v1.PubsubMessage;
import com.google.pubsub.v1.Topic;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** {@code floci-gcp.max-grpc-message-size} limits the gRPC requests the shared port accepts, here lowered to 8 MiB. */
@QuarkusTest
@TestProfile(GrpcMessageSizeIntegrationTest.LargeMessagesProfile.class)
class GrpcMessageSizeIntegrationTest {

    private static final String TOPIC = "projects/grpc-size/topics/topic1";

    @TestHTTPResource
    URI endpoint;

    @Test
    void requestsUpToTheConfiguredSizeAreAcceptedAndLargerOnesRejected() throws InterruptedException {
        ManagedChannel channel = ManagedChannelBuilder.forAddress(endpoint.getHost(), endpoint.getPort())
                .usePlaintext().build();
        try {
            PublisherGrpc.PublisherBlockingStub publisher = PublisherGrpc.newBlockingStub(channel);
            publisher.withDeadlineAfter(30, TimeUnit.SECONDS).createTopic(Topic.newBuilder().setName(TOPIC).build());

            assertEquals(1, publisher.withDeadlineAfter(30, TimeUnit.SECONDS).publish(publish(TOPIC, 6 << 20))
                    .getMessageIdsCount());

            StatusRuntimeException e = assertThrows(StatusRuntimeException.class,
                    () -> publisher.withDeadlineAfter(30, TimeUnit.SECONDS).publish(publish(TOPIC, 9 << 20)));
            assertEquals(Status.Code.RESOURCE_EXHAUSTED, e.getStatus().getCode());
        } finally {
            channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    static PublishRequest publish(String topic, int size) {
        return PublishRequest.newBuilder().setTopic(topic)
                .addMessages(PubsubMessage.newBuilder().setData(ByteString.copyFrom(new byte[size]))).build();
    }

    public static class LargeMessagesProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci-gcp.max-grpc-message-size", String.valueOf(8 << 20));
        }
    }
}
