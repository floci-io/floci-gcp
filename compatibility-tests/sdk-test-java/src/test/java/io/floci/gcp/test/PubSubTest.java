package io.floci.gcp.test;

import com.google.api.client.http.javanet.NetHttpTransport;
import com.google.api.client.json.gson.GsonFactory;
import com.google.api.core.ApiFuture;
import com.google.api.core.ApiFutures;
import com.google.api.gax.core.NoCredentialsProvider;
import com.google.api.gax.grpc.GrpcTransportChannel;
import com.google.api.gax.rpc.BidiStream;
import com.google.api.gax.rpc.FailedPreconditionException;
import com.google.api.gax.rpc.FixedTransportChannelProvider;
import com.google.api.gax.rpc.InvalidArgumentException;
import com.google.api.gax.rpc.NotFoundException;
import com.google.api.gax.rpc.PermissionDeniedException;
import com.google.api.gax.rpc.TransportChannelProvider;
import com.google.api.services.pubsub.Pubsub;
import com.google.cloud.pubsub.v1.MessageReceiver;
import com.google.cloud.pubsub.v1.Publisher;
import com.google.cloud.pubsub.v1.Subscriber;
import com.google.cloud.pubsub.v1.SubscriptionAdminClient;
import com.google.cloud.pubsub.v1.SubscriptionAdminSettings;
import com.google.cloud.pubsub.v1.TopicAdminClient;
import com.google.cloud.pubsub.v1.TopicAdminSettings;
import com.google.cloud.pubsub.v1.stub.GrpcSubscriberStub;
import com.google.cloud.pubsub.v1.stub.SubscriberStubSettings;
import com.google.cloud.storage.Blob;
import com.google.cloud.storage.BucketInfo;
import com.google.cloud.storage.Storage;
import com.google.iam.v1.Binding;
import com.google.iam.v1.GetIamPolicyRequest;
import com.google.iam.v1.Policy;
import com.google.iam.v1.SetIamPolicyRequest;
import com.google.iam.v1.TestIamPermissionsRequest;
import com.google.iam.v1.TestIamPermissionsResponse;
import com.google.protobuf.ByteString;
import com.google.protobuf.Duration;
import com.google.protobuf.FieldMask;
import com.google.pubsub.v1.AcknowledgeRequest;
import com.google.pubsub.v1.CloudStorageConfig;
import com.google.pubsub.v1.CreateSnapshotRequest;
import com.google.pubsub.v1.DeadLetterPolicy;
import com.google.pubsub.v1.DetachSubscriptionRequest;
import com.google.pubsub.v1.ExpirationPolicy;
import com.google.pubsub.v1.MessageStoragePolicy;
import com.google.pubsub.v1.ModifyAckDeadlineRequest;
import com.google.pubsub.v1.ModifyPushConfigRequest;
import com.google.pubsub.v1.ProjectSubscriptionName;
import com.google.pubsub.v1.ProjectTopicName;
import com.google.pubsub.v1.PubsubMessage;
import com.google.pubsub.v1.PullRequest;
import com.google.pubsub.v1.PullResponse;
import com.google.pubsub.v1.PushConfig;
import com.google.pubsub.v1.ReceivedMessage;
import com.google.pubsub.v1.RetryPolicy;
import com.google.pubsub.v1.SeekRequest;
import com.google.pubsub.v1.Snapshot;
import com.google.pubsub.v1.StreamingPullRequest;
import com.google.pubsub.v1.StreamingPullResponse;
import com.google.pubsub.v1.Subscription;
import com.google.pubsub.v1.Topic;
import com.google.pubsub.v1.UpdateSubscriptionRequest;
import com.google.pubsub.v1.UpdateTopicRequest;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PubSubTest {

    private static final String PROJECT_ID = TestFixtures.projectId();
    private static final String TOPIC_ID = TestFixtures.uniqueName("test-topic");
    private static final String SUBSCRIPTION_ID = TestFixtures.uniqueName("test-sub");

    private static ManagedChannel channel;
    private static TransportChannelProvider channelProvider;
    private static NoCredentialsProvider credentialsProvider;
    private static TopicAdminClient topicAdminClient;
    private static SubscriptionAdminClient subscriptionAdminClient;

    @BeforeAll
    static void setUp() throws IOException {
        String emulatorHost = System.getenv().getOrDefault("PUBSUB_EMULATOR_HOST", "localhost:4588");

        channel = ManagedChannelBuilder.forTarget(emulatorHost)
                .usePlaintext()
                .build();

        channelProvider = FixedTransportChannelProvider.create(
                GrpcTransportChannel.create(channel));
        credentialsProvider = NoCredentialsProvider.create();

        topicAdminClient = TopicAdminClient.create(
                TopicAdminSettings.newBuilder()
                        .setTransportChannelProvider(channelProvider)
                        .setCredentialsProvider(credentialsProvider)
                        .build());

        subscriptionAdminClient = SubscriptionAdminClient.create(
                SubscriptionAdminSettings.newBuilder()
                        .setTransportChannelProvider(channelProvider)
                        .setCredentialsProvider(credentialsProvider)
                        .build());
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (subscriptionAdminClient != null) {
            subscriptionAdminClient.close();
        }
        if (topicAdminClient != null) {
            topicAdminClient.close();
        }
        if (channel != null) {
            channel.shutdownNow();
            channel.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    @Order(1)
    void createTopic() {
        ProjectTopicName topicName = ProjectTopicName.of(PROJECT_ID, TOPIC_ID);
        Topic topic = topicAdminClient.createTopic(topicName);
        assertThat(topic.getName()).isEqualTo(topicName.toString());
    }

    @Test
    @Order(2)
    void createSubscription() {
        ProjectTopicName topicName = ProjectTopicName.of(PROJECT_ID, TOPIC_ID);
        ProjectSubscriptionName subscriptionName = ProjectSubscriptionName.of(PROJECT_ID, SUBSCRIPTION_ID);

        Subscription subscription = subscriptionAdminClient.createSubscription(
                subscriptionName,
                topicName,
                PushConfig.getDefaultInstance(),
                10);

        assertThat(subscription.getName()).isEqualTo(subscriptionName.toString());
        assertThat(subscription.getTopic()).isEqualTo(topicName.toString());
    }

    @Test
    @Order(3)
    void getTopic() {
        ProjectTopicName topicName = ProjectTopicName.of(PROJECT_ID, TOPIC_ID);
        Topic topic = topicAdminClient.getTopic(topicName);
        assertThat(topic.getName()).isEqualTo(topicName.toString());
    }

    @Test
    @Order(4)
    void listTopics() {
        List<String> topicNames = new ArrayList<>();
        topicAdminClient.listTopics("projects/" + PROJECT_ID)
                .iterateAll()
                .forEach(t -> topicNames.add(t.getName()));

        assertThat(topicNames).contains(ProjectTopicName.of(PROJECT_ID, TOPIC_ID).toString());
    }

    @Test
    @Order(5)
    void getSubscription() {
        ProjectSubscriptionName subscriptionName = ProjectSubscriptionName.of(PROJECT_ID, SUBSCRIPTION_ID);
        Subscription subscription = subscriptionAdminClient.getSubscription(subscriptionName);
        assertThat(subscription.getName()).isEqualTo(subscriptionName.toString());
        assertThat(subscription.getTopic()).isEqualTo(ProjectTopicName.of(PROJECT_ID, TOPIC_ID).toString());
        assertThat(subscription.hasPushConfig()).isTrue();
        assertThat(subscription.getPushConfig()).isEqualTo(PushConfig.getDefaultInstance());
    }

    @Test
    @Order(6)
    void listSubscriptions() {
        List<String> subscriptionNames = new ArrayList<>();
        subscriptionAdminClient.listSubscriptions("projects/" + PROJECT_ID)
                .iterateAll()
                .forEach(s -> subscriptionNames.add(s.getName()));

        assertThat(subscriptionNames).contains(ProjectSubscriptionName.of(PROJECT_ID, SUBSCRIPTION_ID).toString());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void restGetReturnsEmptyPushConfigForGrpcPullSubscription(boolean explicitPushConfig) throws IOException {
        ProjectTopicName topic = ProjectTopicName.of(PROJECT_ID, TestFixtures.uniqueName("rest-read-topic"));
        ProjectSubscriptionName sub = ProjectSubscriptionName.of(PROJECT_ID, TestFixtures.uniqueName("rest-read-sub"));
        Pubsub rest = new Pubsub.Builder(new NetHttpTransport(), GsonFactory.getDefaultInstance(), null)
                .setRootUrl(TestFixtures.endpoint() + "/").setApplicationName("pubsub-rest-readback").build();
        try {
            topicAdminClient.createTopic(topic);
            Subscription.Builder request = Subscription.newBuilder().setName(sub.toString()).setTopic(topic.toString());
            if (explicitPushConfig) {
                request.setPushConfig(PushConfig.getDefaultInstance());
            }
            subscriptionAdminClient.createSubscription(request.build());

            assertThat(rest.projects().subscriptions().get(sub.toString()).execute().getPushConfig()).isEmpty();
        } finally {
            deleteQuietly(sub, topic);
        }
    }

    @Test
    @Order(7)
    void publishMessages() throws Exception {
        ProjectTopicName topicName = ProjectTopicName.of(PROJECT_ID, TOPIC_ID);

        Publisher publisher = Publisher.newBuilder(topicName)
                .setChannelProvider(channelProvider)
                .setCredentialsProvider(credentialsProvider)
                .build();

        try {
            PubsubMessage message1 = PubsubMessage.newBuilder()
                    .setData(ByteString.copyFromUtf8("Hello, GCP Pub/Sub!"))
                    .putAllAttributes(Map.of("key1", "value1", "source", "test"))
                    .build();

            PubsubMessage message2 = PubsubMessage.newBuilder()
                    .setData(ByteString.copyFromUtf8("Second message"))
                    .putAllAttributes(Map.of("key2", "value2"))
                    .build();

            String messageId1 = publisher.publish(message1).get(10, TimeUnit.SECONDS);
            String messageId2 = publisher.publish(message2).get(10, TimeUnit.SECONDS);

            assertThat(messageId1).isNotBlank();
            assertThat(messageId2).isNotBlank();
            assertThat(messageId1).isNotEqualTo(messageId2);
        } finally {
            publisher.shutdown();
            publisher.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    @Order(8)
    void pullMessagesAndVerifyContent() throws IOException {
        ProjectSubscriptionName subscriptionName = ProjectSubscriptionName.of(PROJECT_ID, SUBSCRIPTION_ID);

        SubscriberStubSettings subscriberStubSettings = SubscriberStubSettings.newBuilder()
                .setTransportChannelProvider(channelProvider)
                .setCredentialsProvider(credentialsProvider)
                .build();

        try (GrpcSubscriberStub subscriberStub = GrpcSubscriberStub.create(subscriberStubSettings)) {
            PullRequest pullRequest = PullRequest.newBuilder()
                    .setSubscription(subscriptionName.toString())
                    .setMaxMessages(10)
                    .build();

            PullResponse pullResponse = subscriberStub.pullCallable().call(pullRequest);
            List<ReceivedMessage> receivedMessages = pullResponse.getReceivedMessagesList();

            assertThat(receivedMessages).hasSizeGreaterThanOrEqualTo(2);

            List<String> messageContents = new ArrayList<>();
            List<String> ackIds = new ArrayList<>();

            for (ReceivedMessage receivedMessage : receivedMessages) {
                messageContents.add(receivedMessage.getMessage().getData().toStringUtf8());
                ackIds.add(receivedMessage.getAckId());
            }

            assertThat(messageContents).contains("Hello, GCP Pub/Sub!", "Second message");

            AcknowledgeRequest acknowledgeRequest = AcknowledgeRequest.newBuilder()
                    .setSubscription(subscriptionName.toString())
                    .addAllAckIds(ackIds)
                    .build();
            subscriberStub.acknowledgeCallable().call(acknowledgeRequest);
        }
    }

    @Test
    @Order(9)
    void publishMultipleMessagesAndVerifyCount() throws Exception {
        ProjectTopicName topicName = ProjectTopicName.of(PROJECT_ID, TOPIC_ID);
        ProjectSubscriptionName subscriptionName = ProjectSubscriptionName.of(PROJECT_ID, SUBSCRIPTION_ID);

        Publisher publisher = Publisher.newBuilder(topicName)
                .setChannelProvider(channelProvider)
                .setCredentialsProvider(credentialsProvider)
                .build();

        try {
            for (int i = 1; i <= 3; i++) {
                publisher.publish(PubsubMessage.newBuilder()
                        .setData(ByteString.copyFromUtf8("batch-msg-" + i))
                        .build()).get(10, TimeUnit.SECONDS);
            }
        } finally {
            publisher.shutdown();
            publisher.awaitTermination(5, TimeUnit.SECONDS);
        }

        SubscriberStubSettings subscriberStubSettings = SubscriberStubSettings.newBuilder()
                .setTransportChannelProvider(channelProvider)
                .setCredentialsProvider(credentialsProvider)
                .build();

        try (GrpcSubscriberStub subscriberStub = GrpcSubscriberStub.create(subscriberStubSettings)) {
            PullResponse pullResponse = subscriberStub.pullCallable().call(
                    PullRequest.newBuilder()
                            .setSubscription(subscriptionName.toString())
                            .setMaxMessages(10)
                            .build());

            assertThat(pullResponse.getReceivedMessagesList()).hasSize(3);

            List<String> ackIds = pullResponse.getReceivedMessagesList().stream()
                    .map(ReceivedMessage::getAckId).toList();

            subscriberStub.acknowledgeCallable().call(
                    AcknowledgeRequest.newBuilder()
                            .setSubscription(subscriptionName.toString())
                            .addAllAckIds(ackIds)
                            .build());
        }
    }

    @Test
    @Order(10)
    void acknowledgeRemovesMessagesFromQueue() throws Exception {
        ProjectTopicName topicName = ProjectTopicName.of(PROJECT_ID, TOPIC_ID);
        ProjectSubscriptionName subscriptionName = ProjectSubscriptionName.of(PROJECT_ID, SUBSCRIPTION_ID);

        Publisher publisher = Publisher.newBuilder(topicName)
                .setChannelProvider(channelProvider)
                .setCredentialsProvider(credentialsProvider)
                .build();

        try {
            publisher.publish(PubsubMessage.newBuilder()
                    .setData(ByteString.copyFromUtf8("ack-test"))
                    .build()).get(10, TimeUnit.SECONDS);
        } finally {
            publisher.shutdown();
            publisher.awaitTermination(5, TimeUnit.SECONDS);
        }

        SubscriberStubSettings subscriberStubSettings = SubscriberStubSettings.newBuilder()
                .setTransportChannelProvider(channelProvider)
                .setCredentialsProvider(credentialsProvider)
                .build();

        try (GrpcSubscriberStub subscriberStub = GrpcSubscriberStub.create(subscriberStubSettings)) {
            PullRequest pullRequest = PullRequest.newBuilder()
                    .setSubscription(subscriptionName.toString())
                    .setMaxMessages(10)
                    .build();

            PullResponse pullResponse = subscriberStub.pullCallable().call(pullRequest);
            assertThat(pullResponse.getReceivedMessagesList()).isNotEmpty();

            List<String> ackIds = pullResponse.getReceivedMessagesList().stream()
                    .map(ReceivedMessage::getAckId).toList();

            subscriberStub.acknowledgeCallable().call(
                    AcknowledgeRequest.newBuilder()
                            .setSubscription(subscriptionName.toString())
                            .addAllAckIds(ackIds)
                            .build());

            PullResponse emptyResponse = subscriberStub.pullCallable().call(pullRequest);
            assertThat(emptyResponse.getReceivedMessagesList()).isEmpty();
        }
    }

    @Test
    @Order(11)
    void deleteSubscription() {
        ProjectSubscriptionName subscriptionName = ProjectSubscriptionName.of(PROJECT_ID, SUBSCRIPTION_ID);
        subscriptionAdminClient.deleteSubscription(subscriptionName);

        List<String> subscriptionNames = new ArrayList<>();
        subscriptionAdminClient
                .listSubscriptions("projects/" + PROJECT_ID)
                .iterateAll()
                .forEach(s -> subscriptionNames.add(s.getName()));

        assertThat(subscriptionNames).doesNotContain(subscriptionName.toString());
    }

    @Test
    @Order(12)
    void deleteTopic() {
        ProjectTopicName topicName = ProjectTopicName.of(PROJECT_ID, TOPIC_ID);
        topicAdminClient.deleteTopic(topicName);

        List<String> topicNames = new ArrayList<>();
        topicAdminClient
                .listTopics("projects/" + PROJECT_ID)
                .iterateAll()
                .forEach(t -> topicNames.add(t.getName()));

        assertThat(topicNames).doesNotContain(topicName.toString());
    }

    @Test
    @Order(14)
    void subscriptionFilterOnlyDeliversMatchingMessages() throws Exception {
        String topicId = TestFixtures.uniqueName("filter-topic");
        ProjectTopicName topicName = ProjectTopicName.of(PROJECT_ID, topicId);
        ProjectSubscriptionName filtered =
                ProjectSubscriptionName.of(PROJECT_ID, TestFixtures.uniqueName("filtered-sub"));
        ProjectSubscriptionName unfiltered =
                ProjectSubscriptionName.of(PROJECT_ID, TestFixtures.uniqueName("unfiltered-sub"));

        topicAdminClient.createTopic(topicName);
        subscriptionAdminClient.createSubscription(Subscription.newBuilder()
                .setName(filtered.toString())
                .setTopic(topicName.toString())
                .setAckDeadlineSeconds(10)
                .setFilter("attributes.event_type = \"ocr-invoice\"")
                .build());
        subscriptionAdminClient.createSubscription(
                unfiltered, topicName, PushConfig.getDefaultInstance(), 10);

        try {
            assertThat(subscriptionAdminClient.getSubscription(filtered).getFilter())
                    .isEqualTo("attributes.event_type = \"ocr-invoice\"");

            Publisher publisher = Publisher.newBuilder(topicName)
                    .setChannelProvider(channelProvider)
                    .setCredentialsProvider(credentialsProvider)
                    .build();
            try {
                publisher.publish(PubsubMessage.newBuilder()
                        .setData(ByteString.copyFromUtf8("excluded"))
                        .putAttributes("event_type", "portal.upload")
                        .build()).get(10, TimeUnit.SECONDS);
                publisher.publish(PubsubMessage.newBuilder()
                        .setData(ByteString.copyFromUtf8("included"))
                        .putAttributes("event_type", "ocr-invoice")
                        .build()).get(10, TimeUnit.SECONDS);
            } finally {
                publisher.shutdown();
                publisher.awaitTermination(5, TimeUnit.SECONDS);
            }

            SubscriberStubSettings subscriberStubSettings = SubscriberStubSettings.newBuilder()
                    .setTransportChannelProvider(channelProvider)
                    .setCredentialsProvider(credentialsProvider)
                    .build();

            try (GrpcSubscriberStub subscriberStub = GrpcSubscriberStub.create(subscriberStubSettings)) {
                PullResponse filteredResponse = subscriberStub.pullCallable().call(PullRequest.newBuilder()
                        .setSubscription(filtered.toString())
                        .setMaxMessages(10)
                        .build());

                assertThat(filteredResponse.getReceivedMessagesList()).hasSize(1);
                assertThat(filteredResponse.getReceivedMessages(0).getMessage().getData().toStringUtf8())
                        .isEqualTo("included");

                PullResponse unfilteredResponse = subscriberStub.pullCallable().call(PullRequest.newBuilder()
                        .setSubscription(unfiltered.toString())
                        .setMaxMessages(10)
                        .build());

                assertThat(unfilteredResponse.getReceivedMessagesList()).hasSize(2);
            }
        } finally {
            try { subscriptionAdminClient.deleteSubscription(filtered); } catch (Exception ignored) {}
            try { subscriptionAdminClient.deleteSubscription(unfiltered); } catch (Exception ignored) {}
            try { topicAdminClient.deleteTopic(topicName); } catch (Exception ignored) {}
        }
    }

    @Test
    @Order(15)
    void hasPrefixFilterOnlyDeliversMatchingMessages() throws Exception {
        String topicId = TestFixtures.uniqueName("prefix-topic");
        ProjectTopicName topicName = ProjectTopicName.of(PROJECT_ID, topicId);
        ProjectSubscriptionName subName =
                ProjectSubscriptionName.of(PROJECT_ID, TestFixtures.uniqueName("prefix-sub"));

        topicAdminClient.createTopic(topicName);
        subscriptionAdminClient.createSubscription(Subscription.newBuilder()
                .setName(subName.toString())
                .setTopic(topicName.toString())
                .setAckDeadlineSeconds(10)
                .setFilter("hasPrefix(attributes.event_type, \"portal.\")")
                .build());

        try {
            Publisher publisher = Publisher.newBuilder(topicName)
                    .setChannelProvider(channelProvider)
                    .setCredentialsProvider(credentialsProvider)
                    .build();
            try {
                publisher.publish(PubsubMessage.newBuilder()
                        .setData(ByteString.copyFromUtf8("excluded"))
                        .putAttributes("event_type", "ocr-invoice")
                        .build()).get(10, TimeUnit.SECONDS);
                publisher.publish(PubsubMessage.newBuilder()
                        .setData(ByteString.copyFromUtf8("included"))
                        .putAttributes("event_type", "portal.upload")
                        .build()).get(10, TimeUnit.SECONDS);
            } finally {
                publisher.shutdown();
                publisher.awaitTermination(5, TimeUnit.SECONDS);
            }

            SubscriberStubSettings subscriberStubSettings = SubscriberStubSettings.newBuilder()
                    .setTransportChannelProvider(channelProvider)
                    .setCredentialsProvider(credentialsProvider)
                    .build();

            try (GrpcSubscriberStub subscriberStub = GrpcSubscriberStub.create(subscriberStubSettings)) {
                PullResponse response = subscriberStub.pullCallable().call(PullRequest.newBuilder()
                        .setSubscription(subName.toString())
                        .setMaxMessages(10)
                        .build());

                assertThat(response.getReceivedMessagesList()).hasSize(1);
                assertThat(response.getReceivedMessages(0).getMessage().getData().toStringUtf8())
                        .isEqualTo("included");
            }
        } finally {
            try { subscriptionAdminClient.deleteSubscription(subName); } catch (Exception ignored) {}
            try { topicAdminClient.deleteTopic(topicName); } catch (Exception ignored) {}
        }
    }

    @Test
    @Order(16)
    void unparseableFilterIsRejected() {
        String topicId = TestFixtures.uniqueName("bad-filter-topic");
        ProjectTopicName topicName = ProjectTopicName.of(PROJECT_ID, topicId);
        ProjectSubscriptionName subName =
                ProjectSubscriptionName.of(PROJECT_ID, TestFixtures.uniqueName("bad-filter-sub"));

        topicAdminClient.createTopic(topicName);
        try {
            assertThatThrownBy(() -> subscriptionAdminClient.createSubscription(Subscription.newBuilder()
                    .setName(subName.toString())
                    .setTopic(topicName.toString())
                    .setAckDeadlineSeconds(10)
                    .setFilter("this is not a filter (((")
                    .build()))
                    .isInstanceOf(InvalidArgumentException.class);
        } finally {
            try { subscriptionAdminClient.deleteSubscription(subName); } catch (Exception ignored) {}
            try { topicAdminClient.deleteTopic(topicName); } catch (Exception ignored) {}
        }
    }

    @Test
    @Order(17)
    void filterCannotBeModifiedAfterCreation() {
        String topicId = TestFixtures.uniqueName("immutable-filter-topic");
        ProjectTopicName topicName = ProjectTopicName.of(PROJECT_ID, topicId);
        ProjectSubscriptionName subName =
                ProjectSubscriptionName.of(PROJECT_ID, TestFixtures.uniqueName("immutable-filter-sub"));

        topicAdminClient.createTopic(topicName);
        subscriptionAdminClient.createSubscription(Subscription.newBuilder()
                .setName(subName.toString())
                .setTopic(topicName.toString())
                .setAckDeadlineSeconds(10)
                .setFilter("attributes.event_type = \"a\"")
                .build());

        try {
            assertThatThrownBy(() -> subscriptionAdminClient.updateSubscription(
                    UpdateSubscriptionRequest.newBuilder()
                            .setSubscription(Subscription.newBuilder()
                                    .setName(subName.toString())
                                    .setFilter("attributes.event_type = \"b\"")
                                    .build())
                            .setUpdateMask(FieldMask.newBuilder().addPaths("filter").build())
                            .build()))
                    .isInstanceOf(InvalidArgumentException.class);

            assertThatThrownBy(() -> subscriptionAdminClient.updateSubscription(
                    UpdateSubscriptionRequest.newBuilder()
                            .setSubscription(Subscription.newBuilder()
                                    .setName(subName.toString())
                                    .setFilter("attributes.event_type = \"a\"")
                                    .build())
                            .setUpdateMask(FieldMask.newBuilder().addPaths("filter").build())
                            .build()))
                    .as("GCP rejects filter in the update mask even when the value is unchanged")
                    .isInstanceOf(InvalidArgumentException.class);

            assertThat(subscriptionAdminClient.getSubscription(subName).getFilter())
                    .isEqualTo("attributes.event_type = \"a\"");

            Subscription relabelled = subscriptionAdminClient.updateSubscription(
                    UpdateSubscriptionRequest.newBuilder()
                            .setSubscription(Subscription.newBuilder()
                                    .setName(subName.toString())
                                    .putLabels("env", "local")
                                    .build())
                            .setUpdateMask(FieldMask.newBuilder().addPaths("labels").build())
                            .build());

            assertThat(relabelled.getLabelsMap()).containsEntry("env", "local");
            assertThat(relabelled.getFilter()).isEqualTo("attributes.event_type = \"a\"");
        } finally {
            try { subscriptionAdminClient.deleteSubscription(subName); } catch (Exception ignored) {}
            try { topicAdminClient.deleteTopic(topicName); } catch (Exception ignored) {}
        }
    }

    @Test
    @Order(18)
    void iamPolicyRoundTripOnTopicAndSubscription() {
        String topicId = TestFixtures.uniqueName("iam-topic");
        String subId = TestFixtures.uniqueName("iam-sub");
        ProjectTopicName topicName = ProjectTopicName.of(PROJECT_ID, topicId);
        ProjectSubscriptionName subName = ProjectSubscriptionName.of(PROJECT_ID, subId);

        topicAdminClient.createTopic(topicName);
        subscriptionAdminClient.createSubscription(
                subName, topicName, PushConfig.getDefaultInstance(), 10);
        try {
            Policy unset = topicAdminClient.getIamPolicy(GetIamPolicyRequest.newBuilder()
                    .setResource(topicName.toString()).build());
            assertThat(unset.getBindingsList()).isEmpty();
            assertThat(unset.getVersion()).isZero();

            Policy granted = topicAdminClient.setIamPolicy(SetIamPolicyRequest.newBuilder()
                    .setResource(topicName.toString())
                    .setPolicy(Policy.newBuilder()
                            .addBindings(Binding.newBuilder()
                                    .setRole("roles/pubsub.publisher")
                                    .addMembers("serviceAccount:worker@" + PROJECT_ID
                                            + ".iam.gserviceaccount.com"))
                            .build())
                    .build());
            assertThat(granted.getEtag().toStringUtf8()).isNotEmpty();

            Policy readBack = topicAdminClient.getIamPolicy(GetIamPolicyRequest.newBuilder()
                    .setResource(topicName.toString()).build());
            assertThat(readBack.getBindingsList()).isEqualTo(granted.getBindingsList());
            assertThat(readBack.getEtag()).isEqualTo(granted.getEtag());

            Policy subPolicy = subscriptionAdminClient.getIamPolicy(GetIamPolicyRequest.newBuilder()
                    .setResource(subName.toString()).build());
            assertThat(subPolicy.getBindingsList()).isEmpty();
            assertThat(subPolicy.getVersion()).isZero();

            TestIamPermissionsResponse perms = topicAdminClient.testIamPermissions(
                    TestIamPermissionsRequest.newBuilder()
                            .setResource(topicName.toString())
                            .addPermissions("pubsub.topics.publish")
                            .build());
            assertThat(perms.getPermissionsList()).containsExactly("pubsub.topics.publish");
            assertThatThrownBy(() -> topicAdminClient.testIamPermissions(TestIamPermissionsRequest.newBuilder()
                    .setResource(topicName.toString()).addPermissions("pubsub.subscriptions.consume").build()))
                    .isInstanceOf(InvalidArgumentException.class)
                    .hasMessageContaining("Permission pubsub.subscriptions.consume is not valid for this resource.");
        } finally {
            try { subscriptionAdminClient.deleteSubscription(subName); } catch (Exception ignored) {}
            try { topicAdminClient.deleteTopic(topicName); } catch (Exception ignored) {}
        }
    }

    @Test
    @Order(19)
    void iamPolicyOnMissingTopicIsNotFound() {
        ProjectTopicName missing = ProjectTopicName.of(PROJECT_ID, TestFixtures.uniqueName("iam-missing"));
        assertThatThrownBy(() -> topicAdminClient.getIamPolicy(GetIamPolicyRequest.newBuilder()
                .setResource(missing.toString()).build()))
                .isInstanceOf(NotFoundException.class);

        assertThatThrownBy(() -> topicAdminClient.testIamPermissions(TestIamPermissionsRequest.newBuilder()
                .setResource(missing.toString()).addPermissions("pubsub.topics.publish").build()))
                .isInstanceOf(NotFoundException.class);
    }

    @Test
    @Order(13)
    void detachSubscription() {
        String topicId = TestFixtures.uniqueName("detach-topic");
        String subId = TestFixtures.uniqueName("detach-sub");
        ProjectTopicName topicName = ProjectTopicName.of(PROJECT_ID, topicId);
        ProjectSubscriptionName subName = ProjectSubscriptionName.of(PROJECT_ID, subId);

        topicAdminClient.createTopic(topicName);
        subscriptionAdminClient.createSubscription(
                subName, topicName, PushConfig.getDefaultInstance(), 10);
        try {
            assertThat(subscriptionAdminClient.getSubscription(subName).getDetached()).isFalse();

            topicAdminClient.detachSubscription(DetachSubscriptionRequest.newBuilder()
                    .setSubscription(subName.toString())
                    .build());

            assertThat(subscriptionAdminClient.getSubscription(subName).getDetached()).isTrue();
            assertThatThrownBy(() -> subscriptionAdminClient.pull(subName, 1))
                    .isInstanceOf(FailedPreconditionException.class).hasMessageContaining("detached subscriptions");
            assertThatThrownBy(() -> topicAdminClient.detachSubscription(DetachSubscriptionRequest.newBuilder()
                    .setSubscription(subName.toString())
                    .build()))
                    .isInstanceOf(FailedPreconditionException.class).hasMessageContaining("detached subscriptions");
        } finally {
            try { subscriptionAdminClient.deleteSubscription(subName); } catch (Exception ignored) {}
            try { topicAdminClient.deleteTopic(topicName); } catch (Exception ignored) {}
        }
    }

    @Test
    @Order(20)
    void modifyAckDeadlineWithZeroRedeliversTheMessage() throws Exception {
        String topicId = TestFixtures.uniqueName("nack-topic");
        String subId = TestFixtures.uniqueName("nack-sub");
        ProjectTopicName topicName = ProjectTopicName.of(PROJECT_ID, topicId);
        ProjectSubscriptionName subName = ProjectSubscriptionName.of(PROJECT_ID, subId);

        topicAdminClient.createTopic(topicName);
        subscriptionAdminClient.createSubscription(
                subName, topicName, PushConfig.getDefaultInstance(), 60);
        try {
            publishOne(topicName, "nack-me");

            SubscriberStubSettings subscriberStubSettings = SubscriberStubSettings.newBuilder()
                    .setTransportChannelProvider(channelProvider)
                    .setCredentialsProvider(credentialsProvider)
                    .build();
            try (GrpcSubscriberStub subscriberStub = GrpcSubscriberStub.create(subscriberStubSettings)) {
                PullRequest pullRequest = PullRequest.newBuilder()
                        .setSubscription(subName.toString())
                        .setMaxMessages(1)
                        .build();
                PullResponse first = subscriberStub.pullCallable().call(pullRequest);
                assertThat(first.getReceivedMessagesList()).hasSize(1);
                ReceivedMessage received = first.getReceivedMessages(0);

                subscriberStub.modifyAckDeadlineCallable().call(ModifyAckDeadlineRequest.newBuilder()
                        .setSubscription(subName.toString())
                        .addAckIds(received.getAckId())
                        .setAckDeadlineSeconds(600)
                        .build());
                assertThat(subscriberStub.pullCallable().call(pullRequest).getReceivedMessagesList()).isEmpty();

                subscriberStub.modifyAckDeadlineCallable().call(ModifyAckDeadlineRequest.newBuilder()
                        .setSubscription(subName.toString())
                        .addAckIds(received.getAckId())
                        .setAckDeadlineSeconds(0)
                        .build());
                PullResponse redelivered = subscriberStub.pullCallable().call(pullRequest);
                assertThat(redelivered.getReceivedMessagesList()).hasSize(1);
                assertThat(redelivered.getReceivedMessages(0).getMessage().getMessageId())
                        .isEqualTo(received.getMessage().getMessageId());
                assertThat(redelivered.getReceivedMessages(0).getAckId()).isNotEqualTo(received.getAckId());

                assertThatThrownBy(() -> subscriberStub.modifyAckDeadlineCallable().call(
                        ModifyAckDeadlineRequest.newBuilder()
                                .setSubscription(subName.toString())
                                .addAckIds(received.getAckId())
                                .setAckDeadlineSeconds(601)
                                .build()))
                        .isInstanceOf(InvalidArgumentException.class)
                        .hasMessageContaining("The ack deadline must be between 0 and 600 seconds.");
            }
        } finally {
            deleteQuietly(subName, topicName);
        }
    }

    @Test
    @Order(26)
    void nineMegabyteMessageIsPublishedAndPulled() throws Exception {
        String topicId = TestFixtures.uniqueName("large-topic");
        String subId = TestFixtures.uniqueName("large-sub");
        ProjectTopicName topicName = ProjectTopicName.of(PROJECT_ID, topicId);
        ProjectSubscriptionName subName = ProjectSubscriptionName.of(PROJECT_ID, subId);
        ByteString data = ByteString.copyFrom(new byte[9_000_000]);

        // The shared channel keeps gRPC's 4 MiB inbound default, too small for the pull response.
        ManagedChannel largeChannel = ManagedChannelBuilder
                .forTarget(System.getenv().getOrDefault("PUBSUB_EMULATOR_HOST", "localhost:4588"))
                .usePlaintext()
                .maxInboundMessageSize(20 * 1024 * 1024)
                .build();
        TransportChannelProvider largeChannelProvider = FixedTransportChannelProvider.create(
                GrpcTransportChannel.create(largeChannel));
        try {
            topicAdminClient.createTopic(topicName);
            subscriptionAdminClient.createSubscription(
                    subName, topicName, PushConfig.getDefaultInstance(), 60);
            topicAdminClient.publish(topicName, List.of(PubsubMessage.newBuilder().setData(data).build()));

            SubscriberStubSettings subscriberStubSettings = SubscriberStubSettings.newBuilder()
                    .setTransportChannelProvider(largeChannelProvider)
                    .setCredentialsProvider(credentialsProvider)
                    .build();
            try (GrpcSubscriberStub subscriberStub = GrpcSubscriberStub.create(subscriberStubSettings)) {
                PullResponse pulled = subscriberStub.pullCallable().call(PullRequest.newBuilder()
                        .setSubscription(subName.toString())
                        .setMaxMessages(1)
                        .build());
                assertThat(pulled.getReceivedMessagesList()).hasSize(1);
                assertThat(pulled.getReceivedMessages(0).getMessage().getData()).isEqualTo(data);
            }
        } finally {
            deleteQuietly(subName, topicName);
            largeChannel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    @Order(27)
    void publishRequestOverTenMillionBytesIsRefused() {
        String topicId = TestFixtures.uniqueName("oversize-topic");
        ProjectTopicName topicName = ProjectTopicName.of(PROJECT_ID, topicId);
        PubsubMessage tooLarge = PubsubMessage.newBuilder()
                .setData(ByteString.copyFrom(new byte[10_000_000])).build();

        topicAdminClient.createTopic(topicName);
        try {
            assertThatThrownBy(() -> topicAdminClient.publish(topicName, List.of(tooLarge)))
                    .isInstanceOf(InvalidArgumentException.class)
                    .hasMessageContaining("The value for request_size is too large.")
                    .hasMessageContaining("the maximum value is 10000000.");
        } finally {
            try {
                topicAdminClient.deleteTopic(topicName);
            } catch (Exception ignored) {
                // Cleanup after the assertions; the name is unique per run, so a leftover cannot affect another test.
            }
        }
    }

    @Test
    @Order(21)
    void streamingSubscriberNackRedeliversTheMessage() throws Exception {
        String topicId = TestFixtures.uniqueName("nack-stream-topic");
        String subId = TestFixtures.uniqueName("nack-stream-sub");
        ProjectTopicName topicName = ProjectTopicName.of(PROJECT_ID, topicId);
        ProjectSubscriptionName subName = ProjectSubscriptionName.of(PROJECT_ID, subId);

        topicAdminClient.createTopic(topicName);
        subscriptionAdminClient.createSubscription(
                subName, topicName, PushConfig.getDefaultInstance(), 60);

        AtomicInteger deliveries = new AtomicInteger();
        CompletableFuture<PubsubMessage> redelivered = new CompletableFuture<>();
        MessageReceiver receiver = (message, consumer) -> {
            if (deliveries.incrementAndGet() == 1) {
                consumer.nack();
            } else {
                consumer.ack();
                redelivered.complete(message);
            }
        };
        Subscriber subscriber = Subscriber.newBuilder(subName.toString(), receiver)
                .setChannelProvider(channelProvider)
                .setCredentialsProvider(credentialsProvider)
                .build();
        subscriber.startAsync().awaitRunning();
        try {
            publishOne(topicName, "nack-stream");

            PubsubMessage message = redelivered.get(30, TimeUnit.SECONDS);
            assertThat(message.getData().toStringUtf8()).isEqualTo("nack-stream");
            assertThat(deliveries.get()).isEqualTo(2);
        } finally {
            subscriber.stopAsync().awaitTerminated(10, TimeUnit.SECONDS);
            deleteQuietly(subName, topicName);
        }
    }

    @Test
    @Order(22)
    void unackedMessageIsRedeliveredAfterTheAckDeadline() throws Exception {
        String topicId = TestFixtures.uniqueName("expiry-topic");
        String subId = TestFixtures.uniqueName("expiry-sub");
        ProjectTopicName topicName = ProjectTopicName.of(PROJECT_ID, topicId);
        ProjectSubscriptionName subName = ProjectSubscriptionName.of(PROJECT_ID, subId);

        topicAdminClient.createTopic(topicName);
        subscriptionAdminClient.createSubscription(
                subName, topicName, PushConfig.getDefaultInstance(), 10);
        try {
            publishOne(topicName, "expire-me");

            SubscriberStubSettings subscriberStubSettings = SubscriberStubSettings.newBuilder()
                    .setTransportChannelProvider(channelProvider)
                    .setCredentialsProvider(credentialsProvider)
                    .build();
            try (GrpcSubscriberStub subscriberStub = GrpcSubscriberStub.create(subscriberStubSettings)) {
                PullRequest pullRequest = PullRequest.newBuilder()
                        .setSubscription(subName.toString())
                        .setMaxMessages(1)
                        .build();
                PullResponse first = subscriberStub.pullCallable().call(pullRequest);
                assertThat(first.getReceivedMessagesList()).hasSize(1);
                ReceivedMessage received = first.getReceivedMessages(0);
                assertThat(subscriberStub.pullCallable().call(pullRequest).getReceivedMessagesList()).isEmpty();

                TimeUnit.SECONDS.sleep(12);

                PullResponse redelivered = subscriberStub.pullCallable().call(pullRequest);
                assertThat(redelivered.getReceivedMessagesList()).hasSize(1);
                assertThat(redelivered.getReceivedMessages(0).getMessage().getMessageId())
                        .isEqualTo(received.getMessage().getMessageId());
                assertThat(redelivered.getReceivedMessages(0).getAckId()).isNotEqualTo(received.getAckId());
            }
        } finally {
            deleteQuietly(subName, topicName);
        }
    }

    @Test
    @Order(23)
    void nackedMessageGoesToTheDeadLetterTopicAfterMaxDeliveryAttempts() throws Exception {
        ProjectTopicName topicName = ProjectTopicName.of(PROJECT_ID, TestFixtures.uniqueName("dlq-source-topic"));
        ProjectTopicName deadLetterTopicName = ProjectTopicName.of(PROJECT_ID, TestFixtures.uniqueName("dlq-topic"));
        ProjectSubscriptionName subName = ProjectSubscriptionName.of(PROJECT_ID, TestFixtures.uniqueName("dlq-source-sub"));
        ProjectSubscriptionName deadLetterSubName = ProjectSubscriptionName.of(PROJECT_ID, TestFixtures.uniqueName("dlq-sub"));

        topicAdminClient.createTopic(topicName);
        topicAdminClient.createTopic(deadLetterTopicName);
        subscriptionAdminClient.createSubscription(
                deadLetterSubName, deadLetterTopicName, PushConfig.getDefaultInstance(), 60);
        Subscription created = subscriptionAdminClient.createSubscription(Subscription.newBuilder()
                .setName(subName.toString())
                .setTopic(topicName.toString())
                .setAckDeadlineSeconds(60)
                .setDeadLetterPolicy(DeadLetterPolicy.newBuilder()
                        .setDeadLetterTopic(deadLetterTopicName.toString()))
                .build());
        try {
            assertThat(created.getDeadLetterPolicy().getMaxDeliveryAttempts()).isEqualTo(5);
            publishOne(topicName, "poison");

            SubscriberStubSettings subscriberStubSettings = SubscriberStubSettings.newBuilder()
                    .setTransportChannelProvider(channelProvider)
                    .setCredentialsProvider(credentialsProvider)
                    .build();
            try (GrpcSubscriberStub subscriberStub = GrpcSubscriberStub.create(subscriberStubSettings)) {
                PullRequest pullRequest = PullRequest.newBuilder()
                        .setSubscription(subName.toString())
                        .setMaxMessages(1)
                        .build();
                for (int attempt = 1; attempt <= 5; attempt++) {
                    PullResponse response = subscriberStub.pullCallable().call(pullRequest);
                    assertThat(response.getReceivedMessagesList()).hasSize(1);
                    ReceivedMessage received = response.getReceivedMessages(0);
                    assertThat(received.getDeliveryAttempt()).isEqualTo(attempt);
                    subscriberStub.modifyAckDeadlineCallable().call(ModifyAckDeadlineRequest.newBuilder()
                            .setSubscription(subName.toString())
                            .addAckIds(received.getAckId())
                            .setAckDeadlineSeconds(0)
                            .build());
                }
                assertThat(subscriberStub.pullCallable().call(pullRequest).getReceivedMessagesList()).isEmpty();

                PullResponse dead = subscriberStub.pullCallable().call(PullRequest.newBuilder()
                        .setSubscription(deadLetterSubName.toString())
                        .setMaxMessages(1)
                        .build());
                assertThat(dead.getReceivedMessagesList()).hasSize(1);
                PubsubMessage deadLetter = dead.getReceivedMessages(0).getMessage();
                assertThat(deadLetter.getData().toStringUtf8()).isEqualTo("poison");
                assertThat(deadLetter.getAttributesMap())
                        .containsEntry("CloudPubSubDeadLetterSourceDeliveryCount", "5")
                        .containsEntry("CloudPubSubDeadLetterSourceSubscription", subName.getSubscription())
                        .containsEntry("CloudPubSubDeadLetterSourceSubscriptionProject", PROJECT_ID)
                        .containsKey("CloudPubSubDeadLetterSourceTopicPublishTime");
            }
        } finally {
            deleteQuietly(subName, topicName);
            deleteQuietly(deadLetterSubName, deadLetterTopicName);
        }
    }

    private static void deleteQuietly(ProjectSubscriptionName subName, ProjectTopicName topicName) {
        try {
            subscriptionAdminClient.deleteSubscription(subName);
        } catch (Exception ignored) {
            // Cleanup after the assertions; the names are unique per run, so a leftover cannot affect another test.
        }
        try {
            topicAdminClient.deleteTopic(topicName);
        } catch (Exception ignored) {
            // Same as above.
        }
    }

    @Test
    void pushConfigWithoutAWrapperRoundTripsAndIsCleared() {
        ProjectTopicName topic = ProjectTopicName.of(PROJECT_ID, TestFixtures.uniqueName("no-wrapper-topic"));
        ProjectSubscriptionName sub = ProjectSubscriptionName.of(PROJECT_ID, TestFixtures.uniqueName("no-wrapper-sub"));
        PushConfig unwrapped = PushConfig.newBuilder().setPushEndpoint("http://127.0.0.1:1/hook")
                .setNoWrapper(PushConfig.NoWrapper.newBuilder().setWriteMetadata(true)).build();
        try {
            topicAdminClient.createTopic(topic);
            subscriptionAdminClient.createSubscription(sub, topic, unwrapped, 10);
            assertThat(subscriptionAdminClient.getSubscription(sub).getPushConfig()).isEqualTo(unwrapped);

            PushConfig wrapped = PushConfig.newBuilder().setPushEndpoint("http://127.0.0.1:1/hook").build();
            subscriptionAdminClient.modifyPushConfig(sub, wrapped);
            assertThat(subscriptionAdminClient.getSubscription(sub).getPushConfig()).isEqualTo(wrapped);
        } finally {
            deleteQuietly(sub, topic);
        }
    }

    @Test
    @Order(24)
    void seekToASnapshotRedeliversWhatWasAckedSinceIt() throws Exception {
        ProjectTopicName topicName = ProjectTopicName.of(PROJECT_ID, TestFixtures.uniqueName("snapshot-topic"));
        ProjectSubscriptionName subName = ProjectSubscriptionName.of(PROJECT_ID, TestFixtures.uniqueName("snapshot-sub"));
        String snapshotName = "projects/" + PROJECT_ID + "/snapshots/" + TestFixtures.uniqueName("snapshot");

        topicAdminClient.createTopic(topicName);
        subscriptionAdminClient.createSubscription(subName, topicName, PushConfig.getDefaultInstance(), 60);
        try {
            publishOne(topicName, "replayed");
            Snapshot snapshot = subscriptionAdminClient.createSnapshot(snapshotName, subName.toString());
            assertThat(snapshot.getTopic()).isEqualTo(topicName.toString());
            assertThat(snapshot.hasExpireTime()).isTrue();

            SubscriberStubSettings subscriberStubSettings = SubscriberStubSettings.newBuilder()
                    .setTransportChannelProvider(channelProvider)
                    .setCredentialsProvider(credentialsProvider)
                    .build();
            try (GrpcSubscriberStub subscriberStub = GrpcSubscriberStub.create(subscriberStubSettings)) {
                PullRequest pullRequest = PullRequest.newBuilder()
                        .setSubscription(subName.toString())
                        .setMaxMessages(10)
                        .build();
                PullResponse first = subscriberStub.pullCallable().call(pullRequest);
                assertThat(first.getReceivedMessagesList()).hasSize(1);
                subscriberStub.acknowledgeCallable().call(AcknowledgeRequest.newBuilder()
                        .setSubscription(subName.toString())
                        .addAckIds(first.getReceivedMessages(0).getAckId())
                        .build());

                subscriptionAdminClient.seek(SeekRequest.newBuilder()
                        .setSubscription(subName.toString())
                        .setSnapshot(snapshotName)
                        .build());

                PullResponse replay = subscriberStub.pullCallable().call(pullRequest);
                assertThat(replay.getReceivedMessagesList()).hasSize(1);
                assertThat(replay.getReceivedMessages(0).getMessage().getData().toStringUtf8()).isEqualTo("replayed");
            }

            List<String> topicSnapshots = new ArrayList<>();
            topicAdminClient.listTopicSnapshots(topicName).iterateAll().forEach(topicSnapshots::add);
            assertThat(topicSnapshots).contains(snapshotName);
        } finally {
            try {
                subscriptionAdminClient.deleteSnapshot(snapshotName);
            } catch (Exception ignored) {
                // Cleanup only; names are unique per run.
            }
            try {
                subscriptionAdminClient.deleteSubscription(subName);
                topicAdminClient.deleteTopic(topicName);
            } catch (Exception ignored) {
                // Same as above.
            }
        }
    }

    @Test
    @Order(25)
    void topicLabelsAndMessageRetentionRoundTrip() {
        ProjectTopicName topicName = ProjectTopicName.of(PROJECT_ID, TestFixtures.uniqueName("topic-fields"));
        Duration threeDays = Duration.newBuilder().setSeconds(259200).build();
        Duration oneDay = Duration.newBuilder().setSeconds(86400).build();
        try {
            Topic created = topicAdminClient.createTopic(Topic.newBuilder()
                    .setName(topicName.toString())
                    .putLabels("env", "local")
                    .setMessageRetentionDuration(threeDays)
                    .build());
            assertThat(created.getLabelsMap()).containsExactly(Map.entry("env", "local"));
            assertThat(created.getMessageRetentionDuration()).isEqualTo(threeDays);

            Topic fetched = topicAdminClient.getTopic(topicName);
            assertThat(fetched.getLabelsMap()).containsExactly(Map.entry("env", "local"));
            assertThat(fetched.getMessageRetentionDuration()).isEqualTo(threeDays);

            List<Topic> listed = new ArrayList<>();
            topicAdminClient.listTopics("projects/" + PROJECT_ID).iterateAll().forEach(listed::add);
            assertThat(listed).contains(fetched);

            Topic updated = topicAdminClient.updateTopic(UpdateTopicRequest.newBuilder()
                    .setTopic(Topic.newBuilder().setName(topicName.toString())
                            .putLabels("env", "ci").setMessageRetentionDuration(oneDay))
                    .setUpdateMask(FieldMask.newBuilder().addPaths("labels").addPaths("message_retention_duration"))
                    .build());
            assertThat(updated.getLabelsMap()).containsExactly(Map.entry("env", "ci"));
            assertThat(updated.getMessageRetentionDuration()).isEqualTo(oneDay);

            Topic cleared = topicAdminClient.updateTopic(UpdateTopicRequest.newBuilder()
                    .setTopic(Topic.newBuilder().setName(topicName.toString()))
                    .setUpdateMask(FieldMask.newBuilder().addPaths("message_retention_duration"))
                    .build());
            assertThat(cleared.hasMessageRetentionDuration()).isFalse();
            assertThat(cleared.getLabelsMap()).containsExactly(Map.entry("env", "ci"));
        } finally {
            try {
                topicAdminClient.deleteTopic(topicName);
            } catch (Exception ignored) {
                // The topic may not exist if createTopic failed.
            }
        }
    }

    @Test
    @Order(26)
    void topicMessageRetentionOutsideTheRangeIsRefused() {
        ProjectTopicName topicName = ProjectTopicName.of(PROJECT_ID, TestFixtures.uniqueName("topic-retention"));
        Duration oneSecond = Duration.newBuilder().setSeconds(1).build();
        Duration overTheMaximum = Duration.newBuilder().setSeconds(744 * 3600 + 1).build();
        try {
            assertThatThrownBy(() -> topicAdminClient.createTopic(Topic.newBuilder()
                    .setName(topicName.toString()).setMessageRetentionDuration(oneSecond).build()))
                    .isInstanceOf(InvalidArgumentException.class)
                    .hasMessageContaining("The value for message retention duration is out of bounds."
                            + " You passed 1s in the request, but the value must be between 10m and 744h.");

            topicAdminClient.createTopic(topicName);
            assertThatThrownBy(() -> topicAdminClient.updateTopic(UpdateTopicRequest.newBuilder()
                    .setTopic(Topic.newBuilder().setName(topicName.toString())
                            .setMessageRetentionDuration(overTheMaximum))
                    .setUpdateMask(FieldMask.newBuilder().addPaths("message_retention_duration"))
                    .build()))
                    .isInstanceOf(InvalidArgumentException.class)
                    .hasMessageContaining("You passed 744h1s in the request");
            assertThat(topicAdminClient.getTopic(topicName).hasMessageRetentionDuration()).isFalse();
        } finally {
            try {
                topicAdminClient.deleteTopic(topicName);
            } catch (Exception ignored) {
                // The topic may not exist if createTopic failed.
            }
        }
    }

    @Test
    @Order(30)
    void topicMessageStoragePolicyRoundTrip() {
        ProjectTopicName topicName = ProjectTopicName.of(PROJECT_ID, TestFixtures.uniqueName("topic-storage-policy"));
        MessageStoragePolicy twoRegions = MessageStoragePolicy.newBuilder()
                .addAllowedPersistenceRegions("us-central1").addAllowedPersistenceRegions("us-east1").build();
        MessageStoragePolicy oneRegion = MessageStoragePolicy.newBuilder()
                .addAllowedPersistenceRegions("europe-west1").build();
        try {
            Topic created = topicAdminClient.createTopic(Topic.newBuilder()
                    .setName(topicName.toString())
                    .setMessageStoragePolicy(twoRegions)
                    .build());
            assertThat(created.getMessageStoragePolicy()).isEqualTo(twoRegions);
            assertThat(topicAdminClient.getTopic(topicName).getMessageStoragePolicy()).isEqualTo(twoRegions);

            Topic updated = topicAdminClient.updateTopic(UpdateTopicRequest.newBuilder()
                    .setTopic(Topic.newBuilder().setName(topicName.toString()).setMessageStoragePolicy(oneRegion))
                    .setUpdateMask(FieldMask.newBuilder().addPaths("message_storage_policy"))
                    .build());
            assertThat(updated.getMessageStoragePolicy()).isEqualTo(oneRegion);
            assertThat(topicAdminClient.getTopic(topicName).getMessageStoragePolicy()).isEqualTo(oneRegion);
        } finally {
            try {
                topicAdminClient.deleteTopic(topicName);
            } catch (Exception ignored) {
                // The topic may not exist if createTopic failed.
            }
        }
    }

    @Test
    @Order(28)
    void subscriptionRetryPolicyIsCheckedAndGetsItsDefaults() {
        ProjectTopicName topicName = ProjectTopicName.of(PROJECT_ID, TestFixtures.uniqueName("retry-topic"));
        ProjectSubscriptionName subName = ProjectSubscriptionName.of(PROJECT_ID, TestFixtures.uniqueName("retry-sub"));
        Subscription.Builder subscription = Subscription.newBuilder()
                .setName(subName.toString()).setTopic(topicName.toString());
        topicAdminClient.createTopic(topicName);
        try {
            assertThatThrownBy(() -> subscriptionAdminClient.createSubscription(subscription.clone()
                    .setRetryPolicy(RetryPolicy.newBuilder().setMinimumBackoff(seconds(601))).build()))
                    .isInstanceOf(InvalidArgumentException.class)
                    .hasMessageContaining("The value for minimum_backoff is out of bounds."
                            + " You passed 10m1s in the request, but the value must be between 0 and 10m.");
            assertThatThrownBy(() -> subscriptionAdminClient.createSubscription(subscription.clone()
                    .setRetryPolicy(RetryPolicy.newBuilder()
                            .setMinimumBackoff(seconds(100)).setMaximumBackoff(seconds(50))).build()))
                    .isInstanceOf(InvalidArgumentException.class)
                    .hasMessageContaining(
                            "The specified maximum_backoff 50s cannot be smaller than minimum_backoff 1m40s.");

            Subscription created = subscriptionAdminClient.createSubscription(subscription.clone()
                    .setRetryPolicy(RetryPolicy.newBuilder().setMaximumBackoff(seconds(5))).build());
            assertThat(created.getRetryPolicy().getMinimumBackoff()).isEqualTo(seconds(5));
            assertThat(created.getRetryPolicy().getMaximumBackoff()).isEqualTo(seconds(5));

            Subscription updated = subscriptionAdminClient.updateSubscription(
                    subscription.clone().setRetryPolicy(RetryPolicy.newBuilder().setMaximumBackoff(seconds(30))).build(),
                    FieldMask.newBuilder().addPaths("retry_policy.maximum_backoff").build());
            assertThat(updated.getRetryPolicy().getMinimumBackoff()).isEqualTo(seconds(5));
            assertThat(updated.getRetryPolicy().getMaximumBackoff()).isEqualTo(seconds(30));
        } finally {
            deleteQuietly(subName, topicName);
        }
    }

    @Test
    @Order(29)
    void subscriptionMessageRetentionOutsideTheRangeIsRefused() {
        ProjectTopicName topicName = ProjectTopicName.of(PROJECT_ID, TestFixtures.uniqueName("sub-retention-topic"));
        ProjectSubscriptionName subName =
                ProjectSubscriptionName.of(PROJECT_ID, TestFixtures.uniqueName("sub-retention"));
        Subscription.Builder subscription = Subscription.newBuilder()
                .setName(subName.toString()).setTopic(topicName.toString());
        topicAdminClient.createTopic(topicName);
        try {
            assertThatThrownBy(() -> subscriptionAdminClient.createSubscription(subscription.clone()
                    .setMessageRetentionDuration(seconds(1)).build()))
                    .isInstanceOf(InvalidArgumentException.class)
                    .hasMessageContaining("The value for message retention duration is out of bounds."
                            + " You passed 1s in the request, but the value must be between 10m and 744h.");

            Subscription created = subscriptionAdminClient.createSubscription(subscription.clone()
                    .setMessageRetentionDuration(seconds(600)).build());
            assertThat(created.getMessageRetentionDuration()).isEqualTo(seconds(600));
            assertThatThrownBy(() -> subscriptionAdminClient.updateSubscription(UpdateSubscriptionRequest.newBuilder()
                    .setSubscription(subscription.clone().setMessageRetentionDuration(seconds(744 * 3600 + 1)))
                    .setUpdateMask(FieldMask.newBuilder().addPaths("message_retention_duration"))
                    .build()))
                    .isInstanceOf(InvalidArgumentException.class)
                    .hasMessageContaining("You passed 744h1s in the request");
            assertThat(subscriptionAdminClient.getSubscription(subName).getMessageRetentionDuration())
                    .isEqualTo(seconds(600));
        } finally {
            deleteQuietly(subName, topicName);
        }
    }

    @Test
    @Order(30)
    void streamingPullHoldsAStreamAtMaxOutstandingMessagesUntilAnAck() throws Exception {
        ProjectTopicName topicName = ProjectTopicName.of(PROJECT_ID, TestFixtures.uniqueName("flow-topic"));
        ProjectSubscriptionName subName = ProjectSubscriptionName.of(PROJECT_ID, TestFixtures.uniqueName("flow-sub"));
        SubscriberStubSettings subscriberStubSettings = SubscriberStubSettings.newBuilder()
                .setTransportChannelProvider(channelProvider)
                .setCredentialsProvider(credentialsProvider)
                .build();
        try (GrpcSubscriberStub subscriberStub = GrpcSubscriberStub.create(subscriberStubSettings)) {
            topicAdminClient.createTopic(topicName);
            subscriptionAdminClient.createSubscription(subName, topicName, PushConfig.getDefaultInstance(), 60);
            publishMany(topicName, 8);
            BidiStream<StreamingPullRequest, StreamingPullResponse> stream =
                    subscriberStub.streamingPullCallable().call();
            List<ReceivedMessage> received = new CopyOnWriteArrayList<>();
            CompletableFuture<Void> reading = CompletableFuture.runAsync(() -> {
                for (StreamingPullResponse response : stream) {
                    received.addAll(response.getReceivedMessagesList());
                }
            });
            stream.send(StreamingPullRequest.newBuilder()
                    .setSubscription(subName.toString())
                    .setStreamAckDeadlineSeconds(60)
                    .setMaxOutstandingMessages(3)
                    .build());
            assertThat(settledSize(received, 3)).isEqualTo(3);

            subscriberStub.acknowledgeCallable().call(AcknowledgeRequest.newBuilder()
                    .setSubscription(subName.toString())
                    .addAckIds(received.get(0).getAckId())
                    .addAckIds(received.get(1).getAckId())
                    .build());
            assertThat(settledSize(received, 5)).isEqualTo(5);

            stream.send(StreamingPullRequest.newBuilder().setMaxOutstandingMessages(7).build());
            assertThatThrownBy(() -> reading.get(10, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(InvalidArgumentException.class)
                    .hasMessageContaining("You must only set max_outstanding_messages and max_outstanding_bytes"
                            + " on the initial request.");
        } finally {
            deleteQuietly(subName, topicName);
        }
    }

    @Test
    @Order(31)
    void streamingSubscriberReceivesABacklogLargerThanItsFlowControl() throws Exception {
        ProjectTopicName topicName = ProjectTopicName.of(PROJECT_ID, TestFixtures.uniqueName("backlog-topic"));
        ProjectSubscriptionName subName = ProjectSubscriptionName.of(PROJECT_ID, TestFixtures.uniqueName("backlog-sub"));
        try {
            topicAdminClient.createTopic(topicName);
            subscriptionAdminClient.createSubscription(subName, topicName, PushConfig.getDefaultInstance(), 60);
            int backlog = 2500;
            publishMany(topicName, backlog);

            Set<String> receivedIds = ConcurrentHashMap.newKeySet();
            MessageReceiver receiver = (message, consumer) -> {
                receivedIds.add(message.getMessageId());
                consumer.ack();
            };
            Subscriber subscriber = Subscriber.newBuilder(subName.toString(), receiver)
                    .setChannelProvider(channelProvider)
                    .setCredentialsProvider(credentialsProvider)
                    .build();
            subscriber.startAsync().awaitRunning();
            try {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (receivedIds.size() < backlog && System.nanoTime() < deadline) {
                    Thread.sleep(50);
                }
                assertThat(receivedIds).hasSize(backlog);
            } finally {
                subscriber.stopAsync().awaitTerminated(10, TimeUnit.SECONDS);
            }
        } finally {
            deleteQuietly(subName, topicName);
        }
    }

    @Test
    @Order(34)
    void subscriptionExpirationPolicyDefaultsToThirtyOneDaysAndLimitsTheRetention() {
        ProjectTopicName topicName = ProjectTopicName.of(PROJECT_ID, TestFixtures.uniqueName("expiration-topic"));
        ProjectSubscriptionName subName =
                ProjectSubscriptionName.of(PROJECT_ID, TestFixtures.uniqueName("expiration"));
        Subscription named = Subscription.newBuilder()
                .setName(subName.toString()).setTopic(topicName.toString()).build();
        Subscription unset = Subscription.newBuilder().setName(subName.toString()).build();
        try {
            topicAdminClient.createTopic(topicName);
            assertThatThrownBy(() -> subscriptionAdminClient.createSubscription(named.toBuilder()
                    .setExpirationPolicy(ExpirationPolicy.newBuilder().setTtl(seconds(3600))).build()))
                    .isInstanceOf(InvalidArgumentException.class)
                    .hasMessageContaining("You passed 1h in the request, but the minimum value is 24h.");
            assertThatThrownBy(() -> subscriptionAdminClient.createSubscription(named.toBuilder()
                    .setExpirationPolicy(ExpirationPolicy.newBuilder().setTtl(seconds(86400)))
                    .setMessageRetentionDuration(seconds(172800)).build()))
                    .isInstanceOf(InvalidArgumentException.class)
                    .hasMessageContaining("message retention duration (172800 seconds) cannot be greater than the"
                            + " TTL in the subscription's expiration policy (86400 seconds)");

            Subscription created = subscriptionAdminClient.createSubscription(named);
            assertThat(created.getExpirationPolicy().getTtl()).isEqualTo(seconds(2678400));
            assertThat(subscriptionAdminClient.getSubscription(subName).getExpirationPolicy().getTtl())
                    .isEqualTo(seconds(2678400));

            assertThatThrownBy(() -> subscriptionAdminClient.updateSubscription(
                    UpdateSubscriptionRequest.newBuilder()
                            .setSubscription(unset.toBuilder()
                                    .setExpirationPolicy(ExpirationPolicy.newBuilder().setTtl(seconds(172800))))
                            .setUpdateMask(FieldMask.newBuilder().addPaths("expiration_policy"))
                            .build()))
                    .isInstanceOf(InvalidArgumentException.class)
                    .hasMessageContaining("message retention duration (604800 seconds) cannot be greater than the"
                            + " TTL in the subscription's expiration policy (172800 seconds)");

            Subscription never = subscriptionAdminClient.updateSubscription(UpdateSubscriptionRequest.newBuilder()
                    .setSubscription(unset)
                    .setUpdateMask(FieldMask.newBuilder().addPaths("expiration_policy.ttl"))
                    .build());
            assertThat(never.hasExpirationPolicy()).isTrue();
            assertThat(never.getExpirationPolicy().hasTtl()).isFalse();

            Subscription back = subscriptionAdminClient.updateSubscription(UpdateSubscriptionRequest.newBuilder()
                    .setSubscription(unset)
                    .setUpdateMask(FieldMask.newBuilder().addPaths("expiration_policy"))
                    .build());
            assertThat(back.getExpirationPolicy().getTtl()).isEqualTo(seconds(2678400));
        } finally {
            deleteQuietly(subName, topicName);
        }
    }

    private static Duration seconds(long seconds) {
        return Duration.newBuilder().setSeconds(seconds).build();
    }

    @Test
    @Order(32)
    void subscriptionWithoutAMessageRetentionGetsTheDefault() {
        ProjectTopicName topicName =
                ProjectTopicName.of(PROJECT_ID, TestFixtures.uniqueName("default-retention-topic"));
        ProjectSubscriptionName subName =
                ProjectSubscriptionName.of(PROJECT_ID, TestFixtures.uniqueName("default-retention"));
        Subscription unset = Subscription.newBuilder().setName(subName.toString()).build();
        try {
            topicAdminClient.createTopic(topicName);
            Subscription created = subscriptionAdminClient.createSubscription(
                    subName, topicName, PushConfig.getDefaultInstance(), 10);
            assertThat(created.getMessageRetentionDuration()).isEqualTo(seconds(604800));

            Subscription twoDays = subscriptionAdminClient.updateSubscription(UpdateSubscriptionRequest.newBuilder()
                    .setSubscription(unset.toBuilder()
                            .setExpirationPolicy(ExpirationPolicy.newBuilder().setTtl(seconds(172800))))
                    .setUpdateMask(FieldMask.newBuilder()
                            .addPaths("message_retention_duration").addPaths("expiration_policy"))
                    .build());
            assertThat(twoDays.getMessageRetentionDuration()).isEqualTo(seconds(172800));

            subscriptionAdminClient.updateSubscription(UpdateSubscriptionRequest.newBuilder()
                    .setSubscription(unset)
                    .setUpdateMask(FieldMask.newBuilder().addPaths("expiration_policy"))
                    .build());
            assertThat(subscriptionAdminClient.getSubscription(subName).getMessageRetentionDuration())
                    .isEqualTo(seconds(172800));
        } finally {
            deleteQuietly(subName, topicName);
        }
    }

    @Test
    @Order(33)
    void subscriptionUpdateTakesThePushAttributesMaskAndReturnsTheAttributes() {
        ProjectTopicName topicName =
                ProjectTopicName.of(PROJECT_ID, TestFixtures.uniqueName("push-attributes-topic"));
        ProjectSubscriptionName subName =
                ProjectSubscriptionName.of(PROJECT_ID, TestFixtures.uniqueName("push-attributes"));
        Subscription.Builder named = Subscription.newBuilder().setName(subName.toString());
        FieldMask mask = FieldMask.newBuilder().addPaths("labels").addPaths("push_config.attributes").build();
        try {
            topicAdminClient.createTopic(topicName);
            subscriptionAdminClient.createSubscription(subName, topicName, PushConfig.getDefaultInstance(), 10);

            Subscription updated = subscriptionAdminClient.updateSubscription(UpdateSubscriptionRequest.newBuilder()
                    .setSubscription(named.clone().putLabels("team", "data")
                            .setPushConfig(PushConfig.newBuilder().putAttributes("x-goog-version", "v1beta1")))
                    .setUpdateMask(mask)
                    .build());
            assertThat(updated.getLabelsMap()).containsExactly(Map.entry("team", "data"));
            assertThat(updated.getPushConfig().getAttributesMap())
                    .containsExactly(Map.entry("x-goog-version", "v1beta1"));
            assertThat(subscriptionAdminClient.getSubscription(subName).getPushConfig().getAttributesMap()).isEmpty();

            assertThatThrownBy(() -> subscriptionAdminClient.updateSubscription(
                    UpdateSubscriptionRequest.newBuilder()
                            .setSubscription(named.clone().putLabels("team", "other")
                                    .setPushConfig(PushConfig.newBuilder().putAttributes("x-goog-version", "v9")))
                            .setUpdateMask(mask)
                            .build()))
                    .isInstanceOf(InvalidArgumentException.class)
                    .hasMessageContaining("Invalid push endpoint version given in push config (version=v9).");
            assertThat(subscriptionAdminClient.getSubscription(subName).getLabelsMap())
                    .containsExactly(Map.entry("team", "data"));
        } finally {
            deleteQuietly(subName, topicName);
        }
    }

    @Test
    @Order(35)
    void pullWithoutAPositiveMessageCountIsRefused() throws Exception {
        ProjectTopicName topicName = ProjectTopicName.of(PROJECT_ID, TestFixtures.uniqueName("pull-count-topic"));
        ProjectSubscriptionName subName = ProjectSubscriptionName.of(PROJECT_ID, TestFixtures.uniqueName("pull-count"));
        SubscriberStubSettings subscriberStubSettings = SubscriberStubSettings.newBuilder()
                .setTransportChannelProvider(channelProvider)
                .setCredentialsProvider(credentialsProvider)
                .build();
        try (GrpcSubscriberStub subscriberStub = GrpcSubscriberStub.create(subscriberStubSettings)) {
            topicAdminClient.createTopic(topicName);
            subscriptionAdminClient.createSubscription(subName, topicName, PushConfig.getDefaultInstance(), 10);
            for (int count : List.of(0, -1)) {
                assertThatThrownBy(() -> subscriberStub.pullCallable().call(PullRequest.newBuilder()
                        .setSubscription(subName.toString()).setMaxMessages(count).build()))
                        .isInstanceOf(InvalidArgumentException.class)
                        .hasMessageContaining(
                                "You have passed an invalid argument to the service (argument=max_messages).");
            }
        } finally {
            deleteQuietly(subName, topicName);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void updateSubscriptionPreservesPushConfigPresence(boolean explicitConfig) throws Exception {
        ProjectTopicName topic = ProjectTopicName.of(PROJECT_ID, TestFixtures.uniqueName("push-topic"));
        ProjectSubscriptionName sub = ProjectSubscriptionName.of(PROJECT_ID, TestFixtures.uniqueName("push-sub"));
        try {
            createPushSubscription(topic, sub);
            Subscription.Builder update = Subscription.newBuilder().setName(sub.toString());
            if (explicitConfig) {
                update.setPushConfig(PushConfig.getDefaultInstance());
            }
            subscriptionAdminClient.updateSubscription(UpdateSubscriptionRequest.newBuilder()
                    .setSubscription(update)
                    .setUpdateMask(FieldMask.newBuilder().addPaths("push_config"))
                    .build());
            assertPushConfigAndPullDelivery(topic, sub, explicitConfig);
        } finally {
            deleteQuietly(sub, topic);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void modifyPushConfigPreservesPushConfigPresence(boolean explicitConfig) throws Exception {
        ProjectTopicName topic = ProjectTopicName.of(PROJECT_ID, TestFixtures.uniqueName("push-topic"));
        ProjectSubscriptionName sub = ProjectSubscriptionName.of(PROJECT_ID, TestFixtures.uniqueName("push-sub"));
        try {
            createPushSubscription(topic, sub);
            ModifyPushConfigRequest.Builder update = ModifyPushConfigRequest.newBuilder().setSubscription(sub.toString());
            if (explicitConfig) {
                update.setPushConfig(PushConfig.getDefaultInstance());
            }
            subscriptionAdminClient.modifyPushConfig(update.build());
            assertPushConfigAndPullDelivery(topic, sub, explicitConfig);
        } finally {
            deleteQuietly(sub, topic);
        }
    }

    private static void createPushSubscription(ProjectTopicName topic, ProjectSubscriptionName sub) {
        topicAdminClient.createTopic(topic);
        PushConfig push = PushConfig.newBuilder().setPushEndpoint("http://127.0.0.1:1/hook").build();
        // The create response adds the endpoint version, which a get leaves out.
        assertThat(subscriptionAdminClient.createSubscription(sub, topic, push, 10).getPushConfig())
                .isEqualTo(push.toBuilder().putAttributes("x-goog-version", "v1").build());
    }

    @Test
    @Order(36)
    void ackIdsThatAreNotOfTheSubscriptionAreRefused() throws Exception {
        ProjectTopicName topicName = ProjectTopicName.of(PROJECT_ID, TestFixtures.uniqueName("ack-id-topic"));
        ProjectSubscriptionName sub = ProjectSubscriptionName.of(PROJECT_ID, TestFixtures.uniqueName("ack-id-sub"));
        ProjectSubscriptionName other =
                ProjectSubscriptionName.of(PROJECT_ID, TestFixtures.uniqueName("ack-id-other"));
        ProjectSubscriptionName missing =
                ProjectSubscriptionName.of(PROJECT_ID, TestFixtures.uniqueName("ack-id-missing"));
        try {
            topicAdminClient.createTopic(topicName);
            subscriptionAdminClient.createSubscription(sub, topicName, PushConfig.getDefaultInstance(), 60);
            subscriptionAdminClient.createSubscription(other, topicName, PushConfig.getDefaultInstance(), 60);
            publishOne(topicName, "ack-id");
            String own = subscriptionAdminClient.pull(sub, 1).getReceivedMessages(0).getAckId();
            String foreign = subscriptionAdminClient.pull(other, 1).getReceivedMessages(0).getAckId();

            assertThatThrownBy(() -> subscriptionAdminClient.acknowledge(sub, List.of()))
                    .isInstanceOf(InvalidArgumentException.class)
                    .hasMessageContaining("You have not specified an ack ID in the request.");
            assertThatThrownBy(() -> subscriptionAdminClient.acknowledge(missing, List.of("x")))
                    .isInstanceOf(NotFoundException.class);
            assertThatThrownBy(() -> subscriptionAdminClient.acknowledge(sub, List.of(own, "x")))
                    .isInstanceOf(InvalidArgumentException.class)
                    .hasMessageContaining("You have passed an invalid ack ID to the service (ack_id=x).");
            assertThatThrownBy(() ->
                    subscriptionAdminClient.modifyAckDeadline(sub.toString(), List.of(own, foreign), 0))
                    .isInstanceOf(InvalidArgumentException.class)
                    .hasMessageContaining("You have passed a subscription that does not belong to the given ack ID"
                            + " (resource=" + sub + ").");

            subscriptionAdminClient.acknowledge(sub, List.of(own));
            subscriptionAdminClient.acknowledge(sub, List.of(own));
            subscriptionAdminClient.modifyAckDeadline(sub.toString(), List.of(own), 0);
        } finally {
            deleteQuietly(sub, topicName);
            deleteQuietly(other, topicName);
        }
    }

    @Test
    @Order(37)
    void pushConfigWithExactlyOnceDeliveryIsRefused() {
        ProjectTopicName topicName = ProjectTopicName.of(PROJECT_ID, TestFixtures.uniqueName("once-topic"));
        ProjectSubscriptionName subName = ProjectSubscriptionName.of(PROJECT_ID, TestFixtures.uniqueName("once-sub"));
        PushConfig push = PushConfig.newBuilder().setPushEndpoint("http://127.0.0.1:1/hook").build();
        String refusal = "A subscription cannot have push config set with exactly once delivery configured.";
        Subscription.Builder subscription = Subscription.newBuilder()
                .setName(subName.toString()).setTopic(topicName.toString()).setEnableExactlyOnceDelivery(true);
        try {
            topicAdminClient.createTopic(topicName);
            assertThatThrownBy(() -> subscriptionAdminClient.createSubscription(
                    subscription.clone().setPushConfig(push).build()))
                    .isInstanceOf(InvalidArgumentException.class)
                    .hasMessageContaining(refusal);

            assertThat(subscriptionAdminClient.createSubscription(subscription.build()).getAckDeadlineSeconds())
                    .isEqualTo(60);
            assertThatThrownBy(() -> subscriptionAdminClient.modifyPushConfig(subName, push))
                    .isInstanceOf(InvalidArgumentException.class)
                    .hasMessageContaining(refusal);
            assertThatThrownBy(() -> subscriptionAdminClient.updateSubscription(UpdateSubscriptionRequest.newBuilder()
                    .setSubscription(subscription.clone().setPushConfig(push))
                    .setUpdateMask(FieldMask.newBuilder().addPaths("push_config"))
                    .build()))
                    .isInstanceOf(InvalidArgumentException.class)
                    .hasMessageContaining(refusal);
            assertThat(subscriptionAdminClient.getSubscription(subName).getPushConfig().getPushEndpoint()).isEmpty();

            Subscription pushing = subscriptionAdminClient.updateSubscription(UpdateSubscriptionRequest.newBuilder()
                    .setSubscription(subscription.clone().setEnableExactlyOnceDelivery(false).setPushConfig(push))
                    .setUpdateMask(FieldMask.newBuilder()
                            .addPaths("enable_exactly_once_delivery").addPaths("push_config"))
                    .build());
            assertThat(pushing.getEnableExactlyOnceDelivery()).isFalse();
            assertThat(pushing.getPushConfig().getPushEndpoint()).isEqualTo(push.getPushEndpoint());
            assertThatThrownBy(() -> subscriptionAdminClient.updateSubscription(UpdateSubscriptionRequest.newBuilder()
                    .setSubscription(subscription.clone())
                    .setUpdateMask(FieldMask.newBuilder().addPaths("enable_exactly_once_delivery"))
                    .build()))
                    .isInstanceOf(InvalidArgumentException.class)
                    .hasMessageContaining(refusal);
        } finally {
            deleteQuietly(subName, topicName);
        }
    }

    @Test
    @Order(38)
    void deadLetterPolicyWithABadTopicOrAttemptsOutOfRangeIsRefused() {
        ProjectTopicName topicName = ProjectTopicName.of(PROJECT_ID, TestFixtures.uniqueName("dlp-topic"));
        String missingTopic = ProjectTopicName.of(PROJECT_ID, TestFixtures.uniqueName("dlp-missing")).toString();
        ProjectSubscriptionName subName = ProjectSubscriptionName.of(PROJECT_ID, TestFixtures.uniqueName("dlp-sub"));
        String noTopicName = "Invalid resource name given (dead_letter_topic=).";
        Subscription.Builder subscription = Subscription.newBuilder()
                .setName(subName.toString()).setTopic(topicName.toString());
        try {
            topicAdminClient.createTopic(topicName);
            assertThatThrownBy(() -> subscriptionAdminClient.createSubscription(
                    subscription.clone().setDeadLetterPolicy(deadLetterPolicy(topicName.toString(), 3)).build()))
                    .isInstanceOf(InvalidArgumentException.class)
                    .hasMessageContaining("The value for max_delivery_attempts is too small. You passed 3 in the"
                            + " request, but the minimum value is 5.");
            assertThatThrownBy(() -> subscriptionAdminClient.createSubscription(
                    subscription.clone().setDeadLetterPolicy(deadLetterPolicy(topicName.toString(), 101)).build()))
                    .isInstanceOf(InvalidArgumentException.class)
                    .hasMessageContaining("The value for max_delivery_attempts is too large. You passed 101 in the"
                            + " request, but the maximum value is 100.");
            assertThatThrownBy(() -> subscriptionAdminClient.createSubscription(
                    subscription.clone().setDeadLetterPolicy(deadLetterPolicy("", 7)).build()))
                    .isInstanceOf(InvalidArgumentException.class)
                    .hasMessageContaining(noTopicName);
            assertThatThrownBy(() -> subscriptionAdminClient.createSubscription(
                    subscription.clone().setDeadLetterPolicy(deadLetterPolicy(missingTopic, 5)).build()))
                    .isInstanceOf(NotFoundException.class);
            assertThatThrownBy(() -> subscriptionAdminClient.getSubscription(subName))
                    .isInstanceOf(NotFoundException.class);

            subscriptionAdminClient.createSubscription(subscription.build());
            assertThatThrownBy(() -> updateDeadLetterPolicy(subscription.clone()
                    .setDeadLetterPolicy(deadLetterPolicy(topicName.toString(), 3)), "dead_letter_policy"))
                    .isInstanceOf(InvalidArgumentException.class)
                    .hasMessageContaining("The value for max_delivery_attempts is too small.");
            assertThatThrownBy(() -> updateDeadLetterPolicy(subscription.clone()
                    .setDeadLetterPolicy(deadLetterPolicy(missingTopic, 5)), "dead_letter_policy"))
                    .isInstanceOf(NotFoundException.class);
            // The attempts alone leave a policy without a topic.
            assertThatThrownBy(() -> updateDeadLetterPolicy(subscription.clone()
                    .setDeadLetterPolicy(deadLetterPolicy("", 7)), "dead_letter_policy.max_delivery_attempts"))
                    .isInstanceOf(InvalidArgumentException.class)
                    .hasMessageContaining(noTopicName);
            assertThat(subscriptionAdminClient.getSubscription(subName).hasDeadLetterPolicy()).isFalse();

            assertThat(updateDeadLetterPolicy(subscription.clone()
                    .setDeadLetterPolicy(deadLetterPolicy(topicName.toString(), 100)), "dead_letter_policy")
                    .getDeadLetterPolicy()).isEqualTo(deadLetterPolicy(topicName.toString(), 100));
            assertThat(updateDeadLetterPolicy(subscription.clone()
                    .setDeadLetterPolicy(deadLetterPolicy("", 7)), "dead_letter_policy.max_delivery_attempts")
                    .getDeadLetterPolicy()).isEqualTo(deadLetterPolicy(topicName.toString(), 7));
            // Over gRPC a path in JSON spelling names no field.
            assertThatThrownBy(() -> updateDeadLetterPolicy(subscription.clone()
                    .setDeadLetterPolicy(deadLetterPolicy(topicName.toString(), 50)), "deadLetterPolicy"))
                    .isInstanceOf(InvalidArgumentException.class)
                    .hasMessageContaining("'deadLetterPolicy' is not a known Subscription field.");
            assertThat(subscriptionAdminClient.getSubscription(subName).getDeadLetterPolicy())
                    .isEqualTo(deadLetterPolicy(topicName.toString(), 7));
            assertThat(updateDeadLetterPolicy(subscription.clone(), "dead_letter_policy").hasDeadLetterPolicy())
                    .isFalse();
        } finally {
            deleteQuietly(subName, topicName);
        }
    }

    @Test
    @Order(39)
    void ackDeadlineOutsideTenToSixHundredSecondsIsRefused() {
        ProjectTopicName topicName = ProjectTopicName.of(PROJECT_ID, TestFixtures.uniqueName("ackr-topic"));
        ProjectSubscriptionName subName = ProjectSubscriptionName.of(PROJECT_ID, TestFixtures.uniqueName("ackr-sub"));
        Subscription.Builder subscription = Subscription.newBuilder()
                .setName(subName.toString()).setTopic(topicName.toString());
        try {
            topicAdminClient.createTopic(topicName);
            for (int seconds : List.of(9, 601)) {
                assertThatThrownBy(() -> subscriptionAdminClient.createSubscription(
                        subscription.clone().setAckDeadlineSeconds(seconds).build()))
                        .isInstanceOf(InvalidArgumentException.class)
                        .hasMessageContaining("Invalid ack deadline given (ack_deadline=" + seconds
                                + "). The ack deadline must be between 10 and 600 seconds.");
            }
            assertThatThrownBy(() -> subscriptionAdminClient.getSubscription(subName))
                    .isInstanceOf(NotFoundException.class);

            assertThat(subscriptionAdminClient.createSubscription(
                    subscription.clone().setAckDeadlineSeconds(600).build()).getAckDeadlineSeconds()).isEqualTo(600);
            for (int seconds : List.of(9, 601)) {
                assertThatThrownBy(() -> updateAckDeadline(subscription.clone().setAckDeadlineSeconds(seconds)))
                        .isInstanceOf(InvalidArgumentException.class)
                        .hasMessageContaining("Invalid ack deadline given (ack_deadline=" + seconds
                                + "). The ack deadline must be between 10 and 600 seconds.");
            }
            assertThat(subscriptionAdminClient.getSubscription(subName).getAckDeadlineSeconds()).isEqualTo(600);
            assertThat(updateAckDeadline(subscription.clone().setAckDeadlineSeconds(45)).getAckDeadlineSeconds())
                    .isEqualTo(45);
            // The mask without a deadline stores ten seconds.
            assertThat(updateAckDeadline(subscription.clone()).getAckDeadlineSeconds()).isEqualTo(10);
            assertThat(subscriptionAdminClient.getSubscription(subName).getAckDeadlineSeconds()).isEqualTo(10);
        } finally {
            deleteQuietly(subName, topicName);
        }
    }

    private static Subscription updateAckDeadline(Subscription.Builder subscription) {
        return subscriptionAdminClient.updateSubscription(UpdateSubscriptionRequest.newBuilder()
                .setSubscription(subscription)
                .setUpdateMask(FieldMask.newBuilder().addPaths("ack_deadline_seconds")).build());
    }

    private static DeadLetterPolicy deadLetterPolicy(String topic, int maxDeliveryAttempts) {
        return DeadLetterPolicy.newBuilder()
                .setDeadLetterTopic(topic).setMaxDeliveryAttempts(maxDeliveryAttempts).build();
    }

    private static Subscription updateDeadLetterPolicy(Subscription.Builder subscription, String path) {
        return subscriptionAdminClient.updateSubscription(UpdateSubscriptionRequest.newBuilder()
                .setSubscription(subscription).setUpdateMask(FieldMask.newBuilder().addPaths(path)).build());
    }

    @Test
    @Order(40)
    void subscriptionIsServedAsActiveWithTheRetentionOfItsTopic() {
        ProjectTopicName topicName = ProjectTopicName.of(PROJECT_ID, TestFixtures.uniqueName("state-topic"));
        ProjectSubscriptionName subName = ProjectSubscriptionName.of(PROJECT_ID, TestFixtures.uniqueName("state-sub"));
        FieldMask retention = FieldMask.newBuilder().addPaths("message_retention_duration").build();
        try {
            topicAdminClient.createTopic(Topic.newBuilder().setName(topicName.toString())
                    .setMessageRetentionDuration(Duration.newBuilder().setSeconds(600)).build());
            Subscription created = subscriptionAdminClient.createSubscription(Subscription.newBuilder()
                    .setName(subName.toString()).setTopic(topicName.toString()).build());
            assertThat(created.getState()).isEqualTo(Subscription.State.ACTIVE);
            assertThat(created.getTopicMessageRetentionDuration().getSeconds()).isEqualTo(600);

            topicAdminClient.updateTopic(UpdateTopicRequest.newBuilder()
                    .setTopic(Topic.newBuilder().setName(topicName.toString())
                            .setMessageRetentionDuration(Duration.newBuilder().setSeconds(1200)))
                    .setUpdateMask(retention).build());
            Subscription read = subscriptionAdminClient.getSubscription(subName);
            assertThat(read.getState()).isEqualTo(Subscription.State.ACTIVE);
            assertThat(read.getTopicMessageRetentionDuration().getSeconds()).isEqualTo(1200);

            topicAdminClient.updateTopic(UpdateTopicRequest.newBuilder()
                    .setTopic(Topic.newBuilder().setName(topicName.toString())).setUpdateMask(retention).build());
            assertThat(subscriptionAdminClient.getSubscription(subName).hasTopicMessageRetentionDuration())
                    .isFalse();
        } finally {
            deleteQuietly(subName, topicName);
        }
    }

    @Test
    @Order(41)
    void snapshotCreatedWithoutANameIsNamedAfterItsSubscription() {
        ProjectTopicName topicName = ProjectTopicName.of(PROJECT_ID, TestFixtures.uniqueName("unnamed-topic"));
        ProjectSubscriptionName subName =
                ProjectSubscriptionName.of(PROJECT_ID, TestFixtures.uniqueName("unnamed-sub"));
        List<String> snapshots = new ArrayList<>();
        try {
            topicAdminClient.createTopic(topicName);
            subscriptionAdminClient.createSubscription(subName, topicName, PushConfig.getDefaultInstance(), 60);
            for (int i = 0; i < 2; i++) {
                Snapshot snapshot = subscriptionAdminClient.createSnapshot(
                        CreateSnapshotRequest.newBuilder().setSubscription(subName.toString()).build());
                snapshots.add(snapshot.getName());
                assertThat(snapshot.getName()).matches(
                        "projects/" + PROJECT_ID + "/snapshots/" + subName.getSubscription() + "-[0-9a-f]{16}");
                assertThat(snapshot.getTopic()).isEqualTo(topicName.toString());
            }
            assertThat(snapshots.get(0)).isNotEqualTo(snapshots.get(1));
            assertThat(subscriptionAdminClient.getSnapshot(snapshots.get(0)).getName()).isEqualTo(snapshots.get(0));
            subscriptionAdminClient.seek(SeekRequest.newBuilder()
                    .setSubscription(subName.toString()).setSnapshot(snapshots.get(0)).build());
        } finally {
            for (String snapshot : snapshots) {
                try {
                    subscriptionAdminClient.deleteSnapshot(snapshot);
                } catch (Exception ignored) {
                    // Cleanup after the assertions; the names are unique per run.
                }
            }
            deleteQuietly(subName, topicName);
        }
    }

    @Test
    @Order(42)
    void subscriptionOfADeletedTopicIsNotOnATopicCreatedAgainWithItsName() throws Exception {
        ProjectTopicName topicName = ProjectTopicName.of(PROJECT_ID, TestFixtures.uniqueName("deleted-topic"));
        ProjectSubscriptionName oldSub =
                ProjectSubscriptionName.of(PROJECT_ID, TestFixtures.uniqueName("deleted-topic-old-sub"));
        ProjectSubscriptionName newSub =
                ProjectSubscriptionName.of(PROJECT_ID, TestFixtures.uniqueName("deleted-topic-new-sub"));
        try {
            topicAdminClient.createTopic(topicName);
            subscriptionAdminClient.createSubscription(oldSub, topicName, PushConfig.getDefaultInstance(), 60);

            topicAdminClient.deleteTopic(topicName);
            assertThat(subscriptionAdminClient.getSubscription(oldSub).getTopic()).isEqualTo("_deleted-topic_");

            topicAdminClient.createTopic(topicName);
            subscriptionAdminClient.createSubscription(newSub, topicName, PushConfig.getDefaultInstance(), 60);
            publishOne(topicName, "after");

            assertThat(subscriptionAdminClient.getSubscription(oldSub).getTopic()).isEqualTo("_deleted-topic_");
            assertThat(subscriptionAdminClient.getSubscription(newSub).getTopic()).isEqualTo(topicName.toString());
            List<String> attached = new ArrayList<>();
            topicAdminClient.listTopicSubscriptions(topicName).iterateAll().forEach(attached::add);
            assertThat(attached).containsExactly(newSub.toString());
            assertThat(subscriptionAdminClient.pull(newSub, 1).getReceivedMessagesList())
                    .extracting(received -> received.getMessage().getData().toStringUtf8())
                    .containsExactly("after");
            assertThat(subscriptionAdminClient.pull(PullRequest.newBuilder().setSubscription(oldSub.toString())
                    .setMaxMessages(1).setReturnImmediately(true).build()).getReceivedMessagesList()).isEmpty();
        } finally {
            try {
                subscriptionAdminClient.deleteSubscription(newSub);
            } catch (Exception ignored) {
                // Cleanup after the assertions; the names are unique per run.
            }
            deleteQuietly(oldSub, topicName);
        }
    }

    @Test
    @Order(43)
    void updateMaskThatIsMissingOrNamesNoMutableFieldIsRefused() {
        ProjectTopicName topicName = ProjectTopicName.of(PROJECT_ID, TestFixtures.uniqueName("mask-topic"));
        ProjectSubscriptionName subName = ProjectSubscriptionName.of(PROJECT_ID, TestFixtures.uniqueName("mask-sub"));
        try {
            topicAdminClient.createTopic(topicName);
            subscriptionAdminClient.createSubscription(subName, topicName, PushConfig.getDefaultInstance(), 10);

            for (FieldMask mask : List.of(FieldMask.getDefaultInstance(),
                    FieldMask.newBuilder().addPaths("labels").addPaths("enable_message_ordering").build(),
                    FieldMask.newBuilder().addPaths("labels").addPaths("bogus").build())) {
                assertThatThrownBy(() -> subscriptionAdminClient.updateSubscription(
                        UpdateSubscriptionRequest.newBuilder()
                                .setSubscription(Subscription.newBuilder().setName(subName.toString())
                                        .setEnableMessageOrdering(true).putLabels("team", "a"))
                                .setUpdateMask(mask).build()))
                        .isInstanceOf(InvalidArgumentException.class).hasMessageContaining("update_mask");
            }
            for (FieldMask mask : List.of(FieldMask.getDefaultInstance(),
                    FieldMask.newBuilder().addPaths("labels").addPaths("name").build())) {
                assertThatThrownBy(() -> topicAdminClient.updateTopic(UpdateTopicRequest.newBuilder()
                        .setTopic(Topic.newBuilder().setName(topicName.toString()).putLabels("team", "a"))
                        .setUpdateMask(mask).build()))
                        .isInstanceOf(InvalidArgumentException.class).hasMessageContaining("update_mask");
            }

            assertThat(subscriptionAdminClient.getSubscription(subName).getEnableMessageOrdering()).isFalse();
            assertThat(subscriptionAdminClient.getSubscription(subName).getLabelsMap()).isEmpty();
            assertThat(topicAdminClient.getTopic(topicName).getLabelsMap()).isEmpty();
        } finally {
            deleteQuietly(subName, topicName);
        }
    }

    @Test
    @Order(44)
    void labelThatPubSubDoesNotAllowIsRefused() {
        ProjectTopicName topicName = ProjectTopicName.of(PROJECT_ID, TestFixtures.uniqueName("label-topic"));
        ProjectTopicName badTopic = ProjectTopicName.of(PROJECT_ID, TestFixtures.uniqueName("label-bad-topic"));
        ProjectSubscriptionName subName = ProjectSubscriptionName.of(PROJECT_ID, TestFixtures.uniqueName("label-sub"));
        try {
            topicAdminClient.createTopic(Topic.newBuilder().setName(topicName.toString()).putLabels("team", "a").build());

            assertThatThrownBy(() -> topicAdminClient.createTopic(
                    Topic.newBuilder().setName(badTopic.toString()).putLabels("Team", "a").build()))
                    .isInstanceOf(InvalidArgumentException.class).hasMessageContaining("Invalid labels");
            assertThatThrownBy(() -> topicAdminClient.updateTopic(UpdateTopicRequest.newBuilder()
                    .setTopic(Topic.newBuilder().setName(topicName.toString()).putLabels("team", "A"))
                    .setUpdateMask(FieldMask.newBuilder().addPaths("labels")).build()))
                    .isInstanceOf(InvalidArgumentException.class).hasMessageContaining("Invalid labels");
            assertThatThrownBy(() -> subscriptionAdminClient.createSubscription(Subscription.newBuilder()
                    .setName(subName.toString()).setTopic(topicName.toString()).putLabels("a.b", "a").build()))
                    .isInstanceOf(InvalidArgumentException.class).hasMessageContaining("Invalid labels");

            assertThat(topicAdminClient.getTopic(topicName).getLabelsMap()).isEqualTo(Map.of("team", "a"));
        } finally {
            deleteQuietly(subName, topicName);
            try {
                topicAdminClient.deleteTopic(badTopic);
            } catch (Exception ignored) {
                // Only there when the create was not refused.
            }
        }
    }

    @Test
    @Order(45)
    void resourceNameThatPubSubDoesNotAllowIsRefused() {
        ProjectTopicName topicName = ProjectTopicName.of(PROJECT_ID, TestFixtures.uniqueName("name-topic"));
        ProjectTopicName badTopic = ProjectTopicName.of(PROJECT_ID, TestFixtures.uniqueName("google-topic"));
        ProjectSubscriptionName badSub = ProjectSubscriptionName.of(PROJECT_ID, TestFixtures.uniqueName("1-sub"));
        try {
            topicAdminClient.createTopic(topicName);

            assertThatThrownBy(() -> topicAdminClient.createTopic(badTopic))
                    .isInstanceOf(InvalidArgumentException.class).hasMessageContaining("Invalid resource name given");
            assertThatThrownBy(() -> topicAdminClient.getTopic(badTopic))
                    .isInstanceOf(InvalidArgumentException.class).hasMessageContaining("Invalid resource name given");
            assertThatThrownBy(() -> subscriptionAdminClient.createSubscription(
                    badSub, topicName, PushConfig.getDefaultInstance(), 10))
                    .isInstanceOf(InvalidArgumentException.class).hasMessageContaining("Invalid resource name given");
        } finally {
            deleteQuietly(badSub, topicName);
            try {
                topicAdminClient.deleteTopic(badTopic);
            } catch (Exception ignored) {
                // Only there when the create was not refused.
            }
        }
    }

    @Test
    @Order(46)
    void openStreamEndsWhenItsSubscriptionIsDeleted() throws Exception {
        assertThatStreamEndsAfter(subscriptionAdminClient::deleteSubscription, NotFoundException.class);
    }

    @Test
    @Order(47)
    void openStreamEndsWhenItsSubscriptionIsDetached() throws Exception {
        assertThatStreamEndsAfter(subscription -> topicAdminClient.detachSubscription(
                DetachSubscriptionRequest.newBuilder().setSubscription(subscription.toString()).build()),
                FailedPreconditionException.class);
    }

    @Test
    @Order(48)
    void cloudStorageConfigIsCheckedAndUpdatedByField() throws Exception {
        ProjectTopicName topicName = ProjectTopicName.of(PROJECT_ID, TestFixtures.uniqueName("export-topic"));
        ProjectSubscriptionName subName = ProjectSubscriptionName.of(PROJECT_ID, TestFixtures.uniqueName("export-sub"));
        String bucket = TestFixtures.uniqueName("export-bucket");
        Subscription.Builder subscription = Subscription.newBuilder()
                .setName(subName.toString()).setTopic(topicName.toString());
        try (Storage storage = TestFixtures.storageClient()) {
            try {
                topicAdminClient.createTopic(topicName);
                assertThatThrownBy(() -> subscriptionAdminClient.createSubscription(subscription.clone()
                        .setCloudStorageConfig(CloudStorageConfig.newBuilder().setBucket(bucket)).build()))
                        .isInstanceOf(PermissionDeniedException.class)
                        .hasMessageContaining("or the bucket does not exist.");

                storage.create(BucketInfo.of(bucket));
                Subscription created = subscriptionAdminClient.createSubscription(subscription.clone()
                        .setCloudStorageConfig(CloudStorageConfig.newBuilder()
                                .setBucket(bucket).setMaxDuration(seconds(60))).build());
                assertThat(created.getCloudStorageConfig().hasTextConfig()).isTrue();
                assertThat(created.getCloudStorageConfig().getState()).isEqualTo(CloudStorageConfig.State.ACTIVE);
                assertThat(created.getAckDeadlineSeconds()).isEqualTo(60);

                Subscription updated = subscriptionAdminClient.updateSubscription(subscription.clone()
                        .setCloudStorageConfig(CloudStorageConfig.newBuilder()
                                .setAvroConfig(CloudStorageConfig.AvroConfig.newBuilder().setWriteMetadata(true)))
                        .build(), FieldMask.newBuilder()
                        .addPaths("cloud_storage_config.avro_config.write_metadata").build());
                assertThat(updated.getCloudStorageConfig().getAvroConfig().getWriteMetadata()).isTrue();
                assertThat(updated.getCloudStorageConfig().getMaxDuration()).isEqualTo(seconds(60));
            } finally {
                deleteQuietly(subName, topicName);
                storage.delete(bucket);
            }
        }
    }

    @Test
    @Order(49)
    void cloudStorageSubscriptionWritesItsMessagesToFiles() throws Exception {
        ProjectTopicName topicName = ProjectTopicName.of(PROJECT_ID, TestFixtures.uniqueName("files-topic"));
        ProjectSubscriptionName subName = ProjectSubscriptionName.of(PROJECT_ID, TestFixtures.uniqueName("files-sub"));
        String bucket = TestFixtures.uniqueName("files-bucket");
        try (Storage storage = TestFixtures.storageClient()) {
            try {
                topicAdminClient.createTopic(topicName);
                storage.create(BucketInfo.of(bucket));
                subscriptionAdminClient.createSubscription(Subscription.newBuilder()
                        .setName(subName.toString()).setTopic(topicName.toString())
                        .setCloudStorageConfig(CloudStorageConfig.newBuilder().setBucket(bucket)
                                .setFilenamePrefix("text/").setFilenameSuffix(".txt")).build());
                publishOne(topicName, "one");
                publishOne(topicName, "two");
                assertThatThrownBy(() -> subscriptionAdminClient.pull(subName, 1))
                        .isInstanceOf(FailedPreconditionException.class)
                        .hasMessageContaining("This method is not supported for this subscription type.");

                // A change of the config writes the open file, so the test need not wait a minute for it.
                subscriptionAdminClient.updateSubscription(Subscription.newBuilder().setName(subName.toString())
                        .setCloudStorageConfig(CloudStorageConfig.newBuilder().setBucket(bucket)
                                .setFilenamePrefix("avro/").setAvroConfig(CloudStorageConfig.AvroConfig.newBuilder()
                                        .setWriteMetadata(true))).build(),
                        FieldMask.newBuilder().addPaths("cloud_storage_config").build());
                Blob text = onlyBlob(storage, bucket, "text/");
                assertThat(text.getName())
                        .matches("text/\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\d\\+00:00_[0-9a-f]{6}\\.txt");
                assertThat(text.getContentType()).isEqualTo("application/octet-stream");
                assertThat(new String(text.getContent(), StandardCharsets.UTF_8)).isEqualTo("one\ntwo\n");

                publishOne(topicName, "three");
                subscriptionAdminClient.deleteSubscription(subName);
                assertThat(new String(onlyBlob(storage, bucket, "avro/").getContent(), StandardCharsets.ISO_8859_1))
                        .startsWith("Obj\u0001").contains("\"PubsubMessageWithMetadata\"")
                        .contains(subName.getSubscription()).contains("three");
            } finally {
                deleteQuietly(subName, topicName);
                storage.list(bucket).iterateAll().forEach(blob -> storage.delete(blob.getBlobId()));
                storage.delete(bucket);
            }
        }
    }

    private static Blob onlyBlob(Storage storage, String bucket, String prefix) {
        List<Blob> blobs = new ArrayList<>();
        storage.list(bucket, Storage.BlobListOption.prefix(prefix)).iterateAll().forEach(blobs::add);
        assertThat(blobs).hasSize(1);
        return blobs.getFirst();
    }

    private static void assertThatStreamEndsAfter(Consumer<ProjectSubscriptionName> change,
            Class<? extends Throwable> error) throws Exception {
        ProjectTopicName topicName = ProjectTopicName.of(PROJECT_ID, TestFixtures.uniqueName("end-topic"));
        ProjectSubscriptionName subName = ProjectSubscriptionName.of(PROJECT_ID, TestFixtures.uniqueName("end-sub"));
        SubscriberStubSettings subscriberStubSettings = SubscriberStubSettings.newBuilder()
                .setTransportChannelProvider(channelProvider)
                .setCredentialsProvider(credentialsProvider)
                .build();
        try (GrpcSubscriberStub subscriberStub = GrpcSubscriberStub.create(subscriberStubSettings)) {
            topicAdminClient.createTopic(topicName);
            subscriptionAdminClient.createSubscription(subName, topicName, PushConfig.getDefaultInstance(), 60);
            BidiStream<StreamingPullRequest, StreamingPullResponse> stream =
                    subscriberStub.streamingPullCallable().call();
            CompletableFuture<Void> open = new CompletableFuture<>();
            CompletableFuture<Void> reading = CompletableFuture.runAsync(() -> {
                for (StreamingPullResponse response : stream) {
                    open.complete(null);
                }
            });
            stream.send(StreamingPullRequest.newBuilder()
                    .setSubscription(subName.toString())
                    .setStreamAckDeadlineSeconds(60)
                    .build());
            publishOne(topicName, "first");
            open.get(10, TimeUnit.SECONDS);

            change.accept(subName);

            assertThatThrownBy(() -> reading.get(60, TimeUnit.SECONDS)).hasCauseInstanceOf(error);
        } finally {
            deleteQuietly(subName, topicName);
        }
    }

    private static void assertPushConfigAndPullDelivery(ProjectTopicName topic, ProjectSubscriptionName sub,
            boolean explicitConfig) throws Exception {
        Subscription stored = subscriptionAdminClient.getSubscription(sub);
        assertThat(stored.hasPushConfig()).isEqualTo(explicitConfig);
        assertThat(stored.getPushConfig()).isEqualTo(PushConfig.getDefaultInstance());

        publishOne(topic, "after-update");
        assertThat(subscriptionAdminClient.pull(sub, 1).getReceivedMessagesList())
                .extracting(received -> received.getMessage().getData().toStringUtf8())
                .containsExactly("after-update");
    }

    // Waits for the expected messages, then a little longer so anything sent past them shows up too.
    private static int settledSize(List<ReceivedMessage> received, int expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (received.size() < expected && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        Thread.sleep(500);
        return received.size();
    }

    private static void publishMany(ProjectTopicName topicName, int count) throws Exception {
        Publisher publisher = Publisher.newBuilder(topicName)
                .setChannelProvider(channelProvider)
                .setCredentialsProvider(credentialsProvider)
                .build();
        try {
            List<ApiFuture<String>> published = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                published.add(publisher.publish(PubsubMessage.newBuilder()
                        .setData(ByteString.copyFromUtf8("message-" + i))
                        .build()));
            }
            ApiFutures.allAsList(published).get(30, TimeUnit.SECONDS);
        } finally {
            publisher.shutdown();
            publisher.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    private static void publishOne(ProjectTopicName topicName, String data) throws Exception {
        Publisher publisher = Publisher.newBuilder(topicName)
                .setChannelProvider(channelProvider)
                .setCredentialsProvider(credentialsProvider)
                .build();
        try {
            publisher.publish(PubsubMessage.newBuilder()
                    .setData(ByteString.copyFromUtf8(data))
                    .build()).get(10, TimeUnit.SECONDS);
        } finally {
            publisher.shutdown();
            publisher.awaitTermination(5, TimeUnit.SECONDS);
        }
    }
}
