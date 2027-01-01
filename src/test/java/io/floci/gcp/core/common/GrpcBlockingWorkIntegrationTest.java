package io.floci.gcp.core.common;

import io.grpc.stub.StreamObserver;
import io.quarkus.arc.Arc;
import io.quarkus.test.junit.QuarkusTest;
import io.smallrye.common.vertx.VertxContext;
import io.vertx.core.Vertx;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Blocking work of a gRPC call sees the project of the call, which the request context holds. */
@QuarkusTest
class GrpcBlockingWorkIntegrationTest {

    @Inject
    Vertx vertx;

    @Inject
    RequestContext request;

    @Test
    void respondBlockingKeepsTheProjectOfTheCall() throws Exception {
        CompletableFuture<String> project = new CompletableFuture<>();
        inCallOf("project-a", () -> GcpGrpcController.respondBlocking(new StreamObserver<String>() {
            @Override
            public void onNext(String value) {
                project.complete(value);
            }

            @Override
            public void onError(Throwable t) {
                project.completeExceptionally(t);
            }

            @Override
            public void onCompleted() {
            }
        }, request::getProjectId));

        assertEquals("project-a", project.get(10, TimeUnit.SECONDS));
    }

    @Test
    void orderedBlockingKeepsTheProjectOfTheCall() throws Exception {
        CompletableFuture<String> project = new CompletableFuture<>();
        inCallOf("project-b", () -> GcpGrpcController.orderedBlocking()
                .execute(() -> project.complete(request.getProjectId())));

        assertEquals("project-b", project.get(10, TimeUnit.SECONDS));
    }

    /** Leaves the request context active, as it is until a call ends. */
    private void inCallOf(String projectId, Runnable handler) {
        VertxContext.createNewDuplicatedContext(vertx.getOrCreateContext()).runOnContext(ignored -> {
            Arc.container().requestContext().activate();
            request.setProjectId(projectId);
            handler.run();
        });
    }
}
