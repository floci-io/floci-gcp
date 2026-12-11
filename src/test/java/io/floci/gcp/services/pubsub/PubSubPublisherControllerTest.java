package io.floci.gcp.services.pubsub;

import com.google.protobuf.Duration;
import com.google.protobuf.FieldMask;
import com.google.pubsub.v1.GetTopicRequest;
import com.google.pubsub.v1.ListTopicsRequest;
import com.google.pubsub.v1.ListTopicsResponse;
import com.google.pubsub.v1.Topic;
import com.google.pubsub.v1.UpdateTopicRequest;
import io.floci.core.storage.InMemoryStorage;
import io.floci.gcp.services.iam.IamServices;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

class PubSubPublisherControllerTest {

    private static final String TOPIC = "projects/p1/topics/t1";
    private static final Duration THREE_DAYS = Duration.newBuilder().setSeconds(259200).build();

    private PubSubService service;
    private PubSubPublisherController controller;

    @BeforeEach
    void setUp() {
        service = new PubSubService(
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                IamServices.inMemory(),
                new MutableClock(Instant.parse("2026-01-01T00:00:00Z")));
        controller = new PubSubPublisherController(service);
    }

    @Test
    void createTopicKeepsAndReturnsLabelsAndMessageRetention() {
        Topic created = createTopic(Topic.newBuilder().setName(TOPIC)
                .putLabels("env", "local").setMessageRetentionDuration(THREE_DAYS).build());

        assertEquals(Map.of("env", "local"), created.getLabelsMap());
        assertEquals(THREE_DAYS, created.getMessageRetentionDuration());
        assertEquals(Map.of("env", "local"), service.getTopic(TOPIC).getLabels());
        assertEquals("259200s", service.getTopic(TOPIC).getMessageRetentionDuration());
    }

    @Test
    void createTopicWithoutOptionalFieldsReturnsOnlyTheName() {
        Topic created = createTopic(Topic.newBuilder().setName(TOPIC).build());

        assertEquals(Topic.newBuilder().setName(TOPIC).build(), created);
    }

    @Test
    void getTopicReturnsLabelsAndMessageRetention() {
        service.createTopic(TOPIC, Map.of("env", "local"), "259200s");
        Recorder<Topic> recorder = new Recorder<>();

        controller.getTopic(GetTopicRequest.newBuilder().setTopic(TOPIC).build(), recorder);

        assertEquals(Map.of("env", "local"), recorder.only().getLabelsMap());
        assertEquals(THREE_DAYS, recorder.only().getMessageRetentionDuration());
    }

    @Test
    void listTopicsReturnsLabelsAndMessageRetention() {
        service.createTopic(TOPIC, Map.of("env", "local"), "259200s");
        Recorder<ListTopicsResponse> recorder = new Recorder<>();

        controller.listTopics(ListTopicsRequest.newBuilder().setProject("projects/p1").build(), recorder);

        Topic listed = recorder.only().getTopics(0);
        assertEquals(Map.of("env", "local"), listed.getLabelsMap());
        assertEquals(THREE_DAYS, listed.getMessageRetentionDuration());
    }

    @Test
    void updateTopicReturnsTheUpdatedFields() {
        service.createTopic(TOPIC);

        Topic updated = updateTopic(Topic.newBuilder().setName(TOPIC)
                .putLabels("env", "local").setMessageRetentionDuration(THREE_DAYS).build(),
                "labels", "message_retention_duration");

        assertEquals(Map.of("env", "local"), updated.getLabelsMap());
        assertEquals(THREE_DAYS, updated.getMessageRetentionDuration());
    }

    @Test
    void updateTopicClearsMessageRetentionNamedInTheMaskButNotSet() {
        service.createTopic(TOPIC, Map.of("env", "local"), "259200s");

        Topic updated = updateTopic(Topic.newBuilder().setName(TOPIC).build(), "message_retention_duration");

        assertFalse(updated.hasMessageRetentionDuration());
        assertEquals(Map.of("env", "local"), updated.getLabelsMap());
        assertNull(service.getTopic(TOPIC).getMessageRetentionDuration());
    }

    private Topic createTopic(Topic request) {
        Recorder<Topic> recorder = new Recorder<>();
        controller.createTopic(request, recorder);
        return recorder.only();
    }

    private Topic updateTopic(Topic topic, String... maskPaths) {
        Recorder<Topic> recorder = new Recorder<>();
        controller.updateTopic(UpdateTopicRequest.newBuilder().setTopic(topic)
                .setUpdateMask(FieldMask.newBuilder().addAllPaths(List.of(maskPaths))).build(), recorder);
        return recorder.only();
    }

    private static final class Recorder<T> implements StreamObserver<T> {
        private final List<T> values = new ArrayList<>();

        @Override
        public void onNext(T value) {
            values.add(value);
        }

        @Override
        public void onError(Throwable t) {
            throw new AssertionError(t);
        }

        @Override
        public void onCompleted() {
        }

        T only() {
            assertEquals(1, values.size());
            return values.getFirst();
        }
    }
}
