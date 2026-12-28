package io.floci.gcp.lifecycle.startup;

import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.ProjectNumbers;
import io.floci.gcp.core.common.ProjectRecord;
import io.floci.gcp.core.common.ProjectRegistry;
import io.floci.gcp.core.common.ServiceRegistry;
import io.floci.gcp.services.gcs.GcsService;
import io.floci.gcp.services.gcs.model.GcsBucket;
import io.floci.gcp.services.pubsub.PubSubService;
import io.floci.gcp.services.pubsub.model.StoredSubscription;
import io.floci.gcp.services.pubsub.model.StoredTopic;
import io.grpc.Status;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

@ApplicationScoped
public class StartupSeeder {

    private static final Logger LOG = Logger.getLogger(StartupSeeder.class);

    private final EmulatorConfig config;
    private final ProjectRegistry projects;
    private final ServiceRegistry services;
    private final Instance<GcsService> gcs;
    private final Instance<PubSubService> pubsub;

    @Inject
    public StartupSeeder(EmulatorConfig config, ProjectRegistry projects, ServiceRegistry services,
                         Instance<GcsService> gcs, Instance<PubSubService> pubsub) {
        this.config = config;
        this.projects = projects;
        this.services = services;
        this.gcs = gcs;
        this.pubsub = pubsub;
    }

    public void seed() {
        seed(Path.of(config.startupConfigPath()));
    }

    void seed(Path path) {
        StartupResources resources = StartupResources.read(path, config.defaultProjectId());
        List<StartupResources.Bucket> buckets = enabledBuckets(path, resources);
        List<StartupResources.Topic> topics = enabledTopics(path, resources);
        if (buckets.isEmpty() && topics.isEmpty()) {
            return;
        }
        Map<String, String> implicitNumbers = implicitProjectNumbers(buckets, topics);
        validateCanonicalPubSubResources(path, topics, implicitNumbers);
        validateStrictProjects(path, buckets, topics);
        Set<String> existingBuckets = validateExistingBuckets(path, buckets, implicitNumbers);
        validatePubSubNames(path, topics, implicitNumbers);
        Set<String> existingSubscriptions = validateExistingSubscriptions(path, topics, implicitNumbers);

        for (StartupResources.Bucket bucket : buckets) {
            String declaredProject = canonicalProject(bucket.project(), implicitNumbers);
            String project = observe(path, declaredProject);
            String resource = "gs://" + bucket.name();
            if (existingBuckets.contains(bucket.name())) {
                LOG.infof("Skipping existing resource %s from %s", resource, path);
                continue;
            }
            create(path, resource,
                    () -> gcs.get().createBucket(
                            bucket.name(), project, config.effectiveBaseUrl(), bucketBody(bucket)),
                    error -> verifyExistingBucketAfterAlreadyExists(
                            path, bucket.name(), project, implicitNumbers, error));
        }
        for (StartupResources.Topic topic : topics) {
            String declaredProject = canonicalProject(topic.project(), implicitNumbers);
            observe(path, declaredProject);
            String topicName = canonicalPubSubName(topic.name(), implicitNumbers);
            if (findTopic(path, topicName).isPresent()) {
                LOG.infof("Skipping existing resource %s from %s", topicName, path);
            } else {
                create(path, topicName,
                        () -> pubsub.get().createTopic(topicName, topic.labels(), null),
                        error -> LOG.infof("Skipping existing resource %s from %s", topicName, path));
            }
            for (StartupResources.Subscription sub : topic.subscriptions()) {
                String subscriptionName = canonicalPubSubName(sub.name(), implicitNumbers);
                if (existingSubscriptions.contains(subscriptionName)) {
                    LOG.infof("Skipping existing resource %s from %s", subscriptionName, path);
                    continue;
                }
                create(path, subscriptionName,
                        () -> pubsub.get().createSubscription(
                                subscriptionName, topicName, sub.ackDeadlineSeconds(), sub.labels(), false,
                                sub.messageRetentionDuration(), null, null, null, null, null, null, 0, false, false),
                        error -> verifyExistingSubscriptionAfterAlreadyExists(
                                path, subscriptionName, topicName, implicitNumbers, error));
            }
        }
    }

    private List<StartupResources.Bucket> enabledBuckets(Path path, StartupResources resources) {
        if (resources.buckets().isEmpty()) {
            return List.of();
        }
        if (!services.isEnabled("gcs")) {
            LOG.infof("Skipping %d GCS bucket(s) from %s because gcs is disabled",
                    resources.buckets().size(), path);
            return List.of();
        }
        return resources.buckets();
    }

