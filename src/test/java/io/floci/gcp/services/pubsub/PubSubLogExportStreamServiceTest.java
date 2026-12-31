package io.floci.gcp.services.pubsub;

import com.google.logging.v2.LogSink;
import com.google.protobuf.ByteString;
import com.google.pubsub.v1.PubsubMessage;
import io.floci.core.storage.InMemoryStorage;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.ProjectRegistry;
import io.floci.gcp.services.cloudlogging.CloudLoggingPubSubExporter;
import io.floci.gcp.services.cloudlogging.model.StoredLogEntry;
import io.floci.gcp.services.iam.IamResource;
import io.floci.gcp.services.iam.IamService;
import io.floci.gcp.services.iam.IamServices;
import io.floci.gcp.services.iam.authorization.IamAuthorizationService;
import io.floci.gcp.testing.ThreadStates;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A log sink that exports to a topic while a streaming pull of the topic is authorized in enforce mode. */
class PubSubLogExportStreamServiceTest {

    // The policy lock of this subscription comes before the one of its project.
    private static final String PROJECT = "projects/enf1";
    private static final String TOPIC = PROJECT + "/topics/logs";
    private static final String SUBSCRIPTION = PROJECT + "/subscriptions/logs-sub";

    private static final Set<Thread.State> BLOCKED_OR_DONE = Set.of(Thread.State.BLOCKED, Thread.State.TERMINATED);

    private final IamService iam = IamServices.inMemory();
    private PubSubService service;
    private CloudLoggingPubSubExporter exporter;

    @BeforeEach
    void setUp() {
        service = new PubSubService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                iam, new MutableClock(Instant.parse("2026-01-01T00:00:00Z")),
                Executors.newScheduledThreadPool(1), null, null, Duration.ZERO);
        service.createTopic(TOPIC);
        service.createSubscription(SUBSCRIPTION, TOPIC, 10);

        IamAuthorizationService authorization = mock(IamAuthorizationService.class);
        when(authorization.withPolicyLocks(any(IamResource.class), any())).thenAnswer(invocation ->
                iam.withPolicyLocks(List.of(TOPIC, PROJECT), invocation.<Supplier<?>>getArgument(1)::get));
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().pubsub().enabled()).thenReturn(true);
        exporter = new CloudLoggingPubSubExporter(service, authorization,
                new PubSubIamAuthorizationAdapter(service, null), mock(ProjectRegistry.class), config);
    }

    @AfterEach
    void tearDown() {
        service.shutdownExecutors();
    }

    @Test
    void anExportDoesNotWaitForAStreamThatIsBeingAuthorized() throws Exception {
        CountDownLatch delivered = new CountDownLatch(1);
        service.registerMessageListener(SUBSCRIPTION,
                () -> iam.withPolicyLocks(List.of(SUBSCRIPTION, PROJECT), () -> {
                    delivered.countDown();
                    return null;
                }));
        CountDownLatch authorizing = new CountDownLatch(1);
        FutureTask<Void> export = new FutureTask<>(() -> exporter.export(PROJECT, sink(), List.of(entry())), null);
        Thread exporting = daemon(export);
        // The stream takes the lock of the subscription, and the one of the project once the export is under way.
        FutureTask<Void> stream = new FutureTask<>(() -> iam.withPolicyLock(SUBSCRIPTION, () -> {
            authorizing.countDown();
            ThreadStates.awaitState(exporting, BLOCKED_OR_DONE, Duration.ofSeconds(5), "the export");
            return iam.withPolicyLock(PROJECT, () -> null);
        }));

        daemon(stream).start();
        assertTrue(authorizing.await(5, TimeUnit.SECONDS));
        exporting.start();

        export.get(5, TimeUnit.SECONDS);
        stream.get(5, TimeUnit.SECONDS);
        assertTrue(delivered.await(5, TimeUnit.SECONDS), "the stream was not told about the exported entry");
    }

    // Cloud Storage publishes its notifications under the policy locks of the bucket.
    @Test
    void aPublishUnderAnyPolicyLockWakesTheStreamsAfterIt() {
        List<String> steps = new ArrayList<>();
        service.registerMessageListener(SUBSCRIPTION, () -> steps.add("woken"));

        iam.withPolicyLock("bucket", () -> {
            service.publish(TOPIC, List.of(PubsubMessage.newBuilder()
                    .setData(ByteString.copyFromUtf8("stored")).build()));
            return steps.add("published");
        });

        assertEquals(List.of("published", "woken"), steps);
    }

    // A deadlock must fail the test and not keep the JVM alive.
    private static Thread daemon(Runnable call) {
        return Thread.ofPlatform().daemon().unstarted(call);
    }

    private static LogSink sink() {
        return LogSink.newBuilder().setName("to-topic").setDestination("pubsub.googleapis.com/" + TOPIC)
                .setWriterIdentity("serviceAccount:logs@example.test").build();
    }

    private static StoredLogEntry entry() {
        StoredLogEntry entry = new StoredLogEntry();
        entry.setLogName(PROJECT + "/logs/app");
        entry.setTextPayload("logged");
        entry.setSeverity("ERROR");
        entry.setTimestamp("2026-01-01T00:00:00Z");
        entry.setReceiveTimestamp("2026-01-01T00:00:00Z");
        return entry;
    }
}
