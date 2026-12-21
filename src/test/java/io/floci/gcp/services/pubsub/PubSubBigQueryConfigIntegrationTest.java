package io.floci.gcp.services.pubsub;

import com.google.protobuf.FieldMask;
import com.google.pubsub.v1.BigQueryConfig;
import com.google.pubsub.v1.GetSubscriptionRequest;
import com.google.pubsub.v1.PublisherGrpc;
import com.google.pubsub.v1.PushConfig;
import com.google.pubsub.v1.SubscriberGrpc;
import com.google.pubsub.v1.Subscription;
import com.google.pubsub.v1.Topic;
import com.google.pubsub.v1.UpdateSubscriptionRequest;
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

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class PubSubBigQueryConfigIntegrationTest {

    private static final String PROJECT = "pubsub-grpc-bq";
    private static final String TOPIC = "projects/" + PROJECT + "/topics/events";
    private static final String TABLE_NOT_FOUND = "The BigQuery table or dataset specified cannot be found.";

    @TestHTTPResource
    URI endpoint;

    /** The columns a table needs next to data when its subscription has write_metadata. */
    private static final String METADATA_COLUMNS = "{\"name\": \"subscription_name\", \"type\": \"STRING\"},"
            + " {\"name\": \"message_id\", \"type\": \"STRING\"},"
            + " {\"name\": \"publish_time\", \"type\": \"TIMESTAMP\"},"
            + " {\"name\": \"attributes\", \"type\": \"JSON\"}";

    private ManagedChannel channel;
    private SubscriberGrpc.SubscriberBlockingStub subscriber;

    @BeforeEach
    void createTopicAndTables() {
        channel = ManagedChannelBuilder.forAddress(endpoint.getHost(), endpoint.getPort()).usePlaintext().build();
        // Every test shares one app, so the topic of an earlier test is still there.
        try {
            PublisherGrpc.newBlockingStub(channel).withDeadlineAfter(30, TimeUnit.SECONDS)
                    .createTopic(Topic.newBuilder().setName(TOPIC).build());
        } catch (StatusRuntimeException e) {
            assertEquals(Status.Code.ALREADY_EXISTS, e.getStatus().getCode());
        }
        subscriber = SubscriberGrpc.newBlockingStub(channel).withDeadlineAfter(30, TimeUnit.SECONDS);
        createTable(PROJECT, "ds", "events", "{\"name\": \"data\", \"type\": \"BYTES\"}, " + METADATA_COLUMNS);
        createTable(PROJECT, "ds", "no_data", "{\"name\": \"payload\", \"type\": \"STRING\"}");
    }

    @AfterEach
    void closeChannel() {
        channel.shutdownNow();
    }

    @Test
    void createWithAnExistingTableStartsActiveAndTheStateIsServedOnGet() {
        Subscription created = subscriber.createSubscription(subscription("active", PROJECT + ".ds.events"));

        assertEquals(BigQueryConfig.State.ACTIVE, created.getBigqueryConfig().getState());
        assertEquals(Subscription.State.ACTIVE, created.getState());
        Subscription fetched = subscriber.getSubscription(GetSubscriptionRequest.newBuilder()
                .setSubscription(subscriptionName("active")).build());
        assertEquals(created, fetched);
    }

    @Test
    void createWithAMissingTableIsNotFoundAndAMismatchedSchemaIsInvalidArgument() {
        StatusRuntimeException missing = assertThrows(StatusRuntimeException.class,
                () -> subscriber.createSubscription(subscription("missing", PROJECT + ".ds.nothing")));
        StatusRuntimeException noDataset = assertThrows(StatusRuntimeException.class,
                () -> subscriber.createSubscription(subscription("no-dataset", PROJECT + ".nowhere.events")));
        StatusRuntimeException mismatch = assertThrows(StatusRuntimeException.class,
                () -> subscriber.createSubscription(subscription("mismatch", PROJECT + ".ds.no_data")));

        assertEquals(Status.Code.NOT_FOUND, missing.getStatus().getCode());
        assertEquals(TABLE_NOT_FOUND, missing.getStatus().getDescription());
        assertEquals(Status.Code.NOT_FOUND, noDataset.getStatus().getCode());
        assertEquals(Status.Code.INVALID_ARGUMENT, mismatch.getStatus().getCode());
        StatusRuntimeException gone = assertThrows(StatusRuntimeException.class, () -> subscriber.getSubscription(
                GetSubscriptionRequest.newBuilder().setSubscription(subscriptionName("mismatch")).build()));
        assertEquals(Status.Code.NOT_FOUND, gone.getStatus().getCode());
    }

    @Test
    void createWithBothSchemaOptionsOrAMalformedTableOrPushIsInvalidArgument() {
        Subscription.Builder both = subscription("both", PROJECT + ".ds.events").toBuilder();
        both.getBigqueryConfigBuilder().setUseTopicSchema(true).setUseTableSchema(true);
        Subscription.Builder push = subscription("push", PROJECT + ".ds.events").toBuilder()
                .setPushConfig(PushConfig.newBuilder().setPushEndpoint("http://127.0.0.1:1/hook"));

        for (Subscription invalid : new Subscription[] {both.build(), push.build(),
                subscription("malformed", "ds.events")}) {
            StatusRuntimeException e = assertThrows(StatusRuntimeException.class,
                    () -> subscriber.createSubscription(invalid));
            assertEquals(Status.Code.INVALID_ARGUMENT, e.getStatus().getCode());
        }
    }

    @Test
    void aTableInAnotherProjectIsFoundThereAndTheClientSentStateIsIgnored() {
        String tableProject = "pubsub-grpc-bq-other";
        createTable(tableProject, "other_ds", "events", "{\"name\": \"data\", \"type\": \"STRING\"}");
        Subscription.Builder withState = subscription("remote", tableProject + ".other_ds.events").toBuilder();
        withState.getBigqueryConfigBuilder().setState(BigQueryConfig.State.SCHEMA_MISMATCH);

        Subscription created = subscriber.createSubscription(withState.build());

        assertEquals(tableProject + ".other_ds.events", created.getBigqueryConfig().getTable());
        assertEquals(BigQueryConfig.State.ACTIVE, created.getBigqueryConfig().getState());
        assertEquals(Subscription.State.ACTIVE, created.getState());
    }

    @Test
    void updateStoresTheMaskedConfigAfterCheckingItsTable() {
        subscriber.createSubscription(subscription("updated", PROJECT + ".ds.events"));
        String second = PROJECT + ".ds.second";
        createTable(PROJECT, "ds", "second", "{\"name\": \"data\", \"type\": \"STRING\"}");

        Subscription updated = subscriber.updateSubscription(update("updated", second));

        assertEquals(second, updated.getBigqueryConfig().getTable());
        assertEquals(second, subscriber.getSubscription(GetSubscriptionRequest.newBuilder()
                .setSubscription(subscriptionName("updated")).build()).getBigqueryConfig().getTable());
        StatusRuntimeException missing = assertThrows(StatusRuntimeException.class,
                () -> subscriber.updateSubscription(update("updated", PROJECT + ".ds.nothing")));
        assertEquals(Status.Code.NOT_FOUND, missing.getStatus().getCode());
        assertEquals(second, subscriber.getSubscription(GetSubscriptionRequest.newBuilder()
                .setSubscription(subscriptionName("updated")).build()).getBigqueryConfig().getTable());
    }

    @Test
    void childMasksMergeOntoTheStoredConfigAndTheOutputOnlyStateNamesNothing() {
        subscriber.createSubscription(subscription("merged", PROJECT + ".ds.events").toBuilder()
                .setBigqueryConfig(BigQueryConfig.newBuilder().setTable(PROJECT + ".ds.events")
                        .setDropUnknownFields(true)).build());
        Subscription metadata = Subscription.newBuilder().setName(subscriptionName("merged"))
                .setBigqueryConfig(BigQueryConfig.newBuilder().setWriteMetadata(true)).build();

        Subscription updated = subscriber.updateSubscription(UpdateSubscriptionRequest.newBuilder()
                .setSubscription(metadata).setUpdateMask(FieldMask.newBuilder()
                        .addPaths("bigquery_config.write_metadata")).build());
        Subscription unchanged = subscriber.updateSubscription(UpdateSubscriptionRequest.newBuilder()
                .setSubscription(Subscription.newBuilder().setName(subscriptionName("merged")))
                .setUpdateMask(FieldMask.newBuilder().addPaths("bigquery_config.state")).build());

        assertEquals(PROJECT + ".ds.events", updated.getBigqueryConfig().getTable());
        assertEquals(true, updated.getBigqueryConfig().getWriteMetadata());
        assertEquals(true, updated.getBigqueryConfig().getDropUnknownFields());
        assertEquals(updated, unchanged);
    }

    private static Subscription subscription(String id, String table) {
        return Subscription.newBuilder().setName(subscriptionName(id)).setTopic(TOPIC)
                .setBigqueryConfig(BigQueryConfig.newBuilder().setTable(table)).build();
    }

    private static UpdateSubscriptionRequest update(String id, String table) {
        return UpdateSubscriptionRequest.newBuilder().setSubscription(subscription(id, table))
                .setUpdateMask(FieldMask.newBuilder().addPaths("bigquery_config")).build();
    }

    private static String subscriptionName(String id) {
        return "projects/" + PROJECT + "/subscriptions/" + id;
    }

    private static void createTable(String project, String dataset, String table, String columns) {
        given().contentType("application/json")
                .body("{\"datasetReference\": {\"datasetId\": \"" + dataset + "\"}}")
                .when().post("/bigquery/v2/projects/" + project + "/datasets")
                .then().statusCode(anyOf(equalTo(200), equalTo(409)));
        given().contentType("application/json")
                .body("{\"tableReference\": {\"tableId\": \"" + table + "\"},"
                        + " \"schema\": {\"fields\": [" + columns + "]}}")
                .when().post("/bigquery/v2/projects/" + project + "/datasets/" + dataset + "/tables")
                .then().statusCode(anyOf(equalTo(200), equalTo(409)));
    }
}
