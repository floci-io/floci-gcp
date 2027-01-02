package io.floci.gcp.services.pubsub;

import com.google.protobuf.ByteString;
import com.google.protobuf.Timestamp;
import com.google.protobuf.util.Durations;
import com.google.protobuf.util.Timestamps;
import com.google.pubsub.v1.BigQueryConfig;
import com.google.pubsub.v1.CloudStorageConfig;
import com.google.pubsub.v1.ExpirationPolicy;
import com.google.pubsub.v1.PubsubMessage;
import com.google.pubsub.v1.PushConfig;
import com.google.pubsub.v1.ReceivedMessage;
import io.floci.core.json.CoreJackson;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.GcpResourceNames;
import io.floci.gcp.core.common.ReachableUri;
import io.floci.gcp.core.common.ServiceDescriptor;
import io.floci.gcp.core.common.ServiceProtocol;
import io.floci.gcp.core.common.ServiceRegistry;
import io.floci.gcp.lifecycle.GrpcServerManager;
import io.floci.gcp.services.iam.IamService;
import io.floci.gcp.services.iamcredentials.IamCredentialsService;
import io.floci.gcp.services.pubsub.model.StoredMessage;
import io.floci.gcp.services.pubsub.model.StoredSchemaSettings;
import io.floci.gcp.services.pubsub.model.StoredSnapshot;
import io.floci.gcp.services.pubsub.model.StoredSubscription;
import io.floci.gcp.services.pubsub.model.StoredTopic;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.InputStream;
import java.net.InetAddress;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

@ApplicationScoped
public class PubSubService {

    private static final Logger LOG = Logger.getLogger(PubSubService.class);

    private static final Predicate<Map<String, String>> NEVER_MATCHES = attributes -> false;

    public static final int MIN_ACK_DEADLINE_SECONDS = 10;

    public static final int MAX_ACK_DEADLINE_SECONDS = 600;

    private static final int MIN_STREAM_ACK_DEADLINE_SECONDS = MIN_ACK_DEADLINE_SECONDS;
    private static final int EXACTLY_ONCE_ACK_DEADLINE_SECONDS = 60;

    private static final Duration LEASE_EXPIRY_INTERVAL = Duration.ofSeconds(1);

    private static final int LOCK_STRIPES = 256;

    /** What Pub/Sub shows as the topic of a subscription or snapshot whose topic was deleted. */
    public static final String DELETED_TOPIC = "_deleted-topic_";

    private static final Duration SNAPSHOT_LIFETIME = Duration.ofDays(7);

    private static final Duration MIN_SNAPSHOT_LIFETIME = Duration.ofHours(1);

    private static final DateTimeFormatter DEAD_LETTER_PUBLISH_TIME =
            DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSxxx").withZone(ZoneOffset.UTC);

    private static final Runnable NO_FOLLOW_UP = () -> { };

    private static final int RESPONSE_BYTES_PER_MESSAGE = 96;

    private static final int RESPONSE_BYTES_PER_ATTRIBUTE = 12;
    // How often the files of Cloud Storage subscriptions are looked at.
    private static final Duration FILE_INTERVAL = Duration.ofSeconds(1);
    private static final CopyOnWriteArrayList<OpenStream> NO_STREAMS = new CopyOnWriteArrayList<>();

    private final StorageBackend<String, StoredTopic> topicStore;
    private final StorageBackend<String, StoredSubscription> subStore;
    private final StorageBackend<String, StoredSnapshot> snapshotStore;

    private final ConcurrentHashMap<String, ConcurrentLinkedDeque<QueuedMessage>> queues = new ConcurrentHashMap<>();
    // Each lease map is also the lock for moving that subscription's messages between queue and leases,
    // so a seek never misses a message in transit. It is the innermost lock, so never notify listeners under it.
    private final ConcurrentHashMap<String, ConcurrentHashMap<String, Lease>> delivered = new ConcurrentHashMap<>();
    // The open streams of each subscription name, oldest first. They outlive a delete until each one has ended.
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<OpenStream>> listeners = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Predicate<Map<String, String>>> compiledFilters = new ConcurrentHashMap<>();
    // What each snapshot retains, oldest first: its subscription's unacked backlog when it was created, then every
    // message published to its topic since. In memory only, like the queues, so a snapshot that survives a restart
    // keeps its metadata with an empty backlog.
    private final ConcurrentHashMap<String, Backlog> backlogs = new ConcurrentHashMap<>();
    // Push messages a subscription has not had acknowledged yet (sent or awaiting a retry), with how many
    // deliveries of each are still in flight (a retry and a seek can push the same message at once). They never
    // enter the queues or leases, but a snapshot of a push subscription captures them like any unacked message.
    private final ConcurrentHashMap<String, ConcurrentHashMap<StoredMessage, Integer>> pendingPush =
            new ConcurrentHashMap<>();
    // Publishing a message (backlog appends and queue adds), creating a snapshot and seeking to one all hold the
    // topic's lock, so a message is either captured by them or added after them, never both and never neither.
    // It is taken before a subscription's lease lock and after the lock of an IAM policy, never the other way round.
    private final ConcurrentHashMap<String, Object> topicLocks = new ConcurrentHashMap<>();
    // Striped by subscription name. Every write of a subscription holds its lock from the read or check it rests on
    // until its queue and leases are set up or dropped. So a change never brings a deleted subscription back or pairs
    // exactly-once delivery with a push endpoint or an export config, and one of two creates of a name fails.
    // A delete takes the lock of the IAM policy inside it, and a file of a Cloud Storage subscription the lease lock.
    // It is never taken inside the topic or a lease lock.
    private final Object[] subscriptionLocks = lockStripes();
    // Striped by snapshot name. Every write of a snapshot holds its lock from the check it rests on until its backlog is
    // set up, changed or dropped. So an update never brings a deleted snapshot back, and one of two creates of a name
    // fails. A create takes the topic lock inside it and a delete takes the lock of the IAM policy. It is never taken
    // inside either.
    private final Object[] snapshotLocks = lockStripes();
    // Where each BigQuery subscription stands, by name and incarnation, as of its last create or update.
    // Never read under another lock, and written under the subscription's own.
    private final ConcurrentHashMap<String, ExportState> exportStates = new ConcurrentHashMap<>();
    // The subscription as it was when its last file failed because the bucket was gone, by name. Another bucket or
    // subscription since then makes an entry void.
    private final ConcurrentHashMap<String, StoredSubscription> missingBuckets = new ConcurrentHashMap<>();
    private final AtomicLong messageIdCounter = new AtomicLong(0);

    // Both resolved on use: BigQuery depends on Cloud Storage, which depends on this service.
    private final Supplier<BigQueryExportWriter> bigQueryWriter;
    private final Supplier<CloudStorageExportWriter> cloudStorageWriter;
    private final ServiceRegistry serviceRegistry;
    private final EmulatorConfig config;
    private final GrpcServerManager grpcServerManager;
    private final IamService iamService;
    private final IamCredentialsService iamCredentialsService;
    private final PubSubSchemaService schemaService;
    private final HttpClient httpClient;
    private final ExecutorService pushDeliveryExecutor;
    private final ScheduledExecutorService pushRetryExecutor;
    private final ScheduledExecutorService leaseExpiryExecutor;
    // Writes the files of Cloud Storage subscriptions, so that a large one does not hold up the lease expiry thread.
    private final ScheduledExecutorService fileExecutor = Executors.newSingleThreadScheduledExecutor();
    // Runs the stream deliveries of a due wake, so that they do not hold up the lease expiry thread.
    private final ExecutorService streamWakeExecutor;
    private final Set<String> pendingStreamWakes = ConcurrentHashMap.newKeySet();
    // How long a stream waits for a message after its Publish call has ended, so that a publisher
    // has the message ID before its subscriber gets the message.
    private final Duration streamDeliveryDelay;
    private final Clock clock;
    // Null outside tests: a push then waits the subscription's ack deadline.
    private final Duration pushRequestTimeoutOverride;
    private static final ObjectMapper OBJECT_MAPPER = CoreJackson.jsonMapper();

    @Inject
    jakarta.enterprise.inject.Instance<io.floci.gcp.services.eventarc.EventarcService> eventarcServiceInstance;

    @Inject
    public PubSubService(ServiceRegistry serviceRegistry, EmulatorConfig config,
            StorageFactory storageFactory, GrpcServerManager grpcServerManager, IamService iamService,
            IamCredentialsService iamCredentialsService, PubSubSchemaService schemaService,
            Instance<PubSubBigQueryWriter> bigQueryWriters,
            Instance<PubSubCloudStorageWriter> cloudStorageWriters) {
        this.bigQueryWriter = bigQueryWriters::get;
        this.cloudStorageWriter = cloudStorageWriters::get;
        this.serviceRegistry = serviceRegistry;
        this.config = config;
        this.grpcServerManager = grpcServerManager;
        this.iamService = iamService;
        this.iamCredentialsService = iamCredentialsService;
        this.schemaService = schemaService;
        this.httpClient = newPushHttpClient();
        this.pushDeliveryExecutor = Executors.newCachedThreadPool();
        this.pushRetryExecutor = Executors.newScheduledThreadPool(1);
        this.leaseExpiryExecutor = Executors.newSingleThreadScheduledExecutor();
        this.streamWakeExecutor = Executors.newCachedThreadPool();
        this.clock = Clock.systemUTC();
        this.pushRequestTimeoutOverride = null;
        Duration configuredDelay = config.services().pubsub().streamDeliveryDelay();
        this.streamDeliveryDelay = configuredDelay.isNegative() ? Duration.ZERO : configuredDelay;
        this.topicStore = storageFactory.createGlobal("pubsub-topics", "pubsub-topics.json",
                new TypeReference<Map<String, StoredTopic>>() {});
        this.subStore = storageFactory.createGlobal("pubsub-subs", "pubsub-subs.json",
                new TypeReference<Map<String, StoredSubscription>>() {});
        this.snapshotStore = storageFactory.createGlobal("pubsub-snapshots", "pubsub-snapshots.json",
                new TypeReference<Map<String, StoredSnapshot>>() {});
    }

    PubSubService(StorageBackend<String, StoredTopic> topicStore,
            StorageBackend<String, StoredSubscription> subStore,
            StorageBackend<String, StoredSnapshot> snapshotStore,
            IamService iamService) {
        this(topicStore, subStore, snapshotStore, iamService, Clock.systemUTC());
    }

    PubSubService(StorageBackend<String, StoredTopic> topicStore,
            StorageBackend<String, StoredSubscription> subStore,
            StorageBackend<String, StoredSnapshot> snapshotStore,
            IamService iamService,
            Clock clock) {
        this(topicStore, subStore, snapshotStore, iamService, clock, Executors.newScheduledThreadPool(1), null);
    }

    PubSubService(StorageBackend<String, StoredTopic> topicStore,
            StorageBackend<String, StoredSubscription> subStore,
            StorageBackend<String, StoredSnapshot> snapshotStore,
            IamService iamService,
            Clock clock,
            ScheduledExecutorService pushRetryExecutor,
            Duration pushRequestTimeoutOverride) {
        this(topicStore, subStore, snapshotStore, iamService, clock, pushRetryExecutor, pushRequestTimeoutOverride,
                null);
    }

    PubSubService(StorageBackend<String, StoredTopic> topicStore,
            StorageBackend<String, StoredSubscription> subStore,
            StorageBackend<String, StoredSnapshot> snapshotStore,
            IamService iamService,
            Clock clock,
            ScheduledExecutorService pushRetryExecutor,
            Duration pushRequestTimeoutOverride,
            IamCredentialsService iamCredentialsService) {
        this(topicStore, subStore, snapshotStore, iamService, clock, pushRetryExecutor, pushRequestTimeoutOverride,
                iamCredentialsService, Duration.ZERO);
    }

    PubSubService(StorageBackend<String, StoredTopic> topicStore,
            StorageBackend<String, StoredSubscription> subStore,
            StorageBackend<String, StoredSnapshot> snapshotStore,
            IamService iamService,
            Clock clock,
            ScheduledExecutorService pushRetryExecutor,
            Duration pushRequestTimeoutOverride,
            IamCredentialsService iamCredentialsService,
            Duration streamDeliveryDelay) {
        this(topicStore, subStore, snapshotStore, iamService, clock, pushRetryExecutor, pushRequestTimeoutOverride,
                iamCredentialsService, streamDeliveryDelay, BigQueryExportWriter.NONE);
    }

    PubSubService(StorageBackend<String, StoredTopic> topicStore,
            StorageBackend<String, StoredSubscription> subStore,
            StorageBackend<String, StoredSnapshot> snapshotStore,
            IamService iamService,
            Clock clock,
            ScheduledExecutorService pushRetryExecutor,
            Duration pushRequestTimeoutOverride,
            IamCredentialsService iamCredentialsService,
            Duration streamDeliveryDelay,
            BigQueryExportWriter bigQueryWriter) {
        this(topicStore, subStore, snapshotStore, iamService, clock, pushRetryExecutor, pushRequestTimeoutOverride,
                iamCredentialsService, streamDeliveryDelay, bigQueryWriter,
                new PubSubSchemaService(new InMemoryStorage<>(), clock, iamService));
    }

    PubSubService(StorageBackend<String, StoredTopic> topicStore,
            StorageBackend<String, StoredSubscription> subStore,
            StorageBackend<String, StoredSnapshot> snapshotStore,
            IamService iamService,
            Clock clock,
            ScheduledExecutorService pushRetryExecutor,
            Duration pushRequestTimeoutOverride,
            IamCredentialsService iamCredentialsService,
            Duration streamDeliveryDelay,
            BigQueryExportWriter bigQueryWriter,
            PubSubSchemaService schemaService) {
        this(topicStore, subStore, snapshotStore, iamService, clock, pushRetryExecutor, pushRequestTimeoutOverride,
                iamCredentialsService, streamDeliveryDelay, bigQueryWriter, schemaService,
                CloudStorageExportWriter.NONE);
    }

    PubSubService(StorageBackend<String, StoredTopic> topicStore,
            StorageBackend<String, StoredSubscription> subStore,
            StorageBackend<String, StoredSnapshot> snapshotStore,
            IamService iamService,
            Clock clock,
            ScheduledExecutorService pushRetryExecutor,
            Duration pushRequestTimeoutOverride,
            IamCredentialsService iamCredentialsService,
            Duration streamDeliveryDelay,
            BigQueryExportWriter bigQueryWriter,
            PubSubSchemaService schemaService,
            CloudStorageExportWriter cloudStorageWriter) {
        this.bigQueryWriter = () -> bigQueryWriter;
        this.cloudStorageWriter = () -> cloudStorageWriter;
        this.topicStore = topicStore;
        this.subStore = subStore;
        this.snapshotStore = snapshotStore;
        this.iamService = iamService;
        this.iamCredentialsService = iamCredentialsService;
        this.schemaService = schemaService;
        this.httpClient = newPushHttpClient();
        this.pushDeliveryExecutor = Executors.newCachedThreadPool();
        this.pushRetryExecutor = pushRetryExecutor;
        this.leaseExpiryExecutor = Executors.newSingleThreadScheduledExecutor();
        this.streamWakeExecutor = Executors.newCachedThreadPool();
        this.clock = clock;
        this.pushRequestTimeoutOverride = pushRequestTimeoutOverride;
        this.streamDeliveryDelay = streamDeliveryDelay;
        this.serviceRegistry = null;
        this.config = null;
        this.grpcServerManager = null;
        registerPolicyResolvers();
    }