    private List<StartupResources.Topic> enabledTopics(Path path, StartupResources resources) {
        if (resources.topics().isEmpty()) {
            return List.of();
        }
        if (!services.isEnabled("pubsub")) {
            LOG.infof("Skipping %d Pub/Sub topic(s) from %s because pubsub is disabled",
                    resources.topics().size(), path);
            return List.of();
        }
        return resources.topics();
    }

    private void validateCanonicalPubSubResources(Path path, List<StartupResources.Topic> topics,
                                                  Map<String, String> implicitNumbers) {
        if (topics.isEmpty()) {
            return;
        }
        Set<String> pubsubNames = new HashSet<>();
        for (StartupResources.Topic topic : topics) {
            String topicName = canonicalPubSubName(topic.name(), implicitNumbers);
            if (!pubsubNames.add(topicName)) {
                throw new IllegalStateException("Startup file " + path + " declares duplicate resource " + topicName);
            }
            for (StartupResources.Subscription sub : topic.subscriptions()) {
                String subName = canonicalPubSubName(sub.name(), implicitNumbers);
                if (!pubsubNames.add(subName)) {
                    throw new IllegalStateException("Startup file " + path + " declares duplicate resource " + subName);
                }
            }
        }
    }

    private void validatePubSubNames(Path path, List<StartupResources.Topic> topics,
                                     Map<String, String> implicitNumbers) {
        for (StartupResources.Topic topic : topics) {
            requirePubSubName(path, canonicalPubSubName(topic.name(), implicitNumbers),
                    pubsub.get()::requireTopicName);
            for (StartupResources.Subscription sub : topic.subscriptions()) {
                requirePubSubName(path, canonicalPubSubName(sub.name(), implicitNumbers),
                        pubsub.get()::requireSubscriptionName);
            }
        }
    }

    private static void requirePubSubName(Path path, String name, Consumer<String> check) {
        try {
            check.accept(name);
        } catch (GcpException e) {
            throw new IllegalStateException("Startup file " + path + " declares " + name + ": " + e.getMessage(), e);
        }
    }

    private void validateStrictProjects(Path path, List<StartupResources.Bucket> buckets,
                                        List<StartupResources.Topic> topics) {
        if (!projects.strict()) {
            return;
        }
        for (StartupResources.Bucket bucket : buckets) {
            requireKnownStrictProject(path, bucket.project());
        }
        for (StartupResources.Topic topic : topics) {
            requireKnownStrictProject(path, topic.project());
        }
    }

    private void requireKnownStrictProject(Path path, String project) {
        if (projects.find(project).isEmpty()) {
            throw new IllegalStateException("Startup file " + path + " references unknown project " + project
                    + " in strict project mode",
                    GcpException.permissionDenied(ProjectRegistry.PERMISSION_DENIED_MESSAGE));
        }
    }

    private Set<String> validateExistingBuckets(Path path, List<StartupResources.Bucket> buckets,
                                                Map<String, String> implicitNumbers) {
        if (buckets.isEmpty() || gcs == null) {
            return Set.of();
        }
        Set<String> existingNames = new HashSet<>();
        for (StartupResources.Bucket bucket : buckets) {
            Optional<GcsBucket> existing = findBucket(path, bucket.name());
            if (existing.isPresent()) {
                String declaredProject = canonicalProject(bucket.project(), implicitNumbers);
                verifyBucketOwner(path, bucket.name(), declaredProject, existing.get(), implicitNumbers);
                existingNames.add(bucket.name());
            }
        }
        return existingNames;
    }

    private Set<String> validateExistingSubscriptions(Path path, List<StartupResources.Topic> topics,
                                                      Map<String, String> implicitNumbers) {
        if (topics.isEmpty() || pubsub == null) {
            return Set.of();
        }
        Set<String> existingNames = new HashSet<>();
        for (StartupResources.Topic topic : topics) {
            String declaredTopic = canonicalPubSubName(topic.name(), implicitNumbers);
            for (StartupResources.Subscription sub : topic.subscriptions()) {
                String subscriptionName = canonicalPubSubName(sub.name(), implicitNumbers);
                Optional<StoredSubscription> existing = findSubscription(path, subscriptionName);
                if (existing.isPresent()) {
                    verifySubscriptionTopic(path, subscriptionName, declaredTopic, existing.get(), implicitNumbers);
                    existingNames.add(subscriptionName);
                }
            }
        }
        return existingNames;
    }

