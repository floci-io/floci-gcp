package io.floci.gcp.services.pubsub;

import com.google.protobuf.ByteString;
import com.google.protobuf.FieldMask;
import com.google.pubsub.v1.CloudStorageConfig;
import com.google.pubsub.v1.CloudStorageConfig.AvroConfig;
import com.google.pubsub.v1.DeleteSubscriptionRequest;
import com.google.pubsub.v1.GetSubscriptionRequest;
import com.google.pubsub.v1.PublishRequest;
import com.google.pubsub.v1.PublisherGrpc;
import com.google.pubsub.v1.PubsubMessage;
import com.google.pubsub.v1.PullRequest;
import com.google.pubsub.v1.StreamingPullRequest;
import com.google.pubsub.v1.StreamingPullResponse;
import com.google.pubsub.v1.SubscriberGrpc;
import com.google.pubsub.v1.Subscription;
import com.google.pubsub.v1.Topic;
import com.google.pubsub.v1.UpdateSubscriptionRequest;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class PubSubCloudStorageFilesIntegrationTest {

    private static final String PROJECT = "pubsub-storage-files";
    private static final String NO_PULL = "This method is not supported for this subscription type.";

    @TestHTTPResource
    URI endpoint;

    private final String id = "f" + UUID.randomUUID().toString().substring(0, 8);
    private final String topic = "projects/" + PROJECT + "/topics/" + id;
    private final String name = "projects/" + PROJECT + "/subscriptions/" + id;
    private final String bucket = "bucket-" + id;
    private ManagedChannel channel;

    @BeforeEach
    void createTopicAndBucket() {
        channel = ManagedChannelBuilder.forAddress(endpoint.getHost(), endpoint.getPort()).usePlaintext().build();
        publisher().createTopic(Topic.newBuilder().setName(topic).build());
        given().contentType("application/json").body("{\"name\": \"" + bucket + "\"}")
                .when().post("/storage/v1/b?project=" + PROJECT).then().statusCode(200);
    }

    @AfterEach
    void closeChannel() {
        channel.shutdownNow();
    }

    @Test
    void fullFileIsWrittenInTheBackground() throws Exception {
        create(CloudStorageConfig.newBuilder().setMaxMessages(1000).setFilenamePrefix("full/")
                .setFilenameDatetimeFormat("YYYY/MM/DD/hh_mm_ssZ").setFilenameSuffix(".txt"));

        publishThousand();
        await(() -> !objects().isEmpty());

        String object = objects().getFirst();
        assertTrue(object.matches("full/\\d{4}/\\d\\d/\\d\\d/\\d\\d_\\d\\d_\\d\\dZ_[0-9a-f]{6}\\.txt"), object);
        given().when().get("/storage/v1/b/{bucket}/o/{object}", bucket, object)
                .then().statusCode(200).body("contentType", equalTo("application/octet-stream"));
        assertEquals(IntStream.range(0, 1000).mapToObj(Integer::toString).toList(), content(object).lines().toList());
    }

    @Test
    void fileThatIsOpenIsWrittenWithTheOldConfigOnAnUpdateAndOnADelete() {
        create(CloudStorageConfig.newBuilder().setFilenamePrefix("first/"));
        publish("one", "two");
        subscriber().updateSubscription(UpdateSubscriptionRequest.newBuilder()
                .setSubscription(Subscription.newBuilder().setName(name).setCloudStorageConfig(
                        CloudStorageConfig.newBuilder().setFilenamePrefix("second/")
                                .setAvroConfig(AvroConfig.newBuilder().setWriteMetadata(true))))
                .setUpdateMask(FieldMask.newBuilder().addPaths("cloud_storage_config.filename_prefix")
                        .addPaths("cloud_storage_config.avro_config")).build());
        assertEquals(1, objects().size());
        assertTrue(objects().getFirst().startsWith("first/"));
        assertEquals("one\ntwo\n", content(objects().getFirst()));

        publish("three");
        subscriber().deleteSubscription(DeleteSubscriptionRequest.newBuilder().setSubscription(name).build());
        assertEquals(2, objects().size());
        assertTrue(objects().getLast().startsWith("second/"));
        String avro = content(objects().getLast());
        assertTrue(avro.startsWith("Obj\u0001") && avro.contains("PubsubMessageWithMetadata")
                && avro.contains(id) && avro.contains("three"), avro);
    }

    @Test
    void subscriptionShowsThatItsBucketIsGone() throws Exception {
        create(CloudStorageConfig.newBuilder().setMaxMessages(1000));
        given().when().delete("/storage/v1/b/" + bucket).then().statusCode(204);
        assertEquals(CloudStorageConfig.State.ACTIVE, stored().getCloudStorageConfig().getState());

        publishThousand();
        await(() -> stored().getCloudStorageConfig().getState() == CloudStorageConfig.State.NOT_FOUND);

        assertEquals(Subscription.State.RESOURCE_ERROR, stored().getState());
        given().when().get("/v1/" + name).then().statusCode(200)
                .body("state", equalTo("RESOURCE_ERROR"))
                .body("cloudStorageConfig.state", equalTo("NOT_FOUND"));
    }

    @Test
    void pullIsRefusedOverEveryTransport() {
        create(CloudStorageConfig.newBuilder());

        Status unary = assertThrows(StatusRuntimeException.class, () -> subscriber().pull(
                PullRequest.newBuilder().setSubscription(name).setMaxMessages(1).build())).getStatus();
        assertEquals(Status.Code.FAILED_PRECONDITION, unary.getCode());
        assertEquals(NO_PULL, unary.getDescription());
        Status stream = streamEnd();
        assertEquals(Status.Code.FAILED_PRECONDITION, stream.getCode());
        assertEquals(NO_PULL, stream.getDescription());
        custom("pull", "{\"maxMessages\": 1}")
                .body("error.status", equalTo("FAILED_PRECONDITION")).body("error.message", equalTo(NO_PULL));
        custom("pull", "{\"maxMessages\": 0}").body("error.status", equalTo("INVALID_ARGUMENT"));
        custom("modifyAckDeadline", "{\"ackIds\": [\"x\"], \"ackDeadlineSeconds\": 10}")
                .body("error.message", equalTo(NO_PULL));
    }

    private ValidatableResponse custom(String verb, String body) {
        return given().urlEncodingEnabled(false).contentType("application/json").body(body)
                .when().post("/v1/" + name + ":" + verb).then().statusCode(400);
    }

    private Status streamEnd() {
        CompletableFuture<Void> ended = new CompletableFuture<>();
        StreamObserver<StreamingPullRequest> requests = SubscriberGrpc.newStub(channel).streamingPull(
                new StreamObserver<>() {
                    @Override
                    public void onNext(StreamingPullResponse response) {
                        ended.completeExceptionally(new AssertionError("unexpected " + response));
                    }

                    @Override
                    public void onError(Throwable error) {
                        ended.completeExceptionally(error);
                    }

                    @Override
                    public void onCompleted() {
                        ended.complete(null);
                    }
                });
        requests.onNext(StreamingPullRequest.newBuilder().setSubscription(name).setStreamAckDeadlineSeconds(10).build());
        ExecutionException end = assertThrows(ExecutionException.class, () -> ended.get(10, TimeUnit.SECONDS));
        return Status.fromThrowable(end.getCause());
    }

    private void create(CloudStorageConfig.Builder config) {
        subscriber().createSubscription(Subscription.newBuilder().setName(name).setTopic(topic)
                .setCloudStorageConfig(config.setBucket(bucket)).build());
    }

    private Subscription stored() {
        return subscriber().getSubscription(GetSubscriptionRequest.newBuilder().setSubscription(name).build());
    }

    private void publishThousand() {
        publish(IntStream.range(0, 1000).mapToObj(Integer::toString).toArray(String[]::new));
    }

    private void publish(String... data) {
        publisher().publish(PublishRequest.newBuilder().setTopic(topic).addAllMessages(List.of(data).stream()
                .map(text -> PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8(text)).build()).toList())
                .build());
    }

    private List<String> objects() {
        List<String> names = given().when().get("/storage/v1/b/" + bucket + "/o")
                .then().statusCode(200).extract().path("items.name");
        return names == null ? List.of() : names;
    }

    private String content(String object) {
        return given().when().get("/storage/v1/b/{bucket}/o/{object}?alt=media", bucket, object)
                .then().statusCode(200).extract().asString();
    }

    private PublisherGrpc.PublisherBlockingStub publisher() {
        return PublisherGrpc.newBlockingStub(channel).withDeadlineAfter(30, TimeUnit.SECONDS);
    }

    private SubscriberGrpc.SubscriberBlockingStub subscriber() {
        return SubscriberGrpc.newBlockingStub(channel).withDeadlineAfter(30, TimeUnit.SECONDS);
    }

    // The files are written by a thread that looks at the queues each second.
    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "no file in 20 seconds");
            Thread.sleep(100);
        }
    }
}
