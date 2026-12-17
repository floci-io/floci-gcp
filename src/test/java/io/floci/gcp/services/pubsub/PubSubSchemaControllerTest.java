package io.floci.gcp.services.pubsub;

import com.google.pubsub.v1.ListSchemasRequest;
import com.google.pubsub.v1.ListSchemasResponse;
import io.floci.core.storage.InMemoryStorage;
import io.floci.gcp.services.pubsub.model.StoredSchema;
import io.grpc.stub.StreamObserver;
import io.vertx.core.Context;
import io.vertx.core.Vertx;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertFalse;

class PubSubSchemaControllerTest {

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
                new PubSubSchemaService(store, Clock.systemUTC(), () -> "00000001"));
        CompletableFuture<ListSchemasResponse> answer = new CompletableFuture<>();

        vertx.getOrCreateContext().runOnContext(ignored -> controller.listSchemas(
                ListSchemasRequest.newBuilder().setParent("projects/p1").build(), completing(answer)));

        answer.get(10, TimeUnit.SECONDS);
        assertFalse(onEventLoop.get(10, TimeUnit.SECONDS));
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
