package io.floci.gcp.lifecycle;

import com.google.pubsub.v1.PublisherGrpc;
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

import static io.floci.gcp.lifecycle.GrpcMessageSizeIntegrationTest.publish;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code floci-gcp.max-grpc-message-size} raised to 16 MiB, above the 10 MiB default: a 12 MiB request reaches the
 * service instead of failing in the gRPC server, so the shared gRPC port no longer caps requests at the 10 MiB default.
 */
@QuarkusTest
@TestProfile(GrpcMessageSizeAboveDefaultIntegrationTest.RaisedLimitProfile.class)
class GrpcMessageSizeAboveDefaultIntegrationTest {

    private static final String TOPIC = "projects/grpc-size/topics/topic2";

    @TestHTTPResource
    URI endpoint;

    @Test
    void requestsAboveTheDefaultLimitReachTheService() throws InterruptedException {
        ManagedChannel channel = ManagedChannelBuilder.forAddress(endpoint.getHost(), endpoint.getPort())
                .usePlaintext().build();
        try {
            PublisherGrpc.PublisherBlockingStub publisher = PublisherGrpc.newBlockingStub(channel);
            publisher.withDeadlineAfter(30, TimeUnit.SECONDS).createTopic(Topic.newBuilder().setName(TOPIC).build());

            StatusRuntimeException e = assertThrows(StatusRuntimeException.class,
                    () -> publisher.withDeadlineAfter(30, TimeUnit.SECONDS).publish(publish(TOPIC, 12 << 20)));
            assertEquals(Status.Code.INVALID_ARGUMENT, e.getStatus().getCode());
            assertTrue(e.getStatus().getDescription().contains("request_size"), e.getStatus().getDescription());
        } finally {
            channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    public static class RaisedLimitProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci-gcp.max-grpc-message-size", String.valueOf(16 << 20));
        }
    }
}
