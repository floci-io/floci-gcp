package io.floci.gcp.core.common;

import io.grpc.stub.StreamObserver;
import io.vertx.core.Context;
import io.vertx.core.Vertx;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class GcpGrpcControllerTest {

    // io.grpc.Context is qualified: io.vertx.core.Context is imported.
    private static final io.grpc.Context.Key<String> CALLER = io.grpc.Context.key("caller");

    private Vertx vertx;

    @BeforeEach
    void setUp() {
        vertx = Vertx.vertx();
    }

    @AfterEach
    void tearDown() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    @Test
    void respondBlockingRunsOffTheEventLoopWithTheCallsGrpcContextAndAnswersOnIt() throws Exception {
        CompletableFuture<String> seen = new CompletableFuture<>();
        CompletableFuture<Boolean> answeredOnEventLoop = new CompletableFuture<>();
        StreamObserver<String> observer = new StreamObserver<>() {
            @Override
            public void onNext(String value) {
                answeredOnEventLoop.complete(Context.isOnEventLoopThread());
            }

            @Override
            public void onError(Throwable t) {
                answeredOnEventLoop.completeExceptionally(t);
            }

            @Override
            public void onCompleted() {
            }
        };

        vertx.getOrCreateContext().runOnContext(ignored -> io.grpc.Context.current().withValue(CALLER, "alice")
                .run(() -> GcpGrpcController.respondBlocking(observer, () -> {
                    seen.complete(Context.isOnEventLoopThread() + " " + CALLER.get());
                    return "done";
                })));

        assertEquals("false alice", seen.get(10, TimeUnit.SECONDS));
        assertTrue(answeredOnEventLoop.get(10, TimeUnit.SECONDS));
    }

    @Test
    void orderedBlockingRunsTasksOneAtATimeInOrderOffTheEventLoop() throws Exception {
        List<String> seen = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch done = new CountDownLatch(3);

        vertx.getOrCreateContext().runOnContext(ignored -> io.grpc.Context.current().withValue(CALLER, "bob")
                .run(() -> {
                    Executor blocking = GcpGrpcController.orderedBlocking();
                    for (int i = 0; i < 3; i++) {
                        int task = i;
                        blocking.execute(() -> {
                            seen.add(task + " " + Context.isOnEventLoopThread() + " " + CALLER.get());
                            done.countDown();
                        });
                    }
                }));

        assertTrue(done.await(10, TimeUnit.SECONDS));
        assertEquals(List.of("0 false bob", "1 false bob", "2 false bob"), seen);
    }

    @Test
    void orderedBlockingExecutorsOfDifferentCallsOnOneContextDoNotWaitForEachOther() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<String> other = new CompletableFuture<>();

        vertx.getOrCreateContext().runOnContext(ignored -> {
            GcpGrpcController.orderedBlocking().execute(() -> {
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            GcpGrpcController.orderedBlocking().execute(() -> other.complete("ran"));
        });

        try {
            assertEquals("ran", other.get(10, TimeUnit.SECONDS));
        } finally {
            release.countDown();
        }
    }

    @Test
    void anErrorInOneTaskDoesNotStopTheTasksQueuedBehindIt() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<String> after = new CompletableFuture<>();

        vertx.getOrCreateContext().runOnContext(ignored -> {
            Executor blocking = GcpGrpcController.orderedBlocking();
            blocking.execute(() -> {
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                throw new AssertionError("task failed");
            });
            blocking.execute(() -> after.complete("ran"));
            release.countDown();
        });

        assertEquals("ran", after.get(10, TimeUnit.SECONDS));
    }

    @Test
    void offAVertxContextTasksRunOneAtATimeWithTheCreatingCallsGrpcContext() throws Exception {
        List<String> seen = new ArrayList<>();
        Executor blocking = io.grpc.Context.current().withValue(CALLER, "carol")
                .call(GcpGrpcController::orderedBlocking);

        blocking.execute(() -> {
            seen.add("outer " + CALLER.get());
            blocking.execute(() -> seen.add("inner " + CALLER.get()));
            seen.add("outer done");
        });

        assertEquals(List.of("outer carol", "outer done", "inner carol"), seen);
        assertNull(CALLER.get());
    }

    @Test
    void offAVertxContextBothRunInline() {
        List<String> seen = new ArrayList<>();
        GcpGrpcController.respondBlocking(new StreamObserver<String>() {
            @Override
            public void onNext(String value) {
                seen.add(value);
            }

            @Override
            public void onError(Throwable t) {
                fail(t);
            }

            @Override
            public void onCompleted() {
                seen.add("completed");
            }
        }, () -> "answer");
        GcpGrpcController.orderedBlocking().execute(() -> seen.add("task"));

        assertEquals(List.of("answer", "completed", "task"), seen);
    }
}
