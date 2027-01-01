package io.floci.gcp.services.pubsub;

import com.google.protobuf.ByteString;
import com.google.pubsub.v1.ListSchemasRequest;
import com.google.pubsub.v1.ListSchemasResponse;
import com.google.pubsub.v1.PublishRequest;
import com.google.pubsub.v1.PublishResponse;
import com.google.pubsub.v1.PubsubMessage;
import io.floci.core.storage.InMemoryStorage;
import io.floci.gcp.services.iam.IamService;
import io.floci.gcp.services.iam.IamServices;
import io.floci.gcp.services.pubsub.model.StoredSchema;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import io.vertx.core.Context;
import io.vertx.core.Vertx;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PubSubSchemaControllerTest {

    private static final String TOPIC = "projects/p1/topics/topic1";

    private final Vertx vertx = Vertx.vertx();

    @AfterEach
    void closeVertx() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    @Test
    void callReadsTheStoreOffTheEventLoop() throws Exception {
        CompletableFuture<Boolean> onEventLoop = new CompletableFuture<>();
        InMemoryStorage<String, StoredSchema> store = new InMemoryStorage<>() {
            @Override
            public List<StoredSchema> scan(Predicate<String> filter) {
                onEventLoop.complete(Context.isOnEventLoopThread());
                return super.scan(filter);
            }
        };
        PubSubSchemaController controller = new PubSubSchemaController(
                new PubSubSchemaService(store, Clock.systemUTC(), IamServices.inMemory(), () -> "00000001"));
        CompletableFuture<ListSchemasResponse> answer = new CompletableFuture<>();

        vertx.getOrCreateContext().runOnContext(ignored -> controller.listSchemas(
                ListSchemasRequest.newBuilder().setParent("projects/p1").build(), completing(answer)));

        answer.get(10, TimeUnit.SECONDS);
        assertFalse(onEventLoop.get(10, TimeUnit.SECONDS));
    }

    @Test
    void publishChecksMessagesAgainstTheSchemaOffTheEventLoop() throws Exception {
        AtomicBoolean onEventLoop = new AtomicBoolean();
        InMemoryStorage<String, StoredSchema> store = new InMemoryStorage<>() {
            @Override
            public Optional<StoredSchema> get(String key) {
                onEventLoop.set(Context.isOnEventLoopThread());
                return super.get(key);
            }
        };
        IamService iam = IamServices.inMemory();
        PubSubSchemaService schemas = new PubSubSchemaService(store, Clock.systemUTC(), iam);
        String schema = schemas.create("projects/p1", "names", "AVRO", "\"string\"").name();
        PubSubService service = new PubSubService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), iam, Clock.systemUTC(),
                Executors.newScheduledThreadPool(1), null, null, Duration.ZERO, BigQueryExportWriter.NONE, schemas);
        try {
            service.createTopic(TOPIC, null, null, null, new TopicSchemaSettings.Values(schema, "JSON", "", ""));
            PubSubPublisherController controller = new PubSubPublisherController(service);

            onEventLoop.set(true);
            assertEquals(1, publishOnTheEventLoop(controller, "\"Alaska\"").get(10, TimeUnit.SECONDS)
                    .getMessageIdsCount());
            assertFalse(onEventLoop.get());

            onEventLoop.set(true);
            ExecutionException refused = assertThrows(ExecutionException.class,
                    () -> publishOnTheEventLoop(controller, "5").get(10, TimeUnit.SECONDS));
            assertEquals(Status.Code.INVALID_ARGUMENT, Status.fromThrowable(refused.getCause()).getCode());
            assertFalse(onEventLoop.get());
        } finally {
            service.shutdownExecutors();
        }
    }

    private CompletableFuture<PublishResponse> publishOnTheEventLoop(PubSubPublisherController controller,
            String data) {
        PublishRequest request = PublishRequest.newBuilder().setTopic(TOPIC)
                .addMessages(PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8(data))).build();
        CompletableFuture<PublishResponse> answer = new CompletableFuture<>();
        vertx.getOrCreateContext().runOnContext(ignored -> controller.publish(request, completing(answer)));
        return answer;
    }

    private static <T> StreamObserver<T> completing(CompletableFuture<T> answer) {
        return new StreamObserver<>() {
            @Override
            public void onNext(T value) {
                answer.complete(value);
            }

            @Override
            public void onError(Throwable t) {
                answer.completeExceptionally(t);
            }

            @Override
            public void onCompleted() {
                // onNext already completed the answer.
            }
        };
    }
}
