package io.floci.gcp.services.pubsub;

import com.google.protobuf.ByteString;
import com.google.pubsub.v1.PubsubMessage;
import io.floci.core.storage.InMemoryStorage;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.iam.IamService;
import io.floci.gcp.services.iam.IamServices;
import io.floci.gcp.testing.ThreadStates;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PubSubTopicDeleteServiceTest {

    private static final String TOPIC = "projects/p1/topics/topic1";

    private final IamService iam = IamServices.inMemory();
    private PubSubService service;

    @BeforeEach
    void setUp() {
        service = new PubSubService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                iam, new MutableClock(Instant.parse("2026-01-01T00:00:00Z")),
                Executors.newScheduledThreadPool(1), null, null, Duration.ZERO);
        service.createTopic(TOPIC);
    }

    @AfterEach
    void tearDown() {
        service.shutdownExecutors();
    }

    // A log sink holds the topic's policy lock while it publishes.
    @Test
    void aDeleteDuringAPublishUnderThePolicyLockWaitsForIt() throws Exception {
        FutureTask<Void> delete = new FutureTask<>(() -> service.deleteTopic(TOPIC), null);
        FutureTask<List<String>> publish = new FutureTask<>(() -> iam.withPolicyLocks(List.of(TOPIC), () -> {
            startAndAwait(delete);
            return service.publish(TOPIC, List.of(PubsubMessage.newBuilder()
                    .setData(ByteString.copyFromUtf8("logged")).build()));
        }));

        daemon(publish).start();

        assertEquals(1, publish.get(5, TimeUnit.SECONDS).size());
        delete.get(5, TimeUnit.SECONDS);
        assertThrows(GcpException.class, () -> service.getTopic(TOPIC));
    }

    private static void startAndAwait(Runnable call) {
        Thread thread = daemon(call);
        thread.start();
        try {
            ThreadStates.awaitBlockedOrDone(thread);
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    // A deadlock must fail the test and not keep the JVM alive.
    private static Thread daemon(Runnable call) {
        return Thread.ofPlatform().daemon().unstarted(call);
    }
}