    private void verifyBucketOwner(Path path, String bucketName, String declaredProject,
                                   GcsBucket existing, Map<String, String> implicitNumbers) {
        String existingProject = canonicalProject(existingBucketProject(existing), implicitNumbers);
        if (!sameProject(declaredProject, existingProject)) {
            throw new IllegalStateException("Startup file " + path + " declares bucket gs://" + bucketName
                    + " in project " + declaredProject + ", but it already exists in project " + existingProject);
        }
    }

    private void verifySubscriptionTopic(Path path, String subscriptionName, String declaredTopic,
                                         StoredSubscription existing, Map<String, String> implicitNumbers) {
        if (existing.isDetached()) {
            throw new IllegalStateException("Startup file " + path + " declares subscription " + subscriptionName
                    + " for topic " + declaredTopic + ", but the existing subscription is detached");
        }
        if (PubSubService.DELETED_TOPIC.equals(pubsub.get().servedTopic(existing))) {
            throw new IllegalStateException("Startup file " + path + " declares subscription " + subscriptionName
                    + " for topic " + declaredTopic + ", but the topic of the existing subscription was deleted");
        }
        String existingTopic = canonicalPubSubName(existing.getTopic(), implicitNumbers);
        if (!sameTopic(declaredTopic, existingTopic)) {
            throw new IllegalStateException("Startup file " + path + " declares subscription " + subscriptionName
                    + " for topic " + declaredTopic + ", but it already exists for topic " + existingTopic);
        }
    }

    private void verifyExistingBucketAfterAlreadyExists(Path path, String bucketName, String declaredProject,
                                                        Map<String, String> implicitNumbers, GcpException error) {
        Optional<GcsBucket> existing = findBucket(path, bucketName);
        if (existing.isEmpty()) {
            throw new IllegalStateException("Cannot verify existing resource gs://" + bucketName + " from " + path
                    + ": " + error.getMessage(), error);
        }
        verifyBucketOwner(path, bucketName, declaredProject, existing.get(), implicitNumbers);
        LOG.infof("Skipping existing resource gs://%s from %s", bucketName, path);
    }

    private void verifyExistingSubscriptionAfterAlreadyExists(Path path, String subscriptionName, String declaredTopic,
                                                              Map<String, String> implicitNumbers, GcpException error) {
        Optional<StoredSubscription> existing = findSubscription(path, subscriptionName);
        if (existing.isEmpty()) {
            throw new IllegalStateException("Cannot verify existing resource " + subscriptionName + " from " + path
                    + ": " + error.getMessage(), error);
        }
        verifySubscriptionTopic(path, subscriptionName, declaredTopic, existing.get(), implicitNumbers);
        LOG.infof("Skipping existing resource %s from %s", subscriptionName, path);
    }

    private Optional<GcsBucket> findBucket(Path path, String name) {
        try {
            return Optional.ofNullable(gcs.get().getBucket(name));
        } catch (RuntimeException e) {
            if (e instanceof GcpException error && error.getGrpcCode() == Status.Code.NOT_FOUND) {
                return Optional.empty();
            }
            throw new IllegalStateException("Cannot inspect gs://" + name + " from " + path + ": " + e.getMessage(), e);
        }
    }

    private Optional<StoredTopic> findTopic(Path path, String name) {
        try {
            return Optional.ofNullable(pubsub.get().getTopic(name));
        } catch (RuntimeException e) {
            if (e instanceof GcpException error && error.getGrpcCode() == Status.Code.NOT_FOUND) {
                return Optional.empty();
            }
            throw new IllegalStateException("Cannot inspect " + name + " from " + path + ": " + e.getMessage(), e);
        }
    }

    private Optional<StoredSubscription> findSubscription(Path path, String name) {
        try {
            return Optional.ofNullable(pubsub.get().getSubscription(name));
        } catch (RuntimeException e) {
            if (e instanceof GcpException error && error.getGrpcCode() == Status.Code.NOT_FOUND) {
                return Optional.empty();
            }
            throw new IllegalStateException("Cannot inspect " + name + " from " + path + ": " + e.getMessage(), e);
        }
    }

    private String existingBucketProject(GcsBucket bucket) {
        if (bucket.getProjectId() != null && !bucket.getProjectId().isBlank()) {
            return bucket.getProjectId();
        }
        if (bucket.getProjectNumber() != null && !bucket.getProjectNumber().isBlank()) {
            return bucket.getProjectNumber();
        }
        return config.defaultProjectId();
    }

