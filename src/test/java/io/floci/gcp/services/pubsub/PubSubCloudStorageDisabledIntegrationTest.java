package io.floci.gcp.services.pubsub;

import com.google.pubsub.v1.CloudStorageConfig;
import com.google.pubsub.v1.GetSubscriptionRequest;
import com.google.pubsub.v1.SubscriberGrpc;
import com.google.pubsub.v1.Subscription;
import io.floci.gcp.testing.GcsDisabledProfile;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
@TestProfile(GcsDisabledProfile.class)
class PubSubCloudStorageDisabledIntegrationTest {

    @TestHTTPResource
    URI endpoint;

    @Test
    void bucketIsNotLookedUpAndTheStateIsPermissionDenied() {
        String project = "projects/pubsub-storage-disabled";
        given().contentType("application/json").body("{}").when().put("/v1/" + project + "/topics/events")
                .then().statusCode(200);

        given().contentType("application/json")
                .body("{\"topic\": \"" + project + "/topics/events\", \"cloudStorageConfig\": {\"bucket\": \"none\"}}")
                .when().put("/v1/" + project + "/subscriptions/exporting")
                .then().statusCode(200)
                .body("cloudStorageConfig.bucket", equalTo("none"))
                .body("cloudStorageConfig.state", equalTo("PERMISSION_DENIED"))
                .body("state", equalTo("RESOURCE_ERROR"));

        ManagedChannel channel = ManagedChannelBuilder.forAddress(endpoint.getHost(), endpoint.getPort())
                .usePlaintext().build();
        try {
            Subscription stored = SubscriberGrpc.newBlockingStub(channel).withDeadlineAfter(30, TimeUnit.SECONDS)
                    .getSubscription(GetSubscriptionRequest.newBuilder()
                            .setSubscription(project + "/subscriptions/exporting").build());
            assertEquals(CloudStorageConfig.State.PERMISSION_DENIED, stored.getCloudStorageConfig().getState());
            assertEquals(Subscription.State.RESOURCE_ERROR, stored.getState());
        } finally {
            channel.shutdownNow();
        }
    }
}