    /** Stops accepting push deliveries and waits for the running ones to end, for tests. */
    boolean drainPushDeliveries(Duration timeout) throws InterruptedException {
        pushDeliveryExecutor.shutdown();
        return pushDeliveryExecutor.awaitTermination(timeout.toMillis(), TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    void shutdownExecutors() {
        leaseExpiryExecutor.shutdownNow();
        pushRetryExecutor.shutdownNow();
        pushDeliveryExecutor.shutdownNow();
        streamWakeExecutor.shutdownNow();
        fileExecutor.shutdownNow();
    }

    void onStart(@Observes StartupEvent ev) {
        serviceRegistry.register(ServiceDescriptor.builder("pubsub")
                .enabled(config.services().pubsub().enabled())
                .storageKey("pubsub")
                .protocol(ServiceProtocol.GRPC)
                .resourceClasses(PubSubPublisherController.class, PubSubSubscriberController.class,
                        PubSubSchemaController.class, PubSubRestController.class,
                        PubSubSchemaRestController.class)
                .api("pubsub.googleapis.com", "Cloud Pub/Sub API")
                .usageAdapter(new PubSubServiceUsageAdapter())
                .build());
        grpcServerManager.bind(new PubSubPublisherController(this));
        grpcServerManager.bind(new PubSubSubscriberController(this));
        grpcServerManager.bind(new PubSubSchemaController(schemaService));
        registerPolicyResolvers();
        leaseExpiryExecutor.scheduleWithFixedDelay(this::expireLeasesSafely,
                LEASE_EXPIRY_INTERVAL.toMillis(), LEASE_EXPIRY_INTERVAL.toMillis(), TimeUnit.MILLISECONDS);
        fileExecutor.scheduleWithFixedDelay(this::writeDueFilesSafely,
                FILE_INTERVAL.toMillis(), FILE_INTERVAL.toMillis(), TimeUnit.MILLISECONDS);
    }

    private void registerPolicyResolvers() {
        iamService.registerPolicyResourceResolver("projects/*/topics/*", this::getTopic);
        iamService.registerPolicyResourceResolver("projects/*/subscriptions/*", this::getSubscription);
        iamService.registerPolicyResourceResolver("projects/*/snapshots/*", this::getSnapshot);
        iamService.registerPolicyResourceResolver("projects/*/schemas/*", schemaService::requireForPolicy);
        // Matches the collection and a name with an empty id, which the pattern above does not.
        iamService.registerPolicyResourceResolver("projects/*/schemas", schemaService::requireForPolicy);
        PubSubTestablePermissions.register(iamService);
    }

    // ── Names ──────────────────────────────────────────────────────────────────

    // Releases before this check stored any name. A resource saved under one of those stays usable.
    private static void requireName(PubSubResourceName kind, StorageBackend<String, ?> store, String name) {
        if (!kind.matches(name) && (name == null || store.get(name).isEmpty())) {
            kind.requireValid(name);
        }
    }

    public void requireTopicName(String name) {
        requireName(PubSubResourceName.TOPIC, topicStore, name);
    }

    public void requireSubscriptionName(String name) {
        requireName(PubSubResourceName.SUBSCRIPTION, subStore, name);
    }

    private void requireSnapshotName(String name) {
        requireName(PubSubResourceName.SNAPSHOT, snapshotStore, name);
    }

    // Pub/Sub checks the topic first. It gives a subscription without a name a name of its own, so an empty one passes.
    void requireNamesOfNewSubscription(String name, String topicName) {
        requireTopicName(topicName);
        if (!name.isEmpty()) {
            PubSubResourceName.SUBSCRIPTION.requireValid(name);
        }
    }

    // ── Topics ─────────────────────────────────────────────────────────────────

    public StoredTopic createTopic(String name) {
        return createTopic(name, null, null);
    }

    public StoredTopic createTopic(String name, Map<String, String> labels, String messageRetentionDuration) {
        return createTopic(name, labels, messageRetentionDuration, null);
    }

    public StoredTopic createTopic(String name, Map<String, String> labels, String messageRetentionDuration,
            Map<String, Object> messageStoragePolicy) {
        return createTopic(name, labels, messageRetentionDuration, messageStoragePolicy, null);
    }

    public StoredTopic createTopic(String name, Map<String, String> labels, String messageRetentionDuration,
            Map<String, Object> messageStoragePolicy, TopicSchemaSettings.Values schemaSettings) {
        return createTopic(name, labels, messageRetentionDuration, messageStoragePolicy, schemaSettings, null);
    }

    public StoredTopic createTopic(String name, Map<String, String> labels, String messageRetentionDuration,
            Map<String, Object> messageStoragePolicy, TopicSchemaSettings.Values schemaSettings, String kmsKeyName) {
        LOG.infof("createTopic name=%s", name);
        PubSubResourceName.TOPIC.requireValid(name);
        ResourceLabels.requireValid(labels);
        TopicKmsKey.requireValid(kmsKeyName);
        MessageRetention.requireInRange(blankToNull(messageRetentionDuration));
        synchronized (topicLock(name)) {
            if (topicStore.get(name).isPresent()) {
                LOG.warnf("createTopic failed: topic already exists name=%s", name);
                throw PubSubResourceName.alreadyExists(name);
            }
            TopicMessageStoragePolicy.requireRegions(messageStoragePolicy);
            StoredTopic topic = new StoredTopic(name);
            topic.setCreationId(UUID.randomUUID().toString());
            topic.setLabels(emptyToNull(labels));
            topic.setMessageRetentionDuration(blankToNull(messageRetentionDuration));
            topic.setMessageStoragePolicy(messageStoragePolicy);
            topic.setKmsKeyName(blankToNull(kmsKeyName));
            if (schemaSettings != null) {
                topic.setSchemaSettings(schemaService.bind(name, null, schemaSettings, TopicSchemaSettings.Named.ALL));
            }
            topicStore.put(name, topic);
            return topic;
        }
    }

    boolean hasSchemaSettings(String topicName) {
        return topicStore.get(topicName).map(StoredTopic::getSchemaSettings).isPresent();
    }

    /** Returns the schema settings of a topic as a response shows them, or null when the topic has none. */
    public TopicSchemaSettings.Values shownSchemaSettings(StoredTopic topic) {
        StoredSchemaSettings settings = topic.getSchemaSettings();
        return settings == null ? null : schemaService.shown(settings);
    }

    // What the topic stores after an update: new settings, or the ones it has when the mask leaves them alone.
    private StoredSchemaSettings schemaSettingsAfter(StoredTopic topic, TopicSchemaSettings.Values requested,
            List<String> protoMaskPaths) {
        StoredSchemaSettings current = topic.getSchemaSettings();
        if (!TopicSchemaSettings.masked(protoMaskPaths)) {
            return current;
        }
        TopicSchemaSettings.Values wanted = TopicSchemaSettings.merged(current, requested, protoMaskPaths);
        return wanted == null ? null
                : schemaService.bind(topic.getName(), current, wanted, TopicSchemaSettings.named(protoMaskPaths));
    }

    public StoredTopic getTopic(String name) {
        LOG.debugf("getTopic name=%s", name);
        requireTopicName(name);
        return topicStore.get(name)
                .orElseThrow(() -> PubSubResourceName.notFound(name));
    }

    public List<StoredTopic> listTopics(String project) {
        LOG.debugf("listTopics project=%s", project);
        String prefix = "projects/" + project + "/topics/";
        List<StoredTopic> topics = topicStore.scan(k -> k.startsWith(prefix));
        LOG.debugf("listTopics project=%s count=%d", project, topics.size());
        return topics;
    }

    public StoredTopic updateTopic(String name, com.google.pubsub.v1.Topic topicProto,
            com.google.protobuf.FieldMask updateMask) {
        LOG.infof("updateTopic name=%s", name);
        requireTopicName(name);
        ResourceLabels.requireValid(topicProto.getLabelsMap());
        synchronized (topicLock(name)) {
            StoredTopic stored = getTopic(name);
            UpdateMaskPaths.TOPIC.requirePresent(updateMask.getPathsList());
            if (updateMask.getPathsList().contains("message_retention_duration")
                    && topicProto.hasMessageRetentionDuration()) {
                MessageRetention.requireInRange(topicProto.getMessageRetentionDuration());
            }
            UpdateMaskPaths.TOPIC.requireMutable(updateMask.getPathsList());
            if (updateMask.getPathsList().contains(TopicKmsKey.MASK)) {
                TopicKmsKey.requireValid(topicProto.getKmsKeyName());
            }
            boolean replacePolicy = TopicMessageStoragePolicy.masked(updateMask.getPathsList());
            Map<String, Object> storagePolicy = TopicMessageStoragePolicy.toStored(topicProto);
            if (replacePolicy) {
                TopicMessageStoragePolicy.requireRegions(storagePolicy);
            }
            StoredSchemaSettings schemaSettings = schemaSettingsAfter(stored,
                    TopicSchemaSettings.fromProto(topicProto), updateMask.getPathsList());
            StoredTopic updated = stored.copy();
            if (replacePolicy) {
                updated.setMessageStoragePolicy(storagePolicy);
            }
            updated.setSchemaSettings(schemaSettings);
            for (String path : updateMask.getPathsList()) {
                switch (path) {
                    case "labels" -> updated.setLabels(topicProto.getLabelsMap().isEmpty() ? null
                            : new java.util.HashMap<>(topicProto.getLabelsMap()));
                    case "message_retention_duration" -> updated.setMessageRetentionDuration(
                            topicProto.hasMessageRetentionDuration()
                                    ? Durations.toString(topicProto.getMessageRetentionDuration()) : null);
                    case TopicKmsKey.MASK -> updated.setKmsKeyName(blankToNull(topicProto.getKmsKeyName()));
                }
            }
            topicStore.put(name, updated);
            return updated;
        }
    }

    public StoredTopic updateTopic(String name, Map<String, String> labels,
            String messageRetentionDuration, Map<String, Object> messageStoragePolicy,
            List<String> updateMaskPaths) {
        return updateTopic(name, labels, messageRetentionDuration, messageStoragePolicy, null, updateMaskPaths);
    }

    public StoredTopic updateTopic(String name, Map<String, String> labels,
            String messageRetentionDuration, Map<String, Object> messageStoragePolicy,
            TopicSchemaSettings.Values schemaSettings, List<String> updateMaskPaths) {
        return updateTopic(name, labels, messageRetentionDuration, messageStoragePolicy, schemaSettings, null,
                updateMaskPaths);
    }

    public StoredTopic updateTopic(String name, Map<String, String> labels,
            String messageRetentionDuration, Map<String, Object> messageStoragePolicy,
            TopicSchemaSettings.Values schemaSettings, String kmsKeyName, List<String> updateMaskPaths) {
        LOG.infof("updateTopic name=%s", name);
        requireTopicName(name);
        ResourceLabels.requireValid(labels);
        synchronized (topicLock(name)) {
            StoredTopic stored = getTopic(name);
            List<String> protoMaskPaths = protoMaskPaths(updateMaskPaths);
            UpdateMaskPaths.TOPIC.requirePresent(protoMaskPaths);
            boolean retentionMasked = masked(updateMaskPaths, "message_retention_duration");
            if (retentionMasked) {
                MessageRetention.requireInRange(blankToNull(messageRetentionDuration));
            }
            UpdateMaskPaths.TOPIC.requireMutable(protoMaskPaths);
            boolean kmsKeyMasked = protoMaskPaths.contains(TopicKmsKey.MASK);
            if (kmsKeyMasked) {
                TopicKmsKey.requireValid(kmsKeyName);
            }
            boolean replacePolicy = TopicMessageStoragePolicy.masked(protoMaskPaths);
            if (replacePolicy) {
                TopicMessageStoragePolicy.requireRegions(messageStoragePolicy);
            }
            StoredTopic updated = stored.copy();
            updated.setSchemaSettings(schemaSettingsAfter(stored, schemaSettings, protoMaskPaths));
            if (masked(updateMaskPaths, "labels")) {
                updated.setLabels(emptyToNull(labels));
            }
            if (retentionMasked) {
                updated.setMessageRetentionDuration(blankToNull(messageRetentionDuration));
            }
            if (replacePolicy) {
                updated.setMessageStoragePolicy(messageStoragePolicy);
            }
            if (kmsKeyMasked) {
                updated.setKmsKeyName(blankToNull(kmsKeyName));
            }
            topicStore.put(name, updated);
            return updated;
        }
    }

    public void deleteTopic(String name) {
        LOG.infof("deleteTopic name=%s", name);
        requireTopicName(name);
        // A log sink publishes under the policy lock, so that one has to come before the topic lock.
        iamService.withPolicyLock(name, () -> {
            synchronized (topicLock(name)) {
                if (topicStore.get(name).isEmpty()) {
                    LOG.warnf("deleteTopic failed: topic not found name=%s", name);
                    throw PubSubResourceName.notFound(name);
                }
                iamService.deleteResourceAndPolicy(name, () -> topicStore.delete(name));
                return null;
            }
        });
    }

    // ── Subscriptions ──────────────────────────────────────────────────────────

    public StoredSubscription createSubscription(String name, String topicName, int ackDeadlineSeconds) {
        return createSubscription(name, topicName, ackDeadlineSeconds, null);
    }

    public StoredSubscription createSubscription(String name, String topicName, int ackDeadlineSeconds,
            String filter) {
        return createSubscription(name, topicName, ackDeadlineSeconds, null, false, null,
                filter, null, null, null, null, null, 0, false, false);
    }

    public StoredSubscription createSubscription(String name,
            String topicName,
            int ackDeadlineSeconds,
            Map<String, String> labels,
            boolean retainAckedMessages,
            String messageRetentionDuration,
            String filter,
            String pushEndpoint,
            Map<String, Object> bigQueryConfig,
            Map<String, Object> expirationPolicy,
            Map<String, Object> retryPolicy,
            String deadLetterTopic,
            int maxDeliveryAttempts,
            boolean enableMessageOrdering,
            boolean enableExactlyOnceDelivery) {
        return createSubscription(name, topicName, ackDeadlineSeconds, labels, retainAckedMessages,
                messageRetentionDuration, filter, pushEndpoint, null, bigQueryConfig, expirationPolicy,
                retryPolicy, deadLetterTopic, maxDeliveryAttempts, enableMessageOrdering,
                enableExactlyOnceDelivery);
    }

    public StoredSubscription createSubscription(String name,
            String topicName,
            int ackDeadlineSeconds,
            Map<String, String> labels,
            boolean retainAckedMessages,
            String messageRetentionDuration,
            String filter,
            String pushEndpoint,
            PushOidcToken pushOidcToken,
            Map<String, Object> bigQueryConfig,
            Map<String, Object> expirationPolicy,
            Map<String, Object> retryPolicy,
            String deadLetterTopic,
            int maxDeliveryAttempts,
            boolean enableMessageOrdering,
            boolean enableExactlyOnceDelivery) {
        return createSubscription(name, topicName, ackDeadlineSeconds, labels, retainAckedMessages,
                messageRetentionDuration, filter, pushEndpoint, pushOidcToken, null, null, bigQueryConfig,
                expirationPolicy, retryPolicy, deadLetterTopic, maxDeliveryAttempts, enableMessageOrdering,
                enableExactlyOnceDelivery);
    }

    public StoredSubscription createSubscription(String name,
            String topicName,
            int ackDeadlineSeconds,
            Map<String, String> labels,
            boolean retainAckedMessages,
            String messageRetentionDuration,
            String filter,
            String pushEndpoint,
            PushOidcToken pushOidcToken,
            Map<String, String> pushAttributes,
            Map<String, Object> pushWrapper,
            Map<String, Object> bigQueryConfig,
            Map<String, Object> expirationPolicy,
            Map<String, Object> retryPolicy,
            String deadLetterTopic,
            int maxDeliveryAttempts,
            boolean enableMessageOrdering,
            boolean enableExactlyOnceDelivery) {
        return createSubscription(name, topicName, ackDeadlineSeconds, labels, retainAckedMessages,
                messageRetentionDuration, filter, pushEndpoint, pushOidcToken, pushAttributes, pushWrapper,
                bigQueryConfig, null, expirationPolicy, retryPolicy, deadLetterTopic, maxDeliveryAttempts,
                enableMessageOrdering, enableExactlyOnceDelivery);
    }

    public StoredSubscription createSubscription(String name,
            String topicName,
            int ackDeadlineSeconds,
            Map<String, String> labels,
            boolean retainAckedMessages,
            String messageRetentionDuration,
            String filter,
            String pushEndpoint,
            PushOidcToken pushOidcToken,
            Map<String, String> pushAttributes,
            Map<String, Object> pushWrapper,
            Map<String, Object> bigQueryConfig,
            CloudStorageConfig cloudStorageConfig,
            Map<String, Object> expirationPolicy,
            Map<String, Object> retryPolicy,
            String deadLetterTopic,
            int maxDeliveryAttempts,
            boolean enableMessageOrdering,
            boolean enableExactlyOnceDelivery) {
        LOG.infof("createSubscription name=%s topic=%s ackDeadline=%d", name, topicName, ackDeadlineSeconds);
        requireNamesOfNewSubscription(name, topicName);
        ResourceLabels.requireValid(labels);
        String retention = blankToNull(messageRetentionDuration);
        SubscriptionExpiration.requireValid(expirationPolicy, retention);
        BigQueryExportConfig exportConfig = exportConfigOf(bigQueryConfig);
        requirePullWithExactlyOnce(enableExactlyOnceDelivery, pushEndpoint, exportConfig != null,
                cloudStorageConfig);
        SubscriptionDeadLetterPolicy deadLetterPolicy =
                SubscriptionDeadLetterPolicy.ofRequest(deadLetterTopic, maxDeliveryAttempts);
        requireValidDeadLetterPolicy(deadLetterPolicy);
        requireNewSubscription(name);
        StoredTopic topic = topicStore.get(topicName).orElse(null);
        if (topic == null) {
            LOG.warnf("createSubscription failed: topic not found topic=%s", topicName);
            throw PubSubResourceName.notFound(topicName);
        }
        CloudStorageConfig storageConfig = null;
        if (cloudStorageConfig != null) {
            // In a create even an empty push or BigQuery config counts.
            requireNoOtherDestination(pushEndpoint != null, bigQueryConfig != null);
            storageConfig = CloudStorageExport.withDefaults(cloudStorageConfig);
            requireValidStorageConfig(name, storageConfig, topic, false);
        }
        PushEndpoint.requireValid(pushEndpoint);
        PushOidcToken.requireValid(pushOidcToken, pushEndpoint);
        int deadline = subscriptionAckDeadline(ackDeadlineSeconds, enableExactlyOnceDelivery);
        BigQueryConfig.State exportState = exportConfig == null ? null
                : checkExportConfig(name, exportConfig, pushEndpoint);
        SubscriptionFilter.validate(filter);
        String pushEndpointVersion = PushAttributes.version(pushAttributes);
        StoredSubscription sub = new StoredSubscription(name, topicName, deadline);
        sub.setTopicCreationId(topic.getCreationId());
        sub.setLabels(emptyToNull(labels));
        sub.setRetainAckedMessages(retainAckedMessages);
        sub.setMessageRetentionDuration(
                retention != null ? retention : MessageRetention.subscriptionDefault(expirationPolicy));
        sub.setFilter(blankToNull(filter));
        sub.setPushEndpoint(pushEndpoint);
        setPushOidcToken(sub, pushOidcToken);
        setPushEndpointVersion(sub, pushEndpointVersion);
        sub.setPushWrapper(pushWrapper);
        sub.setBigQueryConfig(exportConfig == null ? null : exportConfig.toStored());
        setCloudStorageConfig(sub, storageConfig);
        sub.setExpirationPolicy(copyOrNull(expirationPolicy));
        sub.setRetryPolicy(emptyObjectMapToNull(retryPolicy));
        setDeadLetterPolicy(sub, deadLetterPolicy);
        sub.setEnableMessageOrdering(enableMessageOrdering);
        sub.setEnableExactlyOnceDelivery(enableExactlyOnceDelivery);
        synchronized (subscriptionLock(name)) {
            requireNewSubscription(name);
            markExportState(sub, exportState);
            subStore.put(name, sub);
            queues.put(name, new ConcurrentLinkedDeque<>());
            delivered.put(name, new ConcurrentHashMap<>());
        }
        return sub;
    }

    private void requireNewSubscription(String name) {
        if (subStore.get(name).isPresent()) {
            LOG.warnf("createSubscription failed: subscription already exists name=%s", name);
            throw PubSubResourceName.alreadyExists(name);
        }
    }

    private StoredSubscription attachedSubscription(String name) {
        return requireAttached(getSubscription(name));
    }

    private static StoredSubscription requireAttached(StoredSubscription subscription) {
        if (subscription.isDetached()) {
            throw GcpException.failedPrecondition("This method is not supported on detached subscriptions.");
        }
        return subscription;
    }

    public StoredSubscription getSubscription(String name) {
        LOG.debugf("getSubscription name=%s", name);
        requireSubscriptionName(name);
        return subStore.get(name)
                .orElseThrow(() -> PubSubResourceName.notFound(name));
    }

    /**
     * The retention the subscription's topic has now. Null when it has none, when the stored value is not
     * a duration, or when the topic is gone.
     */
    String topicMessageRetention(StoredSubscription subscription) {
        return existingTopic(subscription.getTopic(), subscription.getTopicCreationId())
                .map(StoredTopic::getMessageRetentionDuration).filter(MessageRetention::isDuration).orElse(null);
    }

    /** The topic name that Pub/Sub shows for the subscription. */
    public String servedTopic(StoredSubscription subscription) {
        return existingTopic(subscription.getTopic(), subscription.getTopicCreationId()).isPresent()
                ? subscription.getTopic() : DELETED_TOPIC;
    }

    /** The topic name that Pub/Sub shows for the snapshot. */
    String servedTopic(StoredSnapshot snapshot) {
        return existingTopic(snapshot.getTopic(), snapshot.getTopicCreationId()).isPresent()
                ? snapshot.getTopic() : DELETED_TOPIC;
    }

    // A topic created again with the name of a deleted one is another topic.
    private Optional<StoredTopic> existingTopic(String name, String creationId) {
        return topicStore.get(name).filter(topic -> Objects.equals(topic.getCreationId(), creationId));
    }

    private static boolean isOn(StoredTopic topic, String topicName, String topicCreationId) {
        return topic.getName().equals(topicName) && Objects.equals(topic.getCreationId(), topicCreationId);
    }

    public List<StoredSubscription> listSubscriptions(String project) {
        LOG.debugf("listSubscriptions project=%s", project);
        String prefix = "projects/" + project + "/subscriptions/";
        List<StoredSubscription> subs = subStore.scan(k -> k.startsWith(prefix));
        LOG.debugf("listSubscriptions project=%s count=%d", project, subs.size());
        return subs;
    }

    public StoredSubscription updateSubscription(com.google.pubsub.v1.Subscription subProto,
            com.google.protobuf.FieldMask updateMask) {
        LOG.infof("updateSubscription name=%s", subProto.getName());
        requireSubscriptionName(subProto.getName());
        ResourceLabels.requireValid(subProto.getLabelsMap());
        // Pub/Sub checks a retry policy in the request before it looks for the subscription,
        // whether or not the mask names it.
        if (subProto.hasRetryPolicy()) {
            SubscriptionRetryPolicy.requireValid(subProto.getRetryPolicy());
        }
        StoredSubscription updated;
        List<TakenFile> openFiles;
        synchronized (subscriptionLock(subProto.getName())) {
            StoredSubscription stored = getSubscription(subProto.getName()).copy();
            UpdateMaskPaths.SUBSCRIPTION.requirePresent(updateMask.getPathsList());
            UpdateMaskPaths.SUBSCRIPTION.requireMutable(updateMask.getPathsList());
            SubscriptionExpiration.Mask policyMask = SubscriptionExpiration.Mask.of(updateMask.getPathsList());
            int ackDeadline = updateMask.getPathsList().contains("ack_deadline_seconds")
                    ? subscriptionAckDeadline(subProto.getAckDeadlineSeconds(),
                            subProto.getEnableExactlyOnceDelivery())
                    : stored.getAckDeadlineSeconds();
            boolean policyMasked = policyMask.namesPolicy();
            boolean retentionMasked = updateMask.getPathsList().contains("message_retention_duration");
            Map<String, Object> expirationPolicy = SubscriptionExpiration.updated(policyMask,
                    subProto.hasExpirationPolicy() ? subProto.getExpirationPolicy() : null,
                    stored.getExpirationPolicy());
            // Outside the mask the retention may be no valid duration.
            String requestedRetention = null;
            if (retentionMasked && subProto.hasMessageRetentionDuration()) {
                MessageRetention.requireInRange(subProto.getMessageRetentionDuration());
                requestedRetention = Durations.toString(subProto.getMessageRetentionDuration());
            }
            if (policyMasked || retentionMasked) {
                SubscriptionExpiration.requireRetentionWithinTtl(
                        retentionAfterUpdate(stored, retentionMasked, requestedRetention), expirationPolicy);
            }
            String requestedEndpoint = subProto.hasPushConfig() ? subProto.getPushConfig().getPushEndpoint() : null;
            boolean exactlyOnceMasked = updateMask.getPathsList().contains("enable_exactly_once_delivery");
            BigQueryMask bigQueryMask = BigQueryMask.of(updateMask.getPathsList());
            boolean bigQueryMasked = bigQueryMask.applies();
            boolean pushMasked = masked(updateMask.getPathsList(), PushConfigChange.ROOT);
            // The config the update leaves: the masked one, or the one the subscription has.
            BigQueryExportConfig exportConfig = bigQueryMasked
                    ? exportConfigAfter(bigQueryMask, stored,
                            subProto.hasBigqueryConfig() ? exportConfigOf(subProto.getBigqueryConfig()) : null)
                    : null;
            boolean bigQueryAfter = bigQueryMasked ? exportConfig != null : hasBigQuery(stored);
            BigQueryConfig.State exportState = null;
            boolean storageMasked = CloudStorageExport.masked(updateMask.getPathsList());
            CloudStorageConfig storageConfig = CloudStorageExport.updated(updateMask.getPathsList(),
                    CloudStorageExport.fromStored(stored.getCloudStorageConfig()),
                    subProto.hasCloudStorageConfig() ? subProto.getCloudStorageConfig() : null);
            if (exactlyOnceMasked || bigQueryMasked || storageMasked || pushMasked) {
                String endpointAfter = PushConfigChange.endpointAfter(
                        updateMask.getPathsList(), stored, requestedEndpoint);
                requirePullWithExactlyOnce(
                        exactlyOnceMasked
                                ? subProto.getEnableExactlyOnceDelivery() : stored.isEnableExactlyOnceDelivery(),
                        endpointAfter, bigQueryAfter, storageConfig);
                if (storageConfig != null) {
                    requireNoOtherDestination(blankToNull(endpointAfter) != null, bigQueryAfter);
                }
                exportState = checkExportUpdate(stored, exportConfig, bigQueryMasked, bigQueryAfter, endpointAfter);
            }
            boolean deadLetterMasked = masked(updateMask.getPathsList(), SubscriptionDeadLetterPolicy.MASK_PATH);
            SubscriptionDeadLetterPolicy deadLetterPolicy = !deadLetterMasked ? null
                    : SubscriptionDeadLetterPolicy.updated(updateMask.getPathsList(), stored,
                            SubscriptionDeadLetterPolicy.ofRequest(
                                    subProto.hasDeadLetterPolicy()
                                            ? subProto.getDeadLetterPolicy().getDeadLetterTopic() : null,
                                    subProto.getDeadLetterPolicy().getMaxDeliveryAttempts()));
            requireValidDeadLetterPolicy(deadLetterPolicy);
            requireValidStorageConfigAfterUpdate(stored, storageConfig);
            PushConfigChange pushConfigChange = PushConfigChange.of(updateMask.getPathsList(), stored,
                    requestedEndpoint, PushOidcToken.of(subProto.getPushConfig()),
                    subProto.getPushConfig().getAttributesMap(), PushWrapper.fromProto(subProto.getPushConfig()));
            if (pushConfigChange != null) {
                stored.setPushEndpoint(pushConfigChange.endpoint());
                setPushOidcToken(stored, pushConfigChange.token());
                setPushEndpointVersion(stored, pushConfigChange.version());
                stored.setPushWrapper(pushConfigChange.wrapper());
            }
            if (policyMasked) {
                keepDefaultRetention(stored);
                stored.setExpirationPolicy(expirationPolicy);
            }
            if (bigQueryMasked) {
                stored.setBigQueryConfig(exportConfig == null ? null : exportConfig.toStored());
                markExportState(stored, exportState);
            }
            for (String path : updateMask.getPathsList()) {
                switch (path) {
                    case "ack_deadline_seconds" -> stored.setAckDeadlineSeconds(ackDeadline);
                    case "labels" -> stored.setLabels(subProto.getLabelsMap().isEmpty() ? null
                            : new java.util.HashMap<>(subProto.getLabelsMap()));
                    case "retain_acked_messages" -> stored.setRetainAckedMessages(subProto.getRetainAckedMessages());
                    case "message_retention_duration" -> {
                        if (subProto.hasMessageRetentionDuration()) {
                            stored.setMessageRetentionDuration(
                                    Durations.toString(subProto.getMessageRetentionDuration()));
                        }
                    }
                    case "enable_exactly_once_delivery" -> stored.setEnableExactlyOnceDelivery(
                            subProto.getEnableExactlyOnceDelivery());
                }
            }
            if (masked(updateMask.getPathsList(), SubscriptionRetryPolicy.MASK_PATH)) {
                stored.setRetryPolicy(SubscriptionRetryPolicy.updated(updateMask.getPathsList(),
                        stored.getRetryPolicy(), subProto.hasRetryPolicy()
                                ? SubscriptionRetryPolicy.sent(subProto.getRetryPolicy()) : null));
            }
            if (deadLetterMasked) {
                setDeadLetterPolicy(stored, deadLetterPolicy);
            }
            // After the loop, so that the default follows an expiration policy from the same request.
            if (updateMask.getPathsList().contains("message_retention_duration")
                    && !subProto.hasMessageRetentionDuration()) {
                stored.setMessageRetentionDuration(MessageRetention.subscriptionDefault(stored.getExpirationPolicy()));
            }
            openFiles = changeCloudStorageConfig(stored, storageConfig);
            subStore.put(subProto.getName(), stored);
            updated = stored;
        }
        openFiles.forEach(this::writeFile);
        return updated;
    }

    // The retention an update leaves, to check against the TTL. An update that unsets it gives the default,
    // which never passes the TTL, so that case is null.
    private static String retentionAfterUpdate(StoredSubscription stored, boolean masked, String requested) {
        return masked ? requested
                : MessageRetention.ofSubscription(stored.getMessageRetentionDuration(), stored.getExpirationPolicy());
    }

    // A subscription stored before the default was written gets it from the expiration policy it has
    // before that policy changes, so that the change does not move it.
    private static void keepDefaultRetention(StoredSubscription stored) {
        if (stored.getMessageRetentionDuration() == null) {
            stored.setMessageRetentionDuration(MessageRetention.subscriptionDefault(stored.getExpirationPolicy()));
        }
    }

    public StoredSubscription updateSubscription(String name,
            int ackDeadlineSeconds,
            Map<String, String> labels,
            Boolean retainAckedMessages,
            String messageRetentionDuration,
            String filter,
            String pushEndpoint,
            Map<String, Object> bigQueryConfig,
            Map<String, Object> expirationPolicy,
            Map<String, Object> retryPolicy,
            String deadLetterTopic,
            Integer maxDeliveryAttempts,
            Boolean enableExactlyOnceDelivery,
            List<String> updateMaskPaths) {
        return updateSubscription(name, ackDeadlineSeconds, labels, retainAckedMessages,
                messageRetentionDuration, filter, pushEndpoint, null, bigQueryConfig, expirationPolicy,
                retryPolicy, deadLetterTopic, maxDeliveryAttempts,
                enableExactlyOnceDelivery, updateMaskPaths);
    }

    public StoredSubscription updateSubscription(String name,
            int ackDeadlineSeconds,
            Map<String, String> labels,
            Boolean retainAckedMessages,
            String messageRetentionDuration,
            String filter,
            String pushEndpoint,
            PushOidcToken pushOidcToken,
            Map<String, Object> bigQueryConfig,
            Map<String, Object> expirationPolicy,
            Map<String, Object> retryPolicy,
            String deadLetterTopic,
            Integer maxDeliveryAttempts,
            Boolean enableExactlyOnceDelivery,
            List<String> updateMaskPaths) {
        return updateSubscription(name, ackDeadlineSeconds, labels, retainAckedMessages,
                messageRetentionDuration, filter, pushEndpoint, pushOidcToken, null, null, bigQueryConfig,
                expirationPolicy, retryPolicy, deadLetterTopic, maxDeliveryAttempts,
                enableExactlyOnceDelivery, updateMaskPaths);
    }

    public StoredSubscription updateSubscription(String name,
            int ackDeadlineSeconds,
            Map<String, String> labels,
            Boolean retainAckedMessages,
            String messageRetentionDuration,
            String filter,
            String pushEndpoint,
            PushOidcToken pushOidcToken,
            Map<String, String> pushAttributes,
            Map<String, Object> pushWrapper,
            Map<String, Object> bigQueryConfig,
            Map<String, Object> expirationPolicy,
            Map<String, Object> retryPolicy,
            String deadLetterTopic,
            Integer maxDeliveryAttempts,
            Boolean enableExactlyOnceDelivery,
            List<String> updateMaskPaths) {
        return updateSubscription(name, ackDeadlineSeconds, labels, retainAckedMessages,
                messageRetentionDuration, filter, pushEndpoint, pushOidcToken, pushAttributes, pushWrapper,
                bigQueryConfig, null, expirationPolicy, retryPolicy, deadLetterTopic, maxDeliveryAttempts,
                enableExactlyOnceDelivery, updateMaskPaths);
    }

    public StoredSubscription updateSubscription(String name,
            int ackDeadlineSeconds,
            Map<String, String> labels,
            Boolean retainAckedMessages,
            String messageRetentionDuration,
            String filter,
            String pushEndpoint,
            PushOidcToken pushOidcToken,
            Map<String, String> pushAttributes,
            Map<String, Object> pushWrapper,
            Map<String, Object> bigQueryConfig,
            CloudStorageConfig cloudStorageConfig,
            Map<String, Object> expirationPolicy,
            Map<String, Object> retryPolicy,
            String deadLetterTopic,
            Integer maxDeliveryAttempts,
            Boolean enableExactlyOnceDelivery,
            List<String> updateMaskPaths) {
        LOG.infof("updateSubscription name=%s", name);
        requireSubscriptionName(name);
        ResourceLabels.requireValid(labels);
        StoredSubscription updated;
        List<TakenFile> openFiles;
        synchronized (subscriptionLock(name)) {
            StoredSubscription stored = getSubscription(name).copy();
            List<String> protoMaskPaths = protoMaskPaths(updateMaskPaths);
            UpdateMaskPaths.SUBSCRIPTION.requirePresent(protoMaskPaths);
            UpdateMaskPaths.SUBSCRIPTION.requireMutable(protoMaskPaths);
            SubscriptionExpiration.Mask policyMask = SubscriptionExpiration.Mask.of(protoMaskPaths);
            boolean ackDeadlineMasked = masked(updateMaskPaths, "ack_deadline_seconds");
            int ackDeadline = ackDeadlineMasked
                    ? subscriptionAckDeadline(ackDeadlineSeconds, Boolean.TRUE.equals(enableExactlyOnceDelivery))
                    : stored.getAckDeadlineSeconds();
            boolean policyMasked = policyMask.namesPolicy();
            boolean retentionMasked = masked(updateMaskPaths, "message_retention_duration");
            Map<String, Object> newExpirationPolicy = SubscriptionExpiration.updated(policyMask,
                    SubscriptionExpiration.toProto(expirationPolicy), stored.getExpirationPolicy());
            if (retentionMasked) {
                MessageRetention.requireInRange(blankToNull(messageRetentionDuration));
            }
            if (policyMasked || retentionMasked) {
                SubscriptionExpiration.requireRetentionWithinTtl(retentionAfterUpdate(stored, retentionMasked,
                        blankToNull(messageRetentionDuration)), newExpirationPolicy);
            }
            boolean exactlyOnceMasked = masked(updateMaskPaths, "enable_exactly_once_delivery");
            BigQueryMask bigQueryMask = BigQueryMask.of(updateMaskPaths);
            boolean bigQueryMasked = bigQueryMask.applies();
            boolean pushMasked = masked(updateMaskPaths, PushConfigChange.ROOT);
            // The config the update leaves: the masked one, or the one the subscription has.
            BigQueryExportConfig exportConfig = bigQueryMasked
                    ? exportConfigAfter(bigQueryMask, stored, exportConfigOf(bigQueryConfig))
                    : null;
            boolean bigQueryAfter = bigQueryMasked ? exportConfig != null : hasBigQuery(stored);
            BigQueryConfig.State exportState = null;
            boolean storageMasked = CloudStorageExport.masked(protoMaskPaths);
            CloudStorageConfig storageConfig = CloudStorageExport.updated(protoMaskPaths,
                    CloudStorageExport.fromStored(stored.getCloudStorageConfig()), cloudStorageConfig);
            if (exactlyOnceMasked || bigQueryMasked || storageMasked || pushMasked) {
                String endpointAfter = PushConfigChange.endpointAfter(updateMaskPaths, stored, pushEndpoint);
                requirePullWithExactlyOnce(
                        exactlyOnceMasked
                                ? Boolean.TRUE.equals(enableExactlyOnceDelivery)
                                : stored.isEnableExactlyOnceDelivery(),
                        endpointAfter, bigQueryAfter, storageConfig);
                if (storageConfig != null) {
                    requireNoOtherDestination(blankToNull(endpointAfter) != null, bigQueryAfter);
                }
                exportState = checkExportUpdate(stored, exportConfig, bigQueryMasked, bigQueryAfter, endpointAfter);
            }
            boolean deadLetterMasked = masked(updateMaskPaths, SubscriptionDeadLetterPolicy.MASK_PATH);
            SubscriptionDeadLetterPolicy deadLetterPolicy = !deadLetterMasked ? null
                    : SubscriptionDeadLetterPolicy.updated(protoMaskPaths, stored,
                            SubscriptionDeadLetterPolicy.ofRequest(deadLetterTopic,
                                    maxDeliveryAttempts == null ? 0 : maxDeliveryAttempts));
            requireValidDeadLetterPolicy(deadLetterPolicy);
            requireValidStorageConfigAfterUpdate(stored, storageConfig);
            PushConfigChange pushConfigChange = PushConfigChange.of(updateMaskPaths, stored,
                    "".equals(pushEndpoint) ? null : pushEndpoint, pushOidcToken, pushAttributes, pushWrapper);

            stored.setAckDeadlineSeconds(ackDeadline);
            if (masked(updateMaskPaths, "labels")) {
                stored.setLabels(emptyToNull(labels));
            }
            if (masked(updateMaskPaths, "retain_acked_messages")) {
                stored.setRetainAckedMessages(Boolean.TRUE.equals(retainAckedMessages));
            }
            if (pushConfigChange != null) {
                stored.setPushEndpoint(pushConfigChange.endpoint());
                setPushOidcToken(stored, pushConfigChange.token());
                setPushEndpointVersion(stored, pushConfigChange.version());
                stored.setPushWrapper(pushConfigChange.wrapper());
            }
            if (bigQueryMasked) {
                stored.setBigQueryConfig(exportConfig == null ? null : exportConfig.toStored());
                markExportState(stored, exportState);
            }
            if (policyMasked) {
                keepDefaultRetention(stored);
                stored.setExpirationPolicy(newExpirationPolicy);
            }
            // After the expiration policy, so that the default follows a policy from the same request.
            if (retentionMasked) {
                String retention = blankToNull(messageRetentionDuration);
                stored.setMessageRetentionDuration(retention != null
                        ? retention : MessageRetention.subscriptionDefault(stored.getExpirationPolicy()));
            }
            if (masked(updateMaskPaths, SubscriptionRetryPolicy.MASK_PATH)) {
                stored.setRetryPolicy(SubscriptionRetryPolicy.updated(protoMaskPaths, stored.getRetryPolicy(),
                        retryPolicy));
            }
            if (deadLetterMasked) {
                setDeadLetterPolicy(stored, deadLetterPolicy);
            }
            if (exactlyOnceMasked) {
                stored.setEnableExactlyOnceDelivery(Boolean.TRUE.equals(enableExactlyOnceDelivery));
            }
            openFiles = changeCloudStorageConfig(stored, storageConfig);

            subStore.put(name, stored);
            updated = stored;
        }
        openFiles.forEach(this::writeFile);
        return updated;
    }

    public void modifyPushConfig(String subName, PushConfig pushConfig) {
        modifyPushConfig(subName, pushConfig == null ? null : pushConfig.getPushEndpoint(),
                pushConfig == null ? null : PushOidcToken.of(pushConfig),
                pushConfig == null ? null : pushConfig.getAttributesMap(),
                pushConfig == null ? null : PushWrapper.fromProto(pushConfig));
    }

    public void modifyPushConfig(String subName, String pushEndpoint, PushOidcToken token) {
        modifyPushConfig(subName, pushEndpoint, token, null, null);
    }

    public void modifyPushConfig(String subName, String pushEndpoint, PushOidcToken token,
            Map<String, String> attributes, Map<String, Object> wrapper) {
        LOG.infof("modifyPushConfig subscription=%s", subName);
        synchronized (subscriptionLock(subName)) {
            StoredSubscription stored = getSubscription(subName).copy();
            requirePullWithExactlyOnce(stored.isEnableExactlyOnceDelivery(), pushEndpoint, false, null);
            if (hasBigQuery(stored)) {
                requireNoPushWithBigQuery(pushEndpoint);
            }
            if (stored.getCloudStorageConfig() != null) {
                requireNoOtherDestination(blankToNull(pushEndpoint) != null, false);
                requireValidStorageConfigAfterUpdate(stored,
                        CloudStorageExport.fromStored(stored.getCloudStorageConfig()));
            }
            String version = PushAttributes.version(attributes);
            PushEndpoint.requireValid(pushEndpoint);
            PushWrapper.requireEndpoint(wrapper, pushEndpoint, stored);
            PushOidcToken.requireValid(token, pushEndpoint);
            stored.setPushEndpoint(pushEndpoint);
            setPushOidcToken(stored, token);
            setPushEndpointVersion(stored, version);
            stored.setPushWrapper(wrapper);
            subStore.put(subName, stored);
        }
    }

    /** The {@code oidc_token} of a push config: GCP signs a token for the account and sends it as a bearer. */
    public record PushOidcToken(String serviceAccountEmail, String audience) {
        static PushOidcToken of(PushConfig pushConfig) {
            return of(pushConfig.getOidcToken().getServiceAccountEmail(), pushConfig.getOidcToken().getAudience());
        }

        /** Null when both values are empty, which is no token in Pub/Sub. */
        static PushOidcToken of(String serviceAccountEmail, String audience) {
            boolean empty = (serviceAccountEmail == null || serviceAccountEmail.isEmpty())
                    && (audience == null || audience.isEmpty());
            return empty ? null : new PushOidcToken(serviceAccountEmail, audience);
        }

        /** Checks a token next to the endpoint of its push config. Any account passes, known to IAM or not. */
        static void requireValid(PushOidcToken token, String endpoint) {
            if (token == null) {
                return;
            }
            if (endpoint == null || endpoint.isEmpty()) {
                throw GcpException.invalidArgument(
                        "You have passed an invalid argument to the service (argument=PushConfig::push_endpoint).");
            }
            if (token.serviceAccountEmail() == null || token.serviceAccountEmail().isEmpty()) {
                throw GcpException.invalidArgument("Request contains an invalid argument.");
            }
            if (token.serviceAccountEmail().isBlank()) {
                throw GcpException.invalidArgument("You have passed an invalid argument to the service"
                        + " (argument=PushConfig::oidc_token::service_account_email).");
            }
        }
    }

    // Pub/Sub delivers exactly once to pull subscribers only, and names the push config first.
    private static void requirePullWithExactlyOnce(boolean exactlyOnce, String pushEndpoint, boolean bigQuery,
            CloudStorageConfig cloudStorage) {
        if (!exactlyOnce) {
            return;
        }
        if (pushEndpoint != null && !pushEndpoint.isEmpty()) {
            throw GcpException.invalidArgument(
                    "A subscription cannot have push config set with exactly once delivery configured.");
        }
        if (bigQuery) {
            throw GcpException.invalidArgument(
                    "A subscription cannot have bigquery config set with exactly once delivery configured.");
        }
        // Without a bucket the config is refused later, for that.
        if (cloudStorage != null && !cloudStorage.getBucket().isEmpty()) {
            throw GcpException.invalidArgument(
                    "A subscription cannot have cloud storage config set with exactly once delivery configured.");
        }
    }

    // A Cloud Storage subscription gives its messages to files only.
    private static void requireNoFiles(StoredSubscription sub) {
        if (sub.getCloudStorageConfig() != null) {
            throw GcpException.failedPrecondition("This method is not supported for this subscription type.");
        }
    }

    // A subscription that exports to Cloud Storage has no other destination.
    private static void requireNoOtherDestination(boolean push, boolean bigQuery) {
        if (push || bigQuery) {
            throw GcpException.invalidArgument("Cannot create a subscription with multiple configurations. Only at"
                    + " most one of " + (push ? "PushConfig, " : "") + (bigQuery ? "BigQueryConfig, " : "")
                    + "CloudStorageConfig can be specified.");
        }
    }

    // Pub/Sub repeats these checks on every update, also when the mask does not name the config.
    private void requireValidStorageConfigAfterUpdate(StoredSubscription stored, CloudStorageConfig config) {
        if (config == null) {
            return;
        }
        Map<String, Object> before = stored.getCloudStorageConfig();
        StoredTopic topic = topicStore.get(stored.getTopic())
                .filter(found -> isOn(found, stored.getTopic(), stored.getTopicCreationId())).orElse(null);
        requireValidStorageConfig(stored.getName(), config, topic,
                before != null && config.getBucket().equals(before.get("bucket")));
    }

    private void requireValidStorageConfig(String subscriptionName, CloudStorageConfig config, StoredTopic topic,
            boolean sameBucket) {
        CloudStorageExport.requireAccountAndBucket(config);
        boolean bucketExists = cloudStorageWriter.get().hasBucket(config.getBucket());
        if (!bucketExists && !sameBucket) {
            throw CloudStorageExport.bucketClosedToCaller(config.getBucket());
        }
        CloudStorageExport.requireValidFiles(config);
        if (!bucketExists) {
            throw CloudStorageExport.bucketClosedToPubSub(config.getBucket(),
                    GcpResourceNames.parseProject(subscriptionName));
        }
        if (config.getAvroConfig().getUseTopicSchema() && topic != null && topic.getSchemaSettings() != null) {
            schemaService.requireUsableInFiles(topic.getSchemaSettings(), config.getAvroConfig().getWriteMetadata());
        }
    }

    // Returns the files that were open under the config from before, for the caller to write without the lock.
    private List<TakenFile> changeCloudStorageConfig(StoredSubscription stored, CloudStorageConfig config) {
        Map<String, Object> before = stored.getCloudStorageConfig();
        setCloudStorageConfig(stored, config);
        return before == null || before.equals(stored.getCloudStorageConfig())
                ? List.of() : takeOpenFiles(stored.getName());
    }

    private static void setCloudStorageConfig(StoredSubscription subscription, CloudStorageConfig config) {
        subscription.setCloudStorageConfig(config == null ? null : CloudStorageExport.toStored(config));
        if (config != null) {
            subscription.setAckDeadlineSeconds(CloudStorageExport.ackDeadlineSeconds(config));
        }
    }

    /** The state of the config of a Cloud Storage subscription. */
    CloudStorageConfig.State cloudStorageState(StoredSubscription sub) {
        StoredSubscription failed = missingBuckets.get(sub.getName());
        boolean missing = failed != null && Objects.equals(failed.getCreationId(), sub.getCreationId())
                && failed.getCloudStorageConfig().get("bucket").equals(sub.getCloudStorageConfig().get("bucket"));
        CloudStorageConfig.State state = cloudStorageWriter.get().state();
        return missing && state == CloudStorageConfig.State.ACTIVE ? CloudStorageConfig.State.NOT_FOUND : state;
    }

    // A subscription delivers to a push endpoint or to BigQuery, not both.
    private static void requireNoPushWithBigQuery(String pushEndpoint) {
        if (pushEndpoint != null && !pushEndpoint.isEmpty()) {
            throw GcpException.invalidArgument(
                    "A subscription cannot have push config set with bigquery config configured.");
        }
    }

    // The config of a request or of a stored subscription, without anything that is not a field of it. An empty
    // one is no config.
    private static BigQueryExportConfig exportConfigOf(Map<String, Object> values) {
        return values == null ? null : nonEmpty(BigQueryExportConfig.fromRest(values));
    }

    private static BigQueryExportConfig exportConfigOf(BigQueryConfig values) {
        return nonEmpty(BigQueryExportConfig.fromProto(values));
    }

    private static BigQueryExportConfig nonEmpty(BigQueryExportConfig config) {
        return config.toStored().isEmpty() ? null : config;
    }

    // In the order Pub/Sub checks a create, after the topic: the config itself, the push config next to it, then
    // the table. The state it returns is that of the config as it starts.
    private BigQueryConfig.State checkExportConfig(String subscription, BigQueryExportConfig config,
            String pushEndpoint) {
        config.requireValid();
        requireNoPushWithBigQuery(pushEndpoint);
        return bigQueryWriter.get().validate(subscription, config);
    }

    // What an update that names the BigQuery config or the push config checks of the config it leaves. Only a
    // masked config is looked up again: a push change on a BigQuery subscription never reaches for its table.
    private BigQueryConfig.State checkExportUpdate(StoredSubscription stored, BigQueryExportConfig leaves,
            boolean bigQueryMasked, boolean bigQueryAfter, String endpointAfter) {
        if (!bigQueryAfter) {
            return null;
        }
        if (bigQueryMasked) {
            return checkExportConfig(stored.getName(), leaves, endpointAfter);
        }
        requireNoPushWithBigQuery(endpointAfter);
        return null;
    }

    // Any stored map counts, also one of an older version whose keys are not the ones read now.
    private static boolean hasBigQuery(StoredSubscription stored) {
        return stored.getBigQueryConfig() != null && !stored.getBigQueryConfig().isEmpty();
    }

    // The config an update leaves when its mask names the config: a root mask replaces it with the one sent, and
    // child masks take only the fields they name from the one sent, on top of the stored one. That is checked as
    // a whole, so a merged config without a valid table is refused.
    private static BigQueryExportConfig exportConfigAfter(BigQueryMask mask, StoredSubscription stored,
            BigQueryExportConfig sent) {
        if (mask.replace()) {
            return sent;
        }
        BigQueryExportConfig base = exportConfigOf(stored.getBigQueryConfig());
        return (base == null ? BigQueryExportConfig.EMPTY : base).with(mask.fields(),
                sent == null ? BigQueryExportConfig.EMPTY : sent);
    }

    /**
     * What an update mask says of the BigQuery config: the root replaces it, children name the writable fields to
     * change, and {@code state}, which is output only, names nothing.
     */
    private record BigQueryMask(boolean replace, Set<String> fields) {
        private static final String ROOT = "bigquery_config";

        static BigQueryMask of(List<String> paths) {
            Set<String> fields = new LinkedHashSet<>();
            for (String path : paths) {
                String mask = jsonMaskToProtoMask(path);
                if (mask.equals(ROOT)) {
                    return new BigQueryMask(true, Set.of());
                }
                String child = mask.startsWith(ROOT + ".") ? mask.substring(ROOT.length() + 1) : "";
                if (BigQueryExportConfig.WRITABLE_FIELDS.contains(child)) {
                    fields.add(child);
                }
            }
            return new BigQueryMask(false, fields);
        }

        boolean applies() {
            return replace || !fields.isEmpty();
        }
    }

    private void markExportState(StoredSubscription stored, BigQueryConfig.State state) {
        if (state == null) {
            exportStates.remove(stored.getName());
        } else {
            exportStates.put(stored.getName(), new ExportState(stored.getCreationId(), state));
        }
    }

    /** The state of a BigQuery subscription's config: ACTIVE, or PERMISSION_DENIED while there is no BigQuery. */
    public BigQueryConfig.State bigQueryState(StoredSubscription subscription) {
        ExportState known = exportStates.get(subscription.getName());
        return known != null && known.creationId().equals(subscription.getCreationId())
                ? known.state() : BigQueryConfig.State.ACTIVE;
    }

    private record ExportState(String creationId, BigQueryConfig.State state) {}

    /**
     * The push endpoint, OIDC token, endpoint version and wrapper an update leaves: a child mask changes only that
     * field, an unmappable path is INVALID_ARGUMENT
     * (https://github.com/protocolbuffers/protobuf/blob/main/src/google/protobuf/field_mask.proto).
     */
    private record PushConfigChange(String endpoint, PushOidcToken token, String version,
            Map<String, Object> wrapper) {
        private static final String ROOT = "push_config";
        private static final String ENDPOINT = ROOT + ".push_endpoint";
        private static final String TOKEN = ROOT + ".oidc_token";
        private static final String TOKEN_EMAIL = TOKEN + ".service_account_email";
        private static final String TOKEN_AUDIENCE = TOKEN + ".audience";

        /** The endpoint an update leaves, for a check that Pub/Sub runs before those of {@link #of}. */
        static String endpointAfter(List<String> updateMaskPaths, StoredSubscription stored,
                String endpoint) {
            boolean named = updateMaskPaths.stream()
                    .map(PubSubService::jsonMaskToProtoMask)
                    .anyMatch(path -> path.equals(ROOT) || path.equals(ENDPOINT));
            return named ? endpoint : stored.getPushEndpoint();
        }

        /** Null when the mask leaves the push config alone. */
        static PushConfigChange of(List<String> updateMaskPaths, StoredSubscription stored,
                String endpoint, PushOidcToken token, Map<String, String> attributes, Map<String, Object> wrapper) {
            List<String> paths = updateMaskPaths.stream()
                    .map(PubSubService::jsonMaskToProtoMask)
                    .filter(path -> path.equals(ROOT) || path.startsWith(ROOT + "."))
                    .toList();
            if (paths.isEmpty()) {
                return null;
            }
            for (String path : paths) {
                if (!Set.of(ROOT, ENDPOINT, TOKEN, TOKEN_EMAIL, TOKEN_AUDIENCE, PushAttributes.MASK_PATH,
                        PushWrapper.PUBSUB_WRAPPER_PATH, PushWrapper.NO_WRAPPER_PATH,
                        PushWrapper.WRITE_METADATA_PATH).contains(path)) {
                    throw GcpException.invalidArgument("Unsupported update mask path: " + path);
                }
            }
            if (paths.contains(ROOT)) {
                String version = PushAttributes.version(attributes);
                PushEndpoint.requireValid(endpoint);
                PushWrapper.requireEndpoint(wrapper, endpoint, stored);
                PushOidcToken.requireValid(token, endpoint);
                return new PushConfigChange(endpoint, token, version, wrapper);
            }
            String version = paths.contains(PushAttributes.MASK_PATH)
                    ? PushAttributes.version(attributes) : stored.getPushEndpointVersion();
            if (paths.contains(ENDPOINT)) {
                PushEndpoint.requireValid(endpoint);
            }
            String newEndpoint = paths.contains(ENDPOINT) ? endpoint : stored.getPushEndpoint();
            Map<String, Object> newWrapper = PushWrapper.updated(paths, stored.getPushWrapper(), wrapper);
            PushWrapper.requireEndpoint(newWrapper, newEndpoint, stored);
            String email = stored.getPushOidcServiceAccountEmail();
            String audience = stored.getPushOidcAudience();
            if (paths.contains(TOKEN)) {
                email = token == null ? null : token.serviceAccountEmail();
                audience = token == null ? null : token.audience();
            }
            if (paths.contains(TOKEN_EMAIL)) {
                email = token == null ? null : token.serviceAccountEmail();
            }
            if (paths.contains(TOKEN_AUDIENCE)) {
                audience = token == null ? null : token.audience();
            }
            PushOidcToken newToken = PushOidcToken.of(email, audience);
            boolean namesToken = paths.stream().anyMatch(path -> path.equals(TOKEN) || path.startsWith(TOKEN + "."));
            // An older version could store a token without an endpoint. An update that leaves both alone passes.
            if (namesToken || stored.hasPushEndpoint()) {
                PushOidcToken.requireValid(newToken, newEndpoint);
            }
            return new PushConfigChange(newEndpoint, newToken, version, newWrapper);
        }
    }

    // Pub/Sub keeps the endpoint version of a push subscription only.
    private static void setPushEndpointVersion(StoredSubscription sub, String version) {
        sub.setPushEndpointVersion(sub.hasPushEndpoint() ? version : null);
    }

    private void setPushOidcToken(StoredSubscription sub, PushOidcToken token) {
        if (token != null && iamCredentialsService == null) {
            throw new IllegalStateException("push oidcToken needs an IamCredentialsService to sign with");
        }
        sub.setPushOidcServiceAccountEmail(token == null ? null : blankToNull(token.serviceAccountEmail()));
        sub.setPushOidcAudience(token == null ? null : blankToNull(token.audience()));
    }

    public void deleteSubscription(String name) {
        LOG.infof("deleteSubscription name=%s", name);
        requireSubscriptionName(name);
        List<TakenFile> openFiles;
        synchronized (subscriptionLock(name)) {
            if (subStore.get(name).isEmpty()) {
                LOG.warnf("deleteSubscription failed: subscription not found name=%s", name);
                throw PubSubResourceName.notFound(name);
            }
            openFiles = takeOpenFiles(name);
            iamService.deleteResourceAndPolicy(name, () -> subStore.delete(name));
            dropRuntimeState(name);
        }
        endStreams(name);
        openFiles.forEach(this::writeFile);
    }

    public void detachSubscription(String name) {
        LOG.infof("detachSubscription name=%s", name);
        requireSubscriptionName(name);
        List<TakenFile> openFiles;
        synchronized (subscriptionLock(name)) {
            StoredSubscription sub = attachedSubscription(name).copy();
            if (existingTopic(sub.getTopic(), sub.getTopicCreationId()).isEmpty()) {
                throw PubSubResourceName.notFound(sub.getTopic());
            }
            openFiles = takeOpenFiles(name);
            sub.setDetached(true);
            subStore.put(name, sub);
            dropRuntimeState(name);
        }
        endStreams(name);
        openFiles.forEach(this::writeFile);
    }

    private void dropRuntimeState(String name) {
        queues.remove(name);
        delivered.remove(name);
        pendingPush.remove(name);
        exportStates.remove(name);
        missingBuckets.remove(name);
    }

    // A stream that is woken looks its subscription up again, and ends with the error it gets.
    private void endStreams(String name) {
        if (listeners.containsKey(name)) {
            wakeStreams(name);
        }
    }

    public List<String> listTopicSubscriptions(String topicName) {
        LOG.debugf("listTopicSubscriptions topic=%s", topicName);
        StoredTopic topic = getTopic(topicName);
        return subStore.scan(k -> true).stream()
                .filter(sub -> isOn(topic, sub.getTopic(), sub.getTopicCreationId()) && !sub.isDetached())
                .map(StoredSubscription::getName)
                .toList();
    }

    // ── Publish ────────────────────────────────────────────────────────────────

    /** Publish for a client. The messages that the emulator publishes itself are not checked. */
    public List<String> publishRequest(String topicName, List<PubsubMessage> messages) {
        // Pub/Sub reports a missing topic before a bad request.
        getTopic(topicName);
        PublishRequestCheck.check(messages);
        return publish(topicName, messages);
    }

    public List<String> publish(String topicName, List<PubsubMessage> messages) {
        LOG.infof("publish topic=%s count=%d", topicName, messages.size());
        StoredTopic topic = topicStore.get(topicName).orElse(null);
        if (topic == null) {
            LOG.warnf("publish failed: topic not found topic=%s", topicName);
            throw PubSubResourceName.notFound(topicName);
        }
        StoredSchemaSettings schemaSettings = topic.getSchemaSettings();
        List<PubsubMessage> checked = schemaSettings == null ? messages
                : checkedAgainstSchema(schemaSettings, messages);
        StreamHold hold = streamDeliveryDelay.isZero() ? null : new StreamHold();
        try {
            return publish(topic, checked, hold);
        } finally {
            if (hold != null) {
                hold.due = clock.instant().plus(streamDeliveryDelay);
            }
        }
    }

    private List<String> publish(StoredTopic topic, List<PubsubMessage> messages, StreamHold hold) {
        String topicName = topic.getName();
        List<String> messageIds = new ArrayList<>();
        Instant publishedAt = clock.instant();
        String now = publishedAt.toString();

        for (PubsubMessage msg : messages) {
            String messageId = String.valueOf(messageIdCounter.incrementAndGet());
            messageIds.add(messageId);

            StoredMessage stored = new StoredMessage();
            stored.setMessageId(messageId);
            stored.setData(msg.getData().toByteArray());
            stored.setPublishTime(now);
            stored.setOrderingKey(msg.getOrderingKey().isEmpty() ? null : msg.getOrderingKey());
            if (!msg.getAttributesMap().isEmpty()) {
                stored.setAttributes(msg.getAttributesMap());
            }

            Map<String, String> attributes = stored.getAttributes() == null
                    ? Map.of() : stored.getAttributes();

            int fanOut = 0;
            List<String> queued = new ArrayList<>();
            synchronized (topicLock(topicName)) {
                appendToBacklogs(topic, stored, publishedAt);
                for (String entry : subStore.keys()) {
                    StoredSubscription sub = subStore.get(entry).orElse(null);
                    if (sub != null && !sub.isDetached() && isOn(topic, sub.getTopic(), sub.getTopicCreationId())
                            && matchesFilter(sub, attributes)) {
                        if (sub.hasPushEndpoint()) {
                            submitPush(sub, stored);
                        } else {
                            queues.computeIfAbsent(entry, k -> new ConcurrentLinkedDeque<>())
                                    .add(new QueuedMessage(stored, 0, hold));
                            queued.add(entry);
                        }
                        fanOut++;
                    }
                }
            }
            queued.forEach(this::notifyListeners);
            LOG.debugf("publish messageId=%s topic=%s fanOut=%d", messageId, topicName, fanOut);
            if (eventarcServiceInstance != null && eventarcServiceInstance.isResolvable()) {
                try {
                    eventarcServiceInstance.get().onPubSubPublish(topicName, stored);
                } catch (Exception e) {
                    LOG.warnf(e, "Eventarc publish dispatch failed for topic=%s messageId=%s", topicName, messageId);
                }
            }
        }
        return messageIds;
    }

    /** Refuses the messages if one does not fit the schema, and returns them with the attributes of the schema. */
    private List<PubsubMessage> checkedAgainstSchema(StoredSchemaSettings settings, List<PubsubMessage> messages) {
        List<String> revisionIds = schemaService.revisionsFor(
                settings, messages.stream().map(message -> message.getData().toByteArray()).toList());
        List<PubsubMessage> checked = new ArrayList<>();
        for (int i = 0; i < messages.size(); i++) {
            PubsubMessage message = messages.get(i);
            PubsubMessage.Builder named = message.toBuilder()
                    .putAttributes(PubSubSchemaService.ENCODING_ATTRIBUTE, settings.getEncoding())
                    .putAttributes(PubSubSchemaService.REVISION_ATTRIBUTE, revisionIds.get(i));
            // Pub/Sub keeps a schema name the publisher sent and replaces the other two.
            if (!message.containsAttributes(PubSubSchemaService.NAME_ATTRIBUTE)) {
                named.putAttributes(PubSubSchemaService.NAME_ATTRIBUTE, settings.getSchema());
            }
            checked.add(named.build());
        }
        return checked;
    }

    // HTTP/1.1 like GCP's push: the JDK default offers an h2c upgrade, and servers such as uvicorn drop that body.
    // No connect timeout: each request's timeout, the ack deadline, covers connecting too.
    private static HttpClient newPushHttpClient() {
        return HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    /**
     * Validates an explicit subscription {@code ackDeadlineSeconds} against Pub/Sub's allowed range
     * (10 to 600 seconds) before narrowing it to {@code int}.
     */
    public static int validateSubscriptionAckDeadlineSeconds(long ackDeadlineSeconds) {
        if (ackDeadlineSeconds < MIN_ACK_DEADLINE_SECONDS || ackDeadlineSeconds > MAX_ACK_DEADLINE_SECONDS) {
            throw GcpException.invalidArgument("Invalid ack deadline given (ack_deadline=" + ackDeadlineSeconds
                    + "). The ack deadline must be between " + MIN_ACK_DEADLINE_SECONDS
                    + " and " + MAX_ACK_DEADLINE_SECONDS + " seconds.");
        }
        return (int) ackDeadlineSeconds;
    }

    // The default follows the exactly-once flag of the request, also when an update mask does not name the flag.
    private static int subscriptionAckDeadline(int requested, boolean exactlyOnceRequested) {
        if (requested == 0) {
            return exactlyOnceRequested ? EXACTLY_ONCE_ACK_DEADLINE_SECONDS : MIN_ACK_DEADLINE_SECONDS;
        }
        return validateSubscriptionAckDeadlineSeconds(requested);
    }

    // ackDeadlineSeconds, 10 to 600 seconds, "is also used to set the request timeout for the call to the push
    // endpoint": https://cloud.google.com/pubsub/docs/reference/rest/v1/projects.subscriptions#Subscription
    Duration pushRequestTimeout(StoredSubscription subscription) {
        if (pushRequestTimeoutOverride != null) {
            return pushRequestTimeoutOverride;
        }
        return Duration.ofSeconds(Math.clamp(subscription.getAckDeadlineSeconds(),
                MIN_ACK_DEADLINE_SECONDS, MAX_ACK_DEADLINE_SECONDS));
    }

    private void deliverPushMessage(StoredSubscription subscription, StoredMessage message, int attempt) {
        try {
            HttpRequest.Builder requestBuilder = HttpRequest.newBuilder()
                    .uri(ReachableUri.of(
                            PushEndpoint.requestUri(subscription.getPushEndpoint()), InetAddress::getByName))
                    .timeout(pushRequestTimeout(subscription));
            if (PushWrapper.isUnwrapped(subscription.getPushWrapper())) {
                addUnwrappedMessage(requestBuilder, subscription, message);
            } else {
                requestBuilder.header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(pushEnvelope(subscription, message, attempt)));
            }
            if (subscription.getPushOidcServiceAccountEmail() != null) {
                String audience = subscription.getPushOidcAudience() != null
                        ? subscription.getPushOidcAudience() : subscription.getPushEndpoint().strip();
                requestBuilder.setHeader("Authorization", "Bearer "
                        + iamCredentialsService.mintIdToken(subscription.getPushOidcServiceAccountEmail(), audience));
            }
            HttpRequest request = requestBuilder.build();

            // Only the status counts, and the request timeout stops at the headers, so a stalled body is not awaited.
            HttpResponse<InputStream> response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
            response.body().close();

            if (Set.of(102, 200, 201, 202, 204).contains(response.statusCode())) {
                pushSettled(subscription.getName(), message);
                LOG.debugf("Push delivery succeeded subscription=%s messageId=%s status=%d",
                        subscription.getName(), message.getMessageId(), response.statusCode());
            } else {
                LOG.warnf("Push delivery failed subscription=%s messageId=%s status=%d attempt=%d",
                        subscription.getName(), message.getMessageId(), response.statusCode(), attempt);
                retryOrDeadLetterPush(subscription, message, attempt);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.debugf("Push delivery interrupted subscription=%s messageId=%s",
                    subscription.getName(), message.getMessageId());
        } catch (Exception e) {
            LOG.warnf(e, "Push delivery failed subscription=%s messageId=%s attempt=%d",
                    subscription.getName(), message.getMessageId(), attempt);
            retryOrDeadLetterPush(subscription, message, attempt);
        }
    }

    private static String pushEnvelope(StoredSubscription subscription, StoredMessage message, int attempt) {
        Map<String, Object> messageBody = new LinkedHashMap<>();
        messageBody.put("data", Base64.getEncoder().encodeToString(message.getData()));
        messageBody.put("attributes",
                message.getAttributes() == null ? Map.of() : message.getAttributes());
        messageBody.put("messageId", message.getMessageId());
        messageBody.put("message_id", message.getMessageId());
        messageBody.put("publishTime", message.getPublishTime());
        messageBody.put("publish_time", message.getPublishTime());
        if (message.getOrderingKey() != null) {
            messageBody.put("orderingKey", message.getOrderingKey());
        }

        Map<String, Object> envelope = new LinkedHashMap<>();
        // Sent only with a dead-letter policy, like pull's delivery_attempt:
        // https://cloud.google.com/pubsub/docs/dead-letter-topics#track-delivery-attempts
        if (subscription.getDeadLetterTopic() != null) {
            envelope.put("deliveryAttempt", attempt);
        }
        envelope.put("message", messageBody);
        envelope.put("subscription", subscription.getName());
        return OBJECT_MAPPER.writeValueAsString(envelope);
    }

    // The data is the body, and only a Content-Type attribute gives it a media type:
    // https://cloud.google.com/pubsub/docs/payload-unwrapping
    private static void addUnwrappedMessage(HttpRequest.Builder request, StoredSubscription subscription,
            StoredMessage message) {
        request.POST(HttpRequest.BodyPublishers.ofByteArray(message.getData()));
        if (!PushWrapper.writesMetadata(subscription.getPushWrapper())) {
            return;
        }
        if (message.getAttributes() != null) {
            message.getAttributes().forEach((name, value) -> setPushHeader(request, name, value));
        }
        PushWrapper.metadataHeaders(subscription, message)
                .forEach((name, value) -> setPushHeader(request, name, value));
    }

    private static void setPushHeader(HttpRequest.Builder request, String name, String value) {
        try {
            request.setHeader(name, value);
        } catch (IllegalArgumentException e) {
            LOG.debugf(e, "Push request without %s, which cannot be an HTTP header", name);
        }
    }

    private void submitPush(StoredSubscription subscription, StoredMessage message) {
        pendingPush.computeIfAbsent(subscription.getName(), key -> new ConcurrentHashMap<>())
                .merge(message, 1, Integer::sum);
        pushDeliveryExecutor.submit(() -> deliverPushMessage(subscription, message, 1));
    }

    /** How many push deliveries of a message are still unacknowledged, for tests. */
    int pendingPushDeliveries(String subscriptionName, String messageId) {
        ConcurrentHashMap<StoredMessage, Integer> pending = pendingPush.get(subscriptionName);
        return pending == null ? 0 : pending.entrySet().stream()
                .filter(entry -> entry.getKey().getMessageId().equals(messageId))
                .mapToInt(Map.Entry::getValue).sum();
    }

    /** One delivery of {@code message} ended (acknowledged or abandoned); it stays pending while others run. */
    private void pushSettled(String subscriptionName, StoredMessage message) {
        ConcurrentHashMap<StoredMessage, Integer> pending = pendingPush.get(subscriptionName);
        if (pending != null) {
            pending.computeIfPresent(message, (key, count) -> count > 1 ? count - 1 : null);
        }
    }

    // The subscription as it is now, or empty once it was deleted, replaced, detached or stopped being push.
    private Optional<StoredSubscription> livePushSubscription(StoredSubscription original) {
        return subStore.get(original.getName())
                .filter(current -> Objects.equals(current.getCreationId(), original.getCreationId())
                        && !current.isDetached()
                        && current.hasPushEndpoint());
    }

    private void retryOrDeadLetterPush(StoredSubscription started, StoredMessage message, int attempt) {
        Optional<StoredSubscription> live = livePushSubscription(started);
        if (live.isEmpty()) {
            pushSettled(started.getName(), message);
            return;
        }
        StoredSubscription subscription = live.get();
        if (attempt >= deadLetterThreshold(subscription) && forwardPushToDeadLetterTopic(subscription, message, attempt)) {
            pushSettled(subscription.getName(), message);
            return;
        }
        schedulePushRetry(subscription, message, attempt);
    }

    // False when the dead-letter topic vanished after the threshold check, so the push is retried instead of lost.
    private boolean forwardPushToDeadLetterTopic(StoredSubscription subscription, StoredMessage message,
            int attempt) {
        try {
            publish(subscription.getDeadLetterTopic(),
                    List.of(deadLetterMessage(subscription, new Lease(message, attempt, clock.instant()))));
            return true;
        } catch (GcpException e) {
            LOG.warnf("dead-letter forwarding failed subscription=%s topic=%s: %s",
                    subscription.getName(), subscription.getDeadLetterTopic(), e.getMessage());
            return false;
        }
    }

    private void schedulePushRetry(StoredSubscription subscription, StoredMessage message, int attempt) {
        long delayNanos = SubscriptionRetryPolicy.pushBackoffNanos(subscription.getRetryPolicy(), attempt);
        pushRetryExecutor.schedule(() -> {
            Optional<StoredSubscription> current = livePushSubscription(subscription);
            if (current.isEmpty()) {
                pushSettled(subscription.getName(), message);
                return;
            }
            pushDeliveryExecutor.submit(
                    () -> deliverPushMessage(current.get(), message, attempt + 1));
        }, delayNanos, TimeUnit.NANOSECONDS);
    }

    // The checks of the policy itself come first, as in Pub/Sub. No policy passes.
    private void requireValidDeadLetterPolicy(SubscriptionDeadLetterPolicy policy) {
        if (policy == null) {
            return;
        }
        boolean topicExists = topicStore.get(policy.topic()).isPresent();
        policy.requireValid(topicExists);
        if (!topicExists) {
            throw PubSubResourceName.notFound(policy.topic());
        }
    }

    private static void setDeadLetterPolicy(StoredSubscription subscription, SubscriptionDeadLetterPolicy policy) {
        subscription.setDeadLetterTopic(policy == null ? null : policy.topic());
        subscription.setMaxDeliveryAttempts(policy == null ? 0 : policy.storedMaxDeliveryAttempts());
    }

    private boolean matchesFilter(StoredSubscription sub, Map<String, String> attributes) {
        String filter = sub.getFilter();
        if (filter == null || filter.isBlank()) {
            return true;
        }
        return compiledFilters.computeIfAbsent(filter, PubSubService::compileFilter).test(attributes);
    }

    private static Predicate<Map<String, String>> compileFilter(String filter) {
        try {
            return SubscriptionFilter.parse(filter);
        } catch (GcpException e) {
            LOG.warnf("unparseable subscription filter, no message will match it filter=%s error=%s",
                    filter, e.getMessage());
            return NEVER_MATCHES;
        }
    }

    // ── Pull ───────────────────────────────────────────────────────────────────

    public List<ReceivedMessage> pull(String subName, int maxMessages) {
        requireSubscriptionName(subName);
        // Pub/Sub reports this before a missing subscription.
        if (maxMessages <= 0) {
            throw GcpException.invalidArgument(
                    "You have passed an invalid argument to the service (argument=max_messages).");
        }
        return pull(subName, maxMessages, 0).messages();
    }

    record PullResult(List<ReceivedMessage> messages, boolean messageOrderingEnabled) {}

    // GCP gives messages delivered on a stream the stream's deadline, not the subscription's,
    // and treats a stream deadline under 10 seconds as 10.
    PullResult pull(String subName, int maxMessages, int streamAckDeadlineSeconds) {
        return pull(subName, maxMessages, 0, streamAckDeadlineSeconds, null, null);
    }

    // A stream gets no more than its flow control allows, and one response serializes to maxBytes at most
    // unless its first message is larger. A message whose Publish call ended less than the stream delivery
    // delay ago stays in the queue, and the streams are woken when it is due. Pub/Sub sends the messages
    // of an ordering key down one stream: here the oldest open stream of a subscription with message
    // ordering gets them all.
    PullResult pullForStream(String subName, long maxBytes, int streamAckDeadlineSeconds,
            MessageListener stream, StreamFlowControl flowControl) {
        return pull(subName, Integer.MAX_VALUE, maxBytes, streamAckDeadlineSeconds, stream, flowControl);
    }

    private PullResult pull(String subName, int maxMessages, long maxBytes, int streamAckDeadlineSeconds,
            MessageListener stream, StreamFlowControl flowControl) {
        LOG.debugf("pull subscription=%s maxMessages=%d", subName, maxMessages);
        StoredSubscription sub = subStore.get(subName).orElseThrow(() -> {
            LOG.warnf("pull failed: subscription not found name=%s", subName);
            return stream == null ? PubSubResourceName.notFound(subName) : deletedWhileStreaming(subName);
        });
        requireNoFiles(sub);
        requireAttached(sub);
        int ackDeadlineSeconds = streamAckDeadlineSeconds > 0
                ? Math.clamp(streamAckDeadlineSeconds, MIN_STREAM_ACK_DEADLINE_SECONDS, MAX_ACK_DEADLINE_SECONDS)
                : sub.getAckDeadlineSeconds();

        ConcurrentLinkedDeque<QueuedMessage> queue = queues.computeIfAbsent(subName, k -> new ConcurrentLinkedDeque<>());
        ConcurrentHashMap<String, Lease> deliveredMap = delivered.computeIfAbsent(subName, k -> new ConcurrentHashMap<>());
        if (stream != null) {
            // Only now, or the queue could be the one of a subscription that was created again since.
            List<MessageListener> open = subStore.get(subName).map(this::streamsOpenedOn).orElse(List.of());
            if (!open.contains(stream)) {
                throw deletedWhileStreaming(subName);
            }
            if (sub.isEnableMessageOrdering() && open.getFirst() != stream) {
                return new PullResult(List.of(), true);
            }
        }

        List<ReceivedMessage> result = new ArrayList<>();
        int count = 0;
        long resultBytes = 0;
        Duration streamWait = Duration.ZERO;
        while (count < maxMessages) {
            String ackId = AckId.create(subName);
            Lease lease;
            synchronized (deliveredMap) {
                QueuedMessage queued = queue.peek();
                if (queued == null) {
                    break;
                }
                long bytes = flowControl == null && maxBytes == 0 ? 0 : flowControlBytes(queued.message());
                long responseBytes = maxBytes == 0 ? 0 : bytes + responseOverheadBytes(queued.message());
                if (maxBytes > 0 && count > 0 && resultBytes + responseBytes > maxBytes) {
                    break;
                }
                if (flowControl != null && !flowControl.hasRoom(deliveredMap.keySet())) {
                    break;
                }
                if (flowControl != null) {
                    streamWait = streamDeliveryWait(queued.hold());
                    if (streamWait.isPositive()) {
                        break;
                    }
                }
                resultBytes += responseBytes;
                // Only holders of this lock change the head of the queue, so this takes the message peeked at.
                queue.poll();
                lease = new Lease(queued.message(), queued.deliveryCount() + 1,
                        clock.instant().plusSeconds(ackDeadlineSeconds));
                deliveredMap.put(ackId, lease);
                if (flowControl != null) {
                    flowControl.sent(ackId, bytes);
                }
            }
            StoredMessage msg = lease.message();

            PubsubMessage.Builder msgBuilder = PubsubMessage.newBuilder()
                    .setMessageId(msg.getMessageId())
                    .setData(msg.getData() != null ? ByteString.copyFrom(msg.getData()) : ByteString.EMPTY)
                    .setPublishTime(parseTimestamp(msg.getPublishTime()));

            if (msg.getAttributes() != null) {
                msgBuilder.putAllAttributes(msg.getAttributes());
            }
            if (msg.getOrderingKey() != null) {
                msgBuilder.setOrderingKey(msg.getOrderingKey());
            }

            ReceivedMessage.Builder received = ReceivedMessage.newBuilder()
                    .setAckId(ackId)
                    .setMessage(msgBuilder.build());
            // GCP leaves delivery_attempt at 0 on a subscription without a dead-letter policy.
            if (sub.getDeadLetterTopic() != null) {
                received.setDeliveryAttempt(lease.deliveryCount());
            }
            result.add(received.build());
            count++;
        }
        LOG.debugf("pull subscription=%s returned=%d", subName, result.size());
        if (streamWait.isPositive()) {
            wakeStreamsAfter(subName, streamWait);
        }
        return new PullResult(result, sub.isEnableMessageOrdering());
    }

    // Oldest first. A subscription that was deleted and created again is not the one its earlier streams were opened on.
    private List<MessageListener> streamsOpenedOn(StoredSubscription sub) {
        return listeners.getOrDefault(sub.getName(), NO_STREAMS).stream()
                .filter(open -> Objects.equals(open.subscriptionCreationId(), sub.getCreationId()))
                .map(OpenStream::listener)
                .toList();
    }

    // Only here Pub/Sub names the subscription in full.
    private static GcpException deletedWhileStreaming(String subscriptionName) {
        return GcpException.notFound("Resource not found (resource=" + subscriptionName + ").");
    }

    private Duration streamDeliveryWait(StreamHold hold) {
        if (hold == null) {
            return Duration.ZERO;
        }
        Instant due = hold.due;
        if (due == null) {
            return streamDeliveryDelay;
        }
        Duration wait = Duration.between(clock.instant(), due);
        // A wait over the delay means the clock went back: deliver instead of holding the message.
        return wait.compareTo(streamDeliveryDelay) > 0 ? Duration.ZERO : wait;
    }

    private void wakeStreamsAfter(String subName, Duration wait) {
        if (!pendingStreamWakes.add(subName)) {
            return;
        }
        try {
            leaseExpiryExecutor.schedule(() -> wakeStreams(subName), wait.toNanos(), TimeUnit.NANOSECONDS);
        } catch (RejectedExecutionException e) {
            pendingStreamWakes.remove(subName);
            LOG.debugf("stream wake dropped, the service is shutting down: subscription=%s", subName);
        }
    }

    private void wakeStreams(String subName) {
        try {
            streamWakeExecutor.execute(() -> {
                pendingStreamWakes.remove(subName);
                notifyListeners(subName);
            });
        } catch (RejectedExecutionException e) {
            pendingStreamWakes.remove(subName);
            LOG.debugf("stream wake dropped, the service is shutting down: subscription=%s", subName);
        }
    }

    private static long flowControlBytes(StoredMessage message) {
        long bytes = message.getData() == null ? 0 : message.getData().length;
        if (message.getAttributes() != null) {
            for (Map.Entry<String, String> attribute : message.getAttributes().entrySet()) {
                bytes += utf8Length(attribute.getKey()) + utf8Length(attribute.getValue());
            }
        }
        return bytes + utf8Length(message.getOrderingKey());
    }

    // What a message takes in a response on top of its flow control bytes, rounded up: the ack ID, the
    // message ID, the publish time, and the tag and length of each field and each attribute.
    private static long responseOverheadBytes(StoredMessage message) {
        int attributes = message.getAttributes() == null ? 0 : message.getAttributes().size();
        return RESPONSE_BYTES_PER_MESSAGE + utf8Length(message.getMessageId())
                + (long) RESPONSE_BYTES_PER_ATTRIBUTE * attributes;
    }

    private static int utf8Length(String value) {
        return value == null ? 0 : value.getBytes(StandardCharsets.UTF_8).length;
    }

    // ── Acknowledge ────────────────────────────────────────────────────────────

    public void acknowledge(String subName, List<String> ackIds) {
        acknowledgeWithoutNotification(subName, ackIds).run();
    }

    // The returned follow-up lets streams send what the acks made room for. Run it once no lock is held.
    Runnable acknowledgeWithoutNotification(String subName, List<String> ackIds) {
        requireSubscriptionName(subName);
        requireAckIds(ackIds);
        attachedSubscription(subName);
        AckId.requireOf(subName, ackIds);
        return applyAcks(subName, ackIds);
    }

    private static void requireAckIds(List<String> ackIds) {
        if (ackIds.isEmpty()) {
            throw GcpException.invalidArgument("You have not specified an ack ID in the request.");
        }
    }

    // Ignores an ack ID that has no lease here, also one of another subscription, which a stream may send.
    Runnable applyAcks(String subName, List<String> ackIds) {
        LOG.debugf("acknowledge subscription=%s ackIds=%d", subName, ackIds.size());
        ConcurrentHashMap<String, Lease> deliveredMap = delivered.get(subName);
        if (deliveredMap == null) {
            LOG.warnf("acknowledge: no delivered map for subscription=%s", subName);
            return NO_FOLLOW_UP;
        }
        Instant now = clock.instant();
        for (String ackId : ackIds) {
            // GCP returns success for an expired ack ID but still redelivers the message.
            deliveredMap.computeIfPresent(ackId, (id, lease) -> lease.isExpired(now) ? lease : null);
        }
        ConcurrentLinkedDeque<QueuedMessage> queue = queues.get(subName);
        return queue == null || queue.isEmpty() ? NO_FOLLOW_UP : () -> notifyListeners(subName);
    }

    // ── ModifyAckDeadline ──────────────────────────────────────────────────────

    public void modifyAckDeadline(String subName, List<String> ackIds, int ackDeadlineSeconds) {
        requireSubscriptionName(subName);
        requireAckIds(ackIds);
        requireNoFiles(getSubscription(subName));
        attachedSubscription(subName);
        requireAckDeadlineInRange(ackDeadlineSeconds);
        AckId.requireOf(subName, ackIds);
        applyAckDeadline(subName, ackIds, ackDeadlineSeconds).run();
    }

    static void requireAckDeadlineInRange(int ackDeadlineSeconds) {
        if (ackDeadlineSeconds < 0 || ackDeadlineSeconds > MAX_ACK_DEADLINE_SECONDS) {
            throw GcpException.invalidArgument("Invalid ack deadline given (ack_deadline=" + ackDeadlineSeconds
                    + "). The ack deadline must be between 0 and " + MAX_ACK_DEADLINE_SECONDS + " seconds.");
        }
    }

    // Ignores ack IDs like applyAcks, also when the subscription was deleted meanwhile. The returned follow-up wakes
    // streams and publishes dead letters. Run it once no lock is held.
    Runnable applyAckDeadline(String subName, List<String> ackIds, int ackDeadlineSeconds) {
        LOG.debugf("modifyAckDeadline subscription=%s ackIds=%d deadline=%d",
                subName, ackIds.size(), ackDeadlineSeconds);
        if (ackDeadlineSeconds > 0) {
            extendLeases(subName, ackIds, ackDeadlineSeconds);
            return NO_FOLLOW_UP;
        }
        return subStore.get(subName).map(sub -> nack(sub, ackIds, Lease::requeued)).orElse(NO_FOLLOW_UP);
    }

    private void extendLeases(String subName, List<String> ackIds, int ackDeadlineSeconds) {
        ConcurrentHashMap<String, Lease> deliveredMap = delivered.get(subName);
        if (deliveredMap == null) {
            return;
        }
        Instant now = clock.instant();
        Instant expiry = now.plusSeconds(ackDeadlineSeconds);
        for (String ackId : ackIds) {
            // An expired lease is not revived, matching GCP.
            deliveredMap.computeIfPresent(ackId,
                    (id, lease) -> lease.isExpired(now) ? lease : lease.withExpiry(expiry));
        }
    }

    private Runnable nack(StoredSubscription sub, List<String> ackIds, Function<Lease, QueuedMessage> requeued) {
        String subName = sub.getName();
        ConcurrentHashMap<String, Lease> deliveredMap = delivered.get(subName);
        ConcurrentLinkedDeque<QueuedMessage> queue = queues.get(subName);
        if (deliveredMap == null || queue == null) {
            // Deleted or detached in the meantime: there is no live queue to return the messages to.
            return NO_FOLLOW_UP;
        }
        int deadLetterThreshold = deadLetterThreshold(sub);
        List<Lease> released = new ArrayList<>();
        List<Lease> deadLetters;
        synchronized (deliveredMap) {
            for (String ackId : ackIds) {
                Lease lease = deliveredMap.remove(ackId);
                if (lease != null) {
                    released.add(lease);
                }
            }
            deadLetters = requeueOrDeadLetter(queue, released, deadLetterThreshold, requeued);
        }
        if (released.isEmpty()) {
            return NO_FOLLOW_UP;
        }
        LOG.debugf("nack subscription=%s requeued=%d deadLettered=%d",
                subName, released.size() - deadLetters.size(), deadLetters.size());
        return followUp(sub, deliveredMap, queue, released.size() > deadLetters.size(), deadLetters, requeued);
    }

    private void expireLeasesSafely() {
        try {
            expireLeases();
        } catch (Exception e) {
            // An exception would cancel the fixed-delay schedule and stop all redelivery.
            LOG.warnf(e, "lease expiry sweep failed");
        }
    }

    void expireLeases() {
        for (Map.Entry<String, ConcurrentHashMap<String, Lease>> entry : delivered.entrySet()) {
            requeueExpiredLeases(entry.getKey(), entry.getValue()).run();
        }
        dropExpiredBacklogs(clock.instant());
    }

    private void writeDueFilesSafely() {
        try {
            writeDueFiles();
        } catch (Exception e) {
            // An exception would cancel the fixed-delay schedule and stop all files.
            LOG.warnf(e, "Cloud Storage subscription sweep failed");
        }
    }

    /**
     * Writes the files of Cloud Storage subscriptions that are due. A message waits for its file in the queue, like one
     * that waits for a pull. So a seek, a snapshot and a delete need to know nothing of files.
     */
    void writeDueFiles() {
        // One time for the whole run. What fails in it is due again later than that, so each loop ends.
        Instant now = clock.instant();
        for (String name : subStore.keys()) {
            if (subStore.get(name).filter(sub -> sub.getCloudStorageConfig() != null).isEmpty()) {
                continue;
            }
            Optional<TakenFile> file = takeFile(name, now);
            while (file.isPresent()) {
                writeFile(file.get());
                file = takeFile(name, now);
            }
        }
    }

    /**
     * Moves the messages of one due file from the queue to leases. It holds the lock of the subscription, so the config
     * is the one that the subscription has while the messages leave its queue. After an update, a detach or a delete
     * has returned, no file takes a message under the config from before it.
     */
    private Optional<TakenFile> takeFile(String name, Instant now) {
        synchronized (subscriptionLock(name)) {
            StoredSubscription sub = subStore.get(name).orElse(null);
            ConcurrentLinkedDeque<QueuedMessage> queue = queues.get(name);
            ConcurrentHashMap<String, Lease> deliveredMap = delivered.get(name);
            if (sub == null || sub.getCloudStorageConfig() == null || sub.isDetached() || queue == null
                    || deliveredMap == null || cloudStorageWriter.get().state() != CloudStorageConfig.State.ACTIVE) {
                return Optional.empty();
            }
            synchronized (deliveredMap) {
                OpenFile due = dueFile(sub, queue, now);
                if (due == null) {
                    return Optional.empty();
                }
                Set<QueuedMessage> taken = Collections.newSetFromMap(new IdentityHashMap<>());
                taken.addAll(due.messages);
                queue.removeIf(taken::contains);
                Instant expiry = clock.instant().plusSeconds(sub.getAckDeadlineSeconds());
                List<String> ackIds = new ArrayList<>();
                for (QueuedMessage queued : due.messages) {
                    String ackId = AckId.create(name);
                    deliveredMap.put(ackId, new Lease(queued.message(), queued.deliveryCount() + 1, expiry));
                    ackIds.add(ackId);
                }
                return Optional.of(new TakenFile(sub, due.format,
                        due.messages.stream().map(QueuedMessage::message).toList(), ackIds));
            }
        }
    }

    // Takes all that waits for a file, before the subscription loses the config of these files. Called under the lock of
    // the subscription. The caller writes the files once it has left the lock.
    private List<TakenFile> takeOpenFiles(String name) {
        List<TakenFile> files = new ArrayList<>();
        for (Optional<TakenFile> file = takeFile(name, Instant.MAX); file.isPresent();
                file = takeFile(name, Instant.MAX)) {
            files.add(file.get());
        }
        return files;
    }

    // Called under the lease lock. Sorts the queue into one open file for each format and returns the first that is due.
    private OpenFile dueFile(StoredSubscription sub, ConcurrentLinkedDeque<QueuedMessage> queue, Instant now) {
        CloudStorageConfig config = CloudStorageExport.fromStored(sub.getCloudStorageConfig());
        String subscriptionId = subscriptionId(sub);
        Map<String, Optional<CloudStorageFileFormat>> formats = new HashMap<>();
        Map<Optional<CloudStorageFileFormat>, OpenFile> files = new LinkedHashMap<>();
        for (QueuedMessage queued : queue) {
            if (queued.fileRetry() != null && queued.fileRetry().isAfter(now)) {
                continue;
            }
            OpenFile file = files.computeIfAbsent(fileFormat(config, queued.message(), formats), OpenFile::new);
            if (file.add(queued, config, subscriptionId)) {
                return file;
            }
        }
        Instant openedBefore = now.minusNanos(Durations.toNanos(config.getMaxDuration()));
        return files.values().stream()
                .filter(file -> !file.firstPublished().isAfter(openedBefore)).findFirst().orElse(null);
    }

    private Optional<CloudStorageFileFormat> fileFormat(CloudStorageConfig config, StoredMessage message,
            Map<String, Optional<CloudStorageFileFormat>> ofSchemas) {
        if (!config.hasAvroConfig()) {
            return Optional.of(CloudStorageFileFormat.TEXT);
        }
        boolean metadata = config.getAvroConfig().getWriteMetadata();
        Map<String, String> attributes = config.getAvroConfig().getUseTopicSchema() && message.getAttributes() != null
                ? message.getAttributes() : Map.of();
        // The format of a topic schema is made once for a run, and not again for each message.
        String schema = attributes.get(PubSubSchemaService.NAME_ATTRIBUTE) + "@"
                + attributes.get(PubSubSchemaService.REVISION_ATTRIBUTE) + " "
                + attributes.get(PubSubSchemaService.ENCODING_ATTRIBUTE);
        return ofSchemas.computeIfAbsent(schema, ignored -> schemaService.fileFormat(attributes, metadata));
    }

    // Holds no lock. Cloud Storage can publish a notification of the bucket from here.
    private void writeFile(TakenFile file) {
        StoredSubscription sub = file.subscription();
        CloudStorageConfig config = CloudStorageExport.fromStored(sub.getCloudStorageConfig());
        try {
            CloudStorageFileFormat format = file.format().orElseThrow(
                    () -> GcpException.failedPrecondition("The topic schema of the messages cannot be used in a file"));
            cloudStorageWriter.get().write(config.getBucket(),
                    CloudStorageExport.objectName(config,
                            publishInstant(file.messages().getFirst().getPublishTime())),
                    format.write(file.messages(), subscriptionId(sub)));
        } catch (RuntimeException e) {
            LOG.warnf("file failed subscription=%s bucket=%s messages=%d: %s",
                    sub.getName(), config.getBucket(), file.messages().size(), e.getMessage());
            if (!cloudStorageWriter.get().hasBucket(config.getBucket())) {
                missingBuckets.put(sub.getName(), sub);
            }
            Instant failedAt = clock.instant();
            nack(sub, file.ackIds(), lease -> lease.requeuedForFile(failedAt.plusNanos(
                    SubscriptionRetryPolicy.pushBackoffNanos(sub.getRetryPolicy(), lease.deliveryCount())))).run();
            return;
        }
        LOG.debugf("file written subscription=%s bucket=%s messages=%d",
                sub.getName(), config.getBucket(), file.messages().size());
        missingBuckets.remove(sub.getName());
        applyAcks(sub.getName(), file.ackIds()).run();
    }

    private static String subscriptionId(StoredSubscription sub) {
        return sub.getName().substring(sub.getName().lastIndexOf('/') + 1);
    }

    private Runnable requeueExpiredLeases(String subName, ConcurrentHashMap<String, Lease> deliveredMap) {
        if (deliveredMap.isEmpty()) {
            return NO_FOLLOW_UP;
        }
        ConcurrentLinkedDeque<QueuedMessage> queue = queues.get(subName);
        Optional<StoredSubscription> sub = subStore.get(subName);
        if (queue == null || sub.isEmpty() || delivered.get(subName) != deliveredMap) {
            // Deleted, detached or recreated since the sweep started: these messages belong to no live queue.
            return NO_FOLLOW_UP;
        }
        int deadLetterThreshold = deadLetterThreshold(sub.get());
        List<Lease> expired = new ArrayList<>();
        List<Lease> deadLetters;
        synchronized (deliveredMap) {
            Instant now = clock.instant();
            for (Map.Entry<String, Lease> entry : deliveredMap.entrySet()) {
                Lease lease = entry.getValue();
                // remove(key, value) loses to a concurrent ack or extension of the same lease.
                if (lease.isExpired(now) && deliveredMap.remove(entry.getKey(), lease)) {
                    expired.add(lease);
                }
            }
            deadLetters = requeueOrDeadLetter(queue, expired, deadLetterThreshold, Lease::requeued);
        }
        if (expired.isEmpty()) {
            return NO_FOLLOW_UP;
        }
        LOG.debugf("lease expiry subscription=%s requeued=%d deadLettered=%d",
                subName, expired.size() - deadLetters.size(), deadLetters.size());
        return followUp(sub.get(), deliveredMap, queue, expired.size() > deadLetters.size(), deadLetters,
                Lease::requeued);
    }

    // Called under the lease lock. Returns the leases to dead-letter and puts the rest back in the queue.
    private static List<Lease> requeueOrDeadLetter(ConcurrentLinkedDeque<QueuedMessage> queue, List<Lease> released,
            int deadLetterThreshold, Function<Lease, QueuedMessage> requeue) {
        List<QueuedMessage> requeued = new ArrayList<>();
        List<Lease> deadLetters = new ArrayList<>();
        for (Lease lease : released) {
            if (lease.deliveryCount() >= deadLetterThreshold) {
                deadLetters.add(lease);
            } else {
                requeued.add(requeue.apply(lease));
            }
        }
        requeueAtFront(queue, requeued);
        return deadLetters;
    }

    // GCP does not forward while the dead-letter topic is gone. It keeps redelivering the message instead,
    // and the delivery attempt keeps counting past the maximum.
    private int deadLetterThreshold(StoredSubscription sub) {
        if (sub.getDeadLetterTopic() == null || topicStore.get(sub.getDeadLetterTopic()).isEmpty()) {
            return Integer.MAX_VALUE;
        }
        return maxDeliveryAttempts(sub.getDeadLetterTopic(), sub.getMaxDeliveryAttempts());
    }

    // GCP stores 5 when a dead-letter policy leaves max_delivery_attempts at 0. Subscriptions saved before
    // this default was applied still hold 0, so delivery reads the value through here too.
    private static int maxDeliveryAttempts(String deadLetterTopic, int requested) {
        if (deadLetterTopic == null) {
            return 0;
        }
        return requested == 0 ? SubscriptionDeadLetterPolicy.DEFAULT_MAX_DELIVERY_ATTEMPTS : requested;
    }

    private Runnable followUp(StoredSubscription sub, ConcurrentHashMap<String, Lease> deliveredMap,
            ConcurrentLinkedDeque<QueuedMessage> queue, boolean requeued, List<Lease> deadLetters,
            Function<Lease, QueuedMessage> requeue) {
        return () -> {
            // A dead-lettered lease also makes room on its stream for what is still queued.
            if (requeued || !queue.isEmpty()) {
                notifyListeners(sub.getName());
            }
            if (!deadLetters.isEmpty()) {
                forwardToDeadLetterTopic(sub, deliveredMap, queue, deadLetters, requeue);
            }
        };
    }

    private void forwardToDeadLetterTopic(StoredSubscription sub, ConcurrentHashMap<String, Lease> deliveredMap,
            ConcurrentLinkedDeque<QueuedMessage> queue, List<Lease> deadLetters,
            Function<Lease, QueuedMessage> requeue) {
        // One by one, so a message that does not fit the schema of the dead-letter topic does not hold up the others.
        List<Lease> refused = new ArrayList<>();
        for (Lease lease : deadLetters) {
            try {
                publish(sub.getDeadLetterTopic(), List.of(deadLetterMessage(sub, lease)));
            } catch (GcpException e) {
                LOG.warnf("dead-letter forwarding failed subscription=%s topic=%s: %s",
                        sub.getName(), sub.getDeadLetterTopic(), e.getMessage());
                refused.add(lease);
            }
        }
        if (!refused.isEmpty()) {
            // The topic was deleted after the threshold check, or the schema refused the message. Redeliver rather
            // than lose the messages.
            if (delivered.get(sub.getName()) != deliveredMap) {
                // Deleted, detached or recreated in the meantime: these messages belong to no live queue.
                return;
            }
            List<QueuedMessage> requeued = new ArrayList<>(refused.stream().map(requeue).toList());
            synchronized (deliveredMap) {
                requeueAtFront(queue, requeued);
            }
            notifyListeners(sub.getName());
        }
    }

    private static PubsubMessage deadLetterMessage(StoredSubscription sub, Lease lease) {
        StoredMessage message = lease.message();
        PubsubMessage.Builder builder = PubsubMessage.newBuilder()
                .setData(message.getData() != null ? ByteString.copyFrom(message.getData()) : ByteString.EMPTY);
        if (message.getAttributes() != null) {
            builder.putAllAttributes(message.getAttributes());
        }
        if (message.getOrderingKey() != null) {
            builder.setOrderingKey(message.getOrderingKey());
        }
        builder.putAttributes("CloudPubSubDeadLetterSourceDeliveryCount", String.valueOf(lease.deliveryCount()))
                .putAttributes("CloudPubSubDeadLetterSourceSubscription", GcpResourceNames.lastSegment(sub.getName()))
                .putAttributes("CloudPubSubDeadLetterSourceSubscriptionProject",
                        GcpResourceNames.parseProject(sub.getName()))
                .putAttributes("CloudPubSubDeadLetterSourceTopicPublishTime",
                        deadLetterPublishTime(message.getPublishTime()));
        return builder.build();
    }

    // GCP writes this attribute with milliseconds and a "+00:00" offset, unlike publishTime.
    private static String deadLetterPublishTime(String publishTime) {
        try {
            return DEAD_LETTER_PUBLISH_TIME.format(Instant.parse(publishTime));
        } catch (DateTimeParseException e) {
            // publish() always stores Instant.toString(), so this only happens with corrupt state.
            LOG.warnf("dead-letter: cannot parse publishTime=%s, passing it through: %s", publishTime, e.getMessage());
            return publishTime;
        }
    }

    // A message waiting in one subscription's queue. The count is per subscription, which a shared StoredMessage
    // can't hold, and it survives nacks, expiry and seeks like GCP's delivery attempt does.
    // The hold is set on a first delivery only, so a redelivery goes to a stream at once.
    // The retry time is set after a file with the message failed. Only the files of a subscription wait for it.
    private record QueuedMessage(StoredMessage message, int deliveryCount, StreamHold hold, Instant fileRetry) {
        QueuedMessage(StoredMessage message, int deliveryCount, StreamHold hold) {
            this(message, deliveryCount, hold, null);
        }

        QueuedMessage(StoredMessage message, int deliveryCount) {
            this(message, deliveryCount, null, null);
        }
    }

    // The messages in the queue of a Cloud Storage subscription that go to the same file. A format is missing when the
    // topic schema of the messages cannot be used.
    private static final class OpenFile {
        final Optional<CloudStorageFileFormat> format;
        final List<QueuedMessage> messages = new ArrayList<>();
        long bytes;

        OpenFile(Optional<CloudStorageFileFormat> format) {
            this.format = format;
        }

        /** Adds the message unless it is too large for the rest of the file. Returns whether the file is complete. */
        boolean add(QueuedMessage queued, CloudStorageConfig config, String subscriptionId) {
            if (config.getMaxBytes() > 0 && format.isPresent()) {
                long size = format.get().sizeOf(queued.message(), subscriptionId)
                        + (messages.isEmpty() ? format.get().headerSize() : 0);
                // A message above the limit still gets a file of its own.
                if (!messages.isEmpty() && bytes + size > config.getMaxBytes()) {
                    return true;
                }
                bytes += size;
            }
            messages.add(queued);
            return messages.size() == config.getMaxMessages();
        }

        Instant firstPublished() {
            return publishInstant(messages.getFirst().message().getPublishTime());
        }
    }

    // A file to write, with its messages leased under these ack IDs.
    private record TakenFile(StoredSubscription subscription, Optional<CloudStorageFileFormat> format,
            List<StoredMessage> messages, List<String> ackIds) {}

    // One Publish call. Its messages stay out of the streams until the call has stored them all and the
    // stream delivery delay has passed after that, however long the call takes.
    private static final class StreamHold {
        // Null while the call runs.
        volatile Instant due;
    }

    // A snapshot's retained messages. Guarded by the topic's lock.
    private static final class Backlog {
        final String topic;
        final String topicCreationId;
        final List<StoredMessage> messages;
        final Instant expiry;

        Backlog(StoredSnapshot snapshot, List<StoredMessage> messages, Instant expiry) {
            this.topic = snapshot.getTopic();
            this.topicCreationId = snapshot.getTopicCreationId();
            this.messages = messages;
            this.expiry = expiry;
        }
    }

    private record Lease(StoredMessage message, int deliveryCount, Instant expiry) {
        boolean isExpired(Instant now) {
            return !expiry.isAfter(now);
        }

        Lease withExpiry(Instant newExpiry) {
            return new Lease(message, deliveryCount, newExpiry);
        }

        QueuedMessage requeuedForFile(Instant retry) {
            return new QueuedMessage(message, deliveryCount, null, retry);
        }

        QueuedMessage requeued() {
            return new QueuedMessage(message, deliveryCount);
        }
    }

    Runnable registerMessageListener(String subName, MessageListener listener) {
        OpenStream opened = new OpenStream(listener, getSubscription(subName).getCreationId());
        listeners.compute(subName, (name, open) -> {
            CopyOnWriteArrayList<OpenStream> streams = open == null ? new CopyOnWriteArrayList<>() : open;
            streams.add(opened);
            return streams;
        });
        return () -> {
            AtomicBoolean removed = new AtomicBoolean();
            listeners.computeIfPresent(subName, (name, open) -> {
                removed.set(open.remove(opened));
                return open.isEmpty() ? null : open;
            });
            // The next stream takes over an ordered subscription, so let it pull what is queued.
            if (removed.get() && isOrdered(subName)) {
                notifyListenersLater(subName);
            }
        };
    }

    private boolean isOrdered(String subName) {
        return subStore.get(subName).filter(StoredSubscription::isEnableMessageOrdering).isPresent();
    }

    // For callers that hold a stream's lock: notifying wakes other streams, which take their own.
    private void notifyListenersLater(String subName) {
        try {
            leaseExpiryExecutor.execute(() -> notifyListeners(subName));
        } catch (RejectedExecutionException e) {
            LOG.debugf("stream wake dropped, the service is shutting down: subscription=%s", subName);
        }
    }

    // A stream takes the policy locks of its subscription. Log sinks and Cloud Storage publish under policy locks.
    void notifyListeners(String subName) {
        iamService.afterPolicyLocks(() -> callListeners(subName));
    }

    private void callListeners(String subName) {
        CopyOnWriteArrayList<OpenStream> subscriptionListeners = listeners.get(subName);
        if (subscriptionListeners == null) {
            return;
        }
        for (OpenStream open : subscriptionListeners) {
            try {
                open.listener().onMessagesAvailable();
            } catch (Exception e) {
                LOG.warnf("message listener failed for subscription=%s: %s", subName, e.getMessage());
            }
        }
    }

    @FunctionalInterface
    interface MessageListener {
        void onMessagesAvailable();
    }

    private record OpenStream(MessageListener listener, String subscriptionCreationId) {}

    // ── Snapshots ──────────────────────────────────────────────────────────────

    public StoredSnapshot createSnapshot(String snapshotName, String subscriptionName,
            Map<String, String> labels) {
        LOG.infof("createSnapshot name=%s subscription=%s", snapshotName, subscriptionName);
        requireSubscriptionName(subscriptionName);
        boolean named = snapshotName != null && !snapshotName.isEmpty();
        if (named) {
            PubSubResourceName.SNAPSHOT.requireValid(snapshotName);
        }
        ResourceLabels.requireValid(labels);
        if (named && snapshotStore.get(snapshotName).isPresent()) {
            throw PubSubResourceName.alreadyExists(snapshotName);
        }
        StoredSubscription sub = attachedSubscription(subscriptionName);
        if (existingTopic(sub.getTopic(), sub.getTopicCreationId()).isEmpty()) {
            throw GcpException.failedPrecondition("The operation could not be completed because the requested"
                    + " subscription is attached to a deleted topic.");
        }
        String name = named ? snapshotName : unusedSnapshotName(sub.getName());
        synchronized (snapshotLock(name)) {
            if (snapshotStore.get(name).isPresent()) {
                throw PubSubResourceName.alreadyExists(name);
            }
            return storeSnapshot(name, sub, labels);
        }
    }

    /** Stores a snapshot of what the subscription has not acknowledged. The caller holds the snapshot's lock. */
    private StoredSnapshot storeSnapshot(String name, StoredSubscription sub, Map<String, String> labels) {
        String subscriptionName = sub.getName();
        synchronized (topicLock(sub.getTopic())) {
            List<StoredMessage> unacked = unackedMessages(subscriptionName);
            // A detach or delete changes the stored subscription before it drops the messages. If this still finds the
            // subscription attached, the copy has all of them.
            attachedSubscription(subscriptionName);
            Instant now = clock.instant();
            // The snapshot lives 7 days from its oldest unacked message, and GCP refuses one that would expire
            // within the hour (pubsub.proto, Snapshot.expire_time and rpc CreateSnapshot).
            Instant oldest = unacked.isEmpty() ? now : publishInstant(unacked.getFirst().getPublishTime());
            Instant expiry = (oldest.isAfter(now) ? now : oldest).plus(SNAPSHOT_LIFETIME);
            if (expiry.isBefore(now.plus(MIN_SNAPSHOT_LIFETIME))) {
                throw GcpException.failedPrecondition("Snapshot " + name + " would expire in less than"
                        + " 1 hour: the oldest unacked message in " + subscriptionName + " is too old");
            }
            StoredSnapshot snapshot = new StoredSnapshot(name, sub.getTopic(), expiry.toString());
            snapshot.setTopicCreationId(sub.getTopicCreationId());
            if (labels != null && !labels.isEmpty()) {
                snapshot.setLabels(labels);
            }
            snapshotStore.put(name, snapshot);
            backlogs.put(name, new Backlog(snapshot, new ArrayList<>(unacked), expiry));
            return snapshot;
        }
    }

    // Pub/Sub names a snapshot that the request does not name after the subscription, with 16 hex digits.
    private String unusedSnapshotName(String subscriptionName) {
        String project = GcpResourceNames.parseProject(subscriptionName);
        if (project == null) {
            throw GcpException.invalidArgument("Subscription " + subscriptionName + " names no project");
        }
        String prefix = "projects/" + project + "/snapshots/" + GcpResourceNames.lastSegment(subscriptionName) + "-";
        String name;
        do {
            name = prefix + HexFormat.of().toHexDigits(snapshotSuffix());
        } while (snapshotStore.get(name).isPresent());
        return name;
    }

    // A test replaces this to get a name that is taken.
    long snapshotSuffix() {
        return ThreadLocalRandom.current().nextLong();
    }

    public List<String> listTopicSnapshots(String topicName) {
        LOG.debugf("listTopicSnapshots topic=%s", topicName);
        StoredTopic topic = getTopic(topicName);
        return snapshotStore.scan(k -> true).stream()
                .filter(snapshot -> isOn(topic, snapshot.getTopic(), snapshot.getTopicCreationId()))
                .map(StoredSnapshot::getName)
                .toList();
    }

    public StoredSnapshot getSnapshot(String snapshotName) {
        LOG.debugf("getSnapshot name=%s", snapshotName);
        requireSnapshotName(snapshotName);
        return snapshotStore.get(snapshotName)
                .orElseThrow(() -> PubSubResourceName.notFound(snapshotName));
    }

    public List<StoredSnapshot> listSnapshots(String project) {
        LOG.debugf("listSnapshots project=%s", project);
        String prefix = "projects/" + project + "/snapshots/";
        return snapshotStore.scan(k -> k.startsWith(prefix));
    }

    public StoredSnapshot updateSnapshot(String snapshotName, Map<String, String> labels,
            List<String> protoMaskPaths) {
        LOG.infof("updateSnapshot name=%s", snapshotName);
        requireSnapshotName(snapshotName);
        ResourceLabels.requireValid(labels);
        synchronized (snapshotLock(snapshotName)) {
            StoredSnapshot updated = getSnapshot(snapshotName).copy();
            UpdateMaskPaths.SNAPSHOT.requirePresent(protoMaskPaths);
            UpdateMaskPaths.SNAPSHOT.requireMutable(protoMaskPaths);
            if (protoMaskPaths.contains("labels")) {
                updated.setLabels(labels);
            }
            snapshotStore.put(snapshotName, updated);
            return updated;
        }
    }

    public void deleteSnapshot(String snapshotName) {
        LOG.infof("deleteSnapshot name=%s", snapshotName);
        requireSnapshotName(snapshotName);
        synchronized (snapshotLock(snapshotName)) {
            if (snapshotStore.get(snapshotName).isEmpty()) {
                throw PubSubResourceName.notFound(snapshotName);
            }
            iamService.deleteResourceAndPolicy(snapshotName, () -> snapshotStore.delete(snapshotName));
            backlogs.remove(snapshotName);
        }
    }

    public void seek(String subscriptionName, String snapshotName, Timestamp time) {
        LOG.infof("seek subscription=%s snapshot=%s time=%s", subscriptionName, snapshotName, describe(time));
        StoredSubscription sub = attachedSubscription(subscriptionName);
        if (snapshotName != null) {
            StoredSnapshot snapshot = getSnapshot(snapshotName);
            if (!Objects.equals(snapshot.getTopic(), sub.getTopic())
                    || !Objects.equals(snapshot.getTopicCreationId(), sub.getTopicCreationId())) {
                throw GcpException.failedPrecondition("The subscription's topic (" + sub.getTopic()
                        + ") is different from that of the snapshot (" + snapshot.getTopic() + "); they must match"
                        + " in order for Seek work. Note that if a topic is deleted and then re-created with the"
                        + " same name, it is considered a distinct topic for these purposes.");
            }
            if (expiryOf(snapshot).isBefore(clock.instant())) {
                throw PubSubResourceName.notFound(snapshotName);
            }
            seekToSnapshot(sub, snapshotName);
            return;
        }
        // Validate before touching either collection, so a bad time can't strand in-flight messages.
        Instant cutoff = null;
        if (time != null) {
            if (!Timestamps.isValid(time)) {
                throw GcpException.invalidArgument("Invalid seek time: " + describe(time));
            }
            cutoff = Instant.ofEpochSecond(time.getSeconds(), time.getNanos());
        }
        if (cutoff == null) {
            throw GcpException.invalidArgument("Seek needs a time or a snapshot");
        }
        ConcurrentHashMap<String, Lease> deliveredMap =
                delivered.computeIfAbsent(subscriptionName, k -> new ConcurrentHashMap<>());
        // Seek to a time: messages published before it count as acknowledged and are dropped,
        // messages published at or after it become unacknowledged again, including in-flight ones.
        ConcurrentLinkedDeque<QueuedMessage> queue =
                queues.computeIfAbsent(subscriptionName, k -> new ConcurrentLinkedDeque<>());
        Instant seekTime = cutoff;
        synchronized (deliveredMap) {
            queue.removeIf(queued -> isBefore(queued.message().getPublishTime(), seekTime));
            List<QueuedMessage> requeued = new ArrayList<>();
            for (String ackId : List.copyOf(deliveredMap.keySet())) {
                Lease lease = deliveredMap.remove(ackId);
                if (lease != null && !isBefore(lease.message().getPublishTime(), seekTime)) {
                    requeued.add(lease.requeued());
                }
            }
            requeueAtFront(queue, requeued);
        }
        if (!queue.isEmpty()) {
            notifyListeners(subscriptionName);
        }
    }

    /**
     * Puts the subscription where the snapshot left it: every message the snapshot retains is unacknowledged and
     * nothing else is (pubsub.proto, rpc Seek). A message still in the subscription keeps its delivery count;
     * one acked since the snapshot starts again at 0. A push subscription gets them pushed again.
     */
    private void seekToSnapshot(StoredSubscription sub, String snapshotName) {
        String subscriptionName = sub.getName();
        List<StoredMessage> restored;
        ConcurrentLinkedDeque<QueuedMessage> queue = null;
        synchronized (topicLock(sub.getTopic())) {
            Backlog backlog = backlogs.get(snapshotName);
            // A delete removes the snapshot before its backlog. If this still finds the snapshot, a missing backlog
            // means an empty one, and not that the seek would drop every message.
            getSnapshot(snapshotName);
            restored = (backlog == null ? List.<StoredMessage>of() : List.copyOf(backlog.messages)).stream()
                    .filter(message -> matchesFilter(sub, message.getAttributes() == null
                            ? Map.of() : message.getAttributes()))
                    .toList();
            if (!sub.hasPushEndpoint()) {
                queue = queues.computeIfAbsent(subscriptionName, k -> new ConcurrentLinkedDeque<>());
                ConcurrentHashMap<String, Lease> deliveredMap =
                        delivered.computeIfAbsent(subscriptionName, k -> new ConcurrentHashMap<>());
                synchronized (deliveredMap) {
                    Map<String, Integer> counts = new HashMap<>();
                    queue.forEach(queued -> counts.merge(queued.message().getMessageId(), queued.deliveryCount(),
                            Math::max));
                    deliveredMap.values().forEach(lease -> counts.merge(lease.message().getMessageId(),
                            lease.deliveryCount(), Math::max));
                    queue.clear();
                    deliveredMap.clear();
                    for (StoredMessage message : restored) {
                        queue.add(new QueuedMessage(message, counts.getOrDefault(message.getMessageId(), 0)));
                    }
                }
            }
        }
        LOG.debugf("seek subscription=%s snapshot=%s restored=%d", subscriptionName, snapshotName, restored.size());
        if (queue == null) {
            restored.forEach(message -> submitPush(sub, message));
        } else if (!queue.isEmpty()) {
            notifyListeners(subscriptionName);
        }
    }

    /** The subscription's queued, in-flight and unacknowledged push messages, in publish order. */
    private List<StoredMessage> unackedMessages(String subscriptionName) {
        List<QueuedMessage> unacked = new ArrayList<>();
        // The lease map is the lock for moving messages between queue and leases, so take it even when no pull
        // has created it yet; a first pull racing this copy then waits instead of hiding a message.
        ConcurrentHashMap<String, Lease> deliveredMap =
                delivered.computeIfAbsent(subscriptionName, k -> new ConcurrentHashMap<>());
        synchronized (deliveredMap) {
            ConcurrentLinkedDeque<QueuedMessage> queue = queues.get(subscriptionName);
            if (queue != null) { unacked.addAll(queue); }
            deliveredMap.values().forEach(lease -> unacked.add(lease.requeued()));
        }
        ConcurrentHashMap<StoredMessage, Integer> pushing = pendingPush.get(subscriptionName);
        if (pushing != null) {
            pushing.keySet().forEach(message -> unacked.add(new QueuedMessage(message, 0)));
        }
        unacked.sort(PUBLISH_ORDER);
        Map<String, StoredMessage> byId = new LinkedHashMap<>();
        unacked.forEach(queued -> byId.putIfAbsent(queued.message().getMessageId(), queued.message()));
        return List.copyOf(byId.values());
    }

    /** Appends a published message to the live backlog of every snapshot on its topic. Holds the topic lock. */
    private void appendToBacklogs(StoredTopic topic, StoredMessage message, Instant publishedAt) {
        dropExpiredBacklogs(publishedAt);
        backlogs.values().stream()
                .filter(backlog -> isOn(topic, backlog.topic, backlog.topicCreationId))
                .forEach(backlog -> backlog.messages.add(message));
    }

    /** Frees the messages of expired snapshots; runs on publish and with the periodic lease sweep. */
    private void dropExpiredBacklogs(Instant now) {
        backlogs.entrySet().removeIf(entry -> entry.getValue().expiry.isBefore(now));
    }

    Object topicLock(String topicName) {
        return topicLocks.computeIfAbsent(topicName, key -> new Object());
    }

    private Object subscriptionLock(String subscriptionName) {
        return subscriptionLocks[Math.floorMod(subscriptionName.hashCode(), subscriptionLocks.length)];
    }

    private Object snapshotLock(String snapshotName) {
        return snapshotLocks[Math.floorMod(snapshotName.hashCode(), snapshotLocks.length)];
    }

    private static Object[] lockStripes() {
        Object[] stripes = new Object[LOCK_STRIPES];
        Arrays.setAll(stripes, ignored -> new Object());
        return stripes;
    }

    private static Instant expiryOf(StoredSnapshot snapshot) {
        try {
            return Instant.parse(snapshot.getExpireTime());
        } catch (RuntimeException e) {
            return Instant.MAX;
        }
    }

    // deliveredMap iterates in ack id hash order; merge redelivered messages back into the queue in publish order.
    // A later nack must follow the messages an earlier nack already put back, not jump ahead of them.
    private static void requeueAtFront(ConcurrentLinkedDeque<QueuedMessage> queue, List<QueuedMessage> messages) {
        if (messages.isEmpty()) {
            return;
        }
        messages.sort(PUBLISH_ORDER);
        QueuedMessage newest = messages.getLast();
        List<QueuedMessage> prefix = new ArrayList<>();
        QueuedMessage head;
        while ((head = queue.peekFirst()) != null && PUBLISH_ORDER.compare(head, newest) < 0) {
            queue.pollFirst();
            prefix.add(head);
        }
        prefix.addAll(messages);
        prefix.sort(PUBLISH_ORDER);
        for (int i = prefix.size() - 1; i >= 0; i--) {
            queue.addFirst(prefix.get(i));
        }
    }

    private static final Comparator<QueuedMessage> PUBLISH_ORDER = Comparator
            .comparing((QueuedMessage q) -> publishInstant(q.message().getPublishTime()))
            .thenComparingLong(q -> messageIdOrder(q.message().getMessageId()));

    private static Instant publishInstant(String publishTime) {
        if (publishTime == null) {
            return Instant.MAX;
        }
        try {
            return Instant.parse(publishTime);
        } catch (DateTimeParseException e) {
            return Instant.MAX;
        }
    }

    private static long messageIdOrder(String messageId) {
        try {
            return Long.parseLong(messageId);
        } catch (NumberFormatException e) {
            // Ids come from messageIdCounter, so this only orders corrupt state; sort it last.
            return Long.MAX_VALUE;
        }
    }

    private static String describe(Timestamp time) {
        return time == null ? "none" : "seconds=" + time.getSeconds() + " nanos=" + time.getNanos();
    }

    private static boolean isBefore(String publishTime, Instant time) {
        if (publishTime == null) {
            return false;
        }
        try {
            return Instant.parse(publishTime).isBefore(time);
        } catch (DateTimeParseException e) {
            // publish() always stores Instant.toString(), so this only happens with corrupt state.
            // Keeping the message is the safe side: a seek must never lose data it can't date.
            LOG.warnf("seek: cannot parse publishTime=%s, keeping message: %s", publishTime, e.getMessage());
            return false;
        }
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    private static Timestamp parseTimestamp(String isoTime) {
        if (isoTime == null) return Timestamp.getDefaultInstance();
        try {
            Instant instant = Instant.parse(isoTime);
            return Timestamp.newBuilder()
                    .setSeconds(instant.getEpochSecond())
                    .setNanos(instant.getNano())
                    .build();
        } catch (Exception e) {
            return Timestamp.getDefaultInstance();
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static Map<String, String> emptyToNull(Map<String, String> value) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        return new LinkedHashMap<>(value);
    }

    private static Map<String, Object> emptyObjectMapToNull(Map<String, Object> value) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        return new LinkedHashMap<>(value);
    }

    static Map<String, Object> storedExpirationPolicy(ExpirationPolicy policy) {
        Map<String, Object> stored = new LinkedHashMap<>();
        if (policy.hasTtl()) {
            stored.put("ttl", Durations.toString(policy.getTtl()));
        }
        return stored;
    }

    // An empty expiration policy means "never expires", which differs from an absent one.
    private static Map<String, Object> copyOrNull(Map<String, Object> value) {
        return value == null ? null : new LinkedHashMap<>(value);
    }

    private static boolean masked(List<String> updateMaskPaths, String path) {
        return updateMaskPaths.stream()
                .map(PubSubService::jsonMaskToProtoMask)
                .anyMatch(mask -> mask.equals(path) || mask.startsWith(path + "."));
    }

    static List<String> protoMaskPaths(List<String> updateMaskPaths) {
        return updateMaskPaths == null ? List.of()
                : updateMaskPaths.stream().map(PubSubService::jsonMaskToProtoMask).toList();
    }

    static String jsonMaskToProtoMask(String path) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (Character.isUpperCase(c)) {
                out.append('_').append(Character.toLowerCase(c));
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }
}