    private Map<String, String> implicitProjectNumbers(List<StartupResources.Bucket> buckets,
                                                       List<StartupResources.Topic> topics) {
        if (projects.strict()) {
            return Map.of();
        }
        Map<String, String> numbers = new HashMap<>();
        for (StartupResources.Bucket bucket : buckets) {
            recordImplicitProjectNumber(numbers, bucket.project());
        }
        for (StartupResources.Topic topic : topics) {
            recordImplicitProjectNumber(numbers, topic.project());
        }
        return numbers;
    }

    private void recordImplicitProjectNumber(Map<String, String> numbers, String project) {
        if (!ProjectRegistry.isNumber(project) && projects.find(project).isEmpty()) {
            numbers.putIfAbsent(ProjectNumbers.of(project), project);
        }
    }

    private String canonicalProject(String project, Map<String, String> implicitNumbers) {
        if (project == null || project.isBlank()) {
            return project;
        }
        Optional<ProjectRecord> found = projects.find(project);
        if (found.isPresent()) {
            return found.get().getProjectId();
        }
        if (ProjectRegistry.isNumber(project)) {
            String resolved = implicitNumbers.get(project);
            if (resolved != null) {
                return resolved;
            }
        }
        return project;
    }

    private String canonicalPubSubName(String resource, Map<String, String> implicitNumbers) {
        if (resource == null) {
            return null;
        }
        String canonical = projects.canonicalResourceName(resource);
        if (canonical == null) {
            canonical = resource;
        }
        if (implicitNumbers.isEmpty() || !canonical.startsWith("projects/")) {
            return canonical;
        }
        int slash = canonical.indexOf('/', "projects/".length());
        if (slash < 0) {
            return canonical;
        }
        String project = canonical.substring("projects/".length(), slash);
        String resolved = implicitNumbers.get(project);
        return resolved == null ? canonical : "projects/" + resolved + canonical.substring(slash);
    }

    private boolean sameProject(String left, String right) {
        if (Objects.equals(left, right)) {
            return true;
        }
        if (left == null || right == null) {
            return false;
        }
        if (ProjectRegistry.isNumber(left) && !ProjectRegistry.isNumber(right)
                && projects.find(left).isEmpty() && projects.find(right).isEmpty()) {
            return left.equals(ProjectNumbers.of(right));
        }
        if (ProjectRegistry.isNumber(right) && !ProjectRegistry.isNumber(left)
                && projects.find(right).isEmpty() && projects.find(left).isEmpty()) {
            return right.equals(ProjectNumbers.of(left));
        }
        return false;
    }

    private boolean sameTopic(String declaredTopic, String existingTopic) {
        if (Objects.equals(declaredTopic, existingTopic)) {
            return true;
        }
        String[] declaredParts = topicParts(declaredTopic);
        String[] existingParts = topicParts(existingTopic);
        return declaredParts != null && existingParts != null
                && declaredParts[3].equals(existingParts[3])
                && sameProject(declaredParts[1], existingParts[1]);
    }

    private static String[] topicParts(String resource) {
        if (resource == null) {
            return null;
        }
        String[] parts = resource.split("/", -1);
        if (parts.length != 4 || !"projects".equals(parts[0]) || !"topics".equals(parts[2])
                || parts[1].isEmpty() || parts[3].isEmpty()) {
            return null;
        }
        return parts;
    }

    private String observe(Path path, String project) {
        try {
            return projects.observe(project);
        } catch (GcpException e) {
            throw new IllegalStateException("Startup file " + path + " references unknown project " + project
                    + " in strict project mode", e);
        }
    }

    private static Map<String, Object> bucketBody(StartupResources.Bucket bucket) {
        Map<String, Object> body = new HashMap<>();
        if (!bucket.labels().isEmpty()) {
            body.put("labels", bucket.labels());
        }
        if (bucket.location() != null) {
            body.put("location", bucket.location());
        }
        if (bucket.storageClass() != null) {
            body.put("storageClass", bucket.storageClass());
        }
        return body;
    }

    private static void create(Path path, String resource, Runnable action, Consumer<GcpException> onAlreadyExists) {
        try {
            action.run();
        } catch (RuntimeException e) {
            if (e instanceof GcpException error && error.getGrpcCode() == Status.Code.ALREADY_EXISTS) {
                onAlreadyExists.accept(error);
                return;
            }
            throw new IllegalStateException("Cannot create " + resource + " from " + path + ": " + e.getMessage(), e);
        }
    }
}
