package io.floci.gcp.services.pubsub;

import com.google.pubsub.v1.BigQueryConfig;
import com.google.pubsub.v1.PublisherGrpc;
import com.google.pubsub.v1.SubscriberGrpc;
import com.google.pubsub.v1.Subscription;
import com.google.pubsub.v1.Topic;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
@TestProfile(PubSubBigQueryDisabledIntegrationTest.DisabledBigQueryProfile.class)
class PubSubBigQueryDisabledIntegrationTest {

    @TestHTTPResource
    URI endpoint;

    @Test
    void bigQuerySubscriptionIsAcceptedWithoutALookupAndIsPermissionDeniedOverRest() {
        String project = "pubsub-bq-disabled-rest";
        String base = "/v1/projects/" + project;
        given().contentType("application/json").body("{}").when().put(base + "/topics/events")
                .then().statusCode(200);

        given().contentType("application/json")
                .body("{\"topic\": \"projects/" + project + "/topics/events\","
                        + " \"bigqueryConfig\": {\"table\": \"" + project + ".ds.events\"}}")
                .when().put(base + "/subscriptions/exporting")
                .then().statusCode(200)
                .body("bigqueryConfig.table", equalTo(project + ".ds.events"))
                .body("bigqueryConfig.state", equalTo("PERMISSION_DENIED"))
                .body("state", equalTo("RESOURCE_ERROR"));
        given().when().get(base + "/subscriptions/exporting")
                .then().statusCode(200)
                .body("bigqueryConfig.state", equalTo("PERMISSION_DENIED"))
                .body("state", equalTo("RESOURCE_ERROR"));
    }

    @Test
    void bigQuerySubscriptionIsPermissionDeniedOverGrpc() {
        String project = "pubsub-bq-disabled-grpc";
        String topic = "projects/" + project + "/topics/events";
        ManagedChannel channel = ManagedChannelBuilder.forAddress(endpoint.getHost(), endpoint.getPort())
                .usePlaintext().build();
        try {
            PublisherGrpc.newBlockingStub(channel).withDeadlineAfter(30, TimeUnit.SECONDS)
                    .createTopic(Topic.newBuilder().setName(topic).build());

            Subscription created = SubscriberGrpc.newBlockingStub(channel).withDeadlineAfter(30, TimeUnit.SECONDS)
                    .createSubscription(Subscription.newBuilder()
                            .setName("projects/" + project + "/subscriptions/exporting").setTopic(topic)
                            .setBigqueryConfig(BigQueryConfig.newBuilder().setTable(project + ".ds.events")).build());

            assertEquals(BigQueryConfig.State.PERMISSION_DENIED, created.getBigqueryConfig().getState());
            assertEquals(Subscription.State.RESOURCE_ERROR, created.getState());
        } finally {
            channel.shutdownNow();
        }
    }

    public static class DisabledBigQueryProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci-gcp.services.bigquery.enabled", "false");
        }
    }
}
