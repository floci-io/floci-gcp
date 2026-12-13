package io.floci.gcp.lifecycle.startup;

import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.ProjectNumbers;
import io.floci.gcp.core.common.ProjectRegistry;
import io.floci.gcp.core.common.ServiceRegistry;
import io.floci.gcp.services.gcs.GcsService;
import io.floci.gcp.services.pubsub.PubSubService;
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
import java.util.Set;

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
        Path path = Path.of(config.startupConfigPath());
        StartupResources resources = StartupResources.read(path, config.defaultProjectId());
        List<StartupResources.Bucket> buckets = enabledBuckets(path, resources);
        List<StartupResources.Topic> topics = enabledTopics(path, resources);
        validateCanonicalPubSubResources(path, buckets, topics);
        for (StartupResources.Bucket bucket : buckets) {
            String project = observe(path, bucket.project());
            create(path, "gs://" + bucket.name(), () -> gcs.get().createBucket(
                    bucket.name(), project, config.effectiveBaseUrl(), bucketBody(bucket)));
        }
        for (StartupResources.Topic topic : topics) {
            observe(path, topic.project());
            String name = projects.canonicalResourceName(topic.name());
            create(path, name, () -> pubsub.get().createTopic(name, topic.labels(), null));
            for (StartupResources.Subscription sub : topic.subscriptions()) {
                String subscription = projects.canonicalResourceName(sub.name());
                create(path, subscription, () -> pubsub.get().createSubscription(
                        subscription, name, sub.ackDeadlineSeconds(), sub.labels(), false,
                        sub.messageRetentionDuration(), null, null, null, null, null, null, 0, false, false));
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

    private void validateCanonicalPubSubResources(Path path, List<StartupResources.Bucket> buckets,
                                                  List<StartupResources.Topic> topics) {
        if (topics.isEmpty()) {
            return;
        }
        Map<String, String> implicitNumbers = implicitProjectNumbers(buckets, topics);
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

    private String canonicalPubSubName(String resource, Map<String, String> implicitNumbers) {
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

    private static void create(Path path, String resource, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException e) {
            if (e instanceof GcpException error && error.getGrpcCode() == Status.Code.ALREADY_EXISTS) {
                LOG.infof("Skipping existing resource %s from %s", resource, path);
                return;
            }
            throw new IllegalStateException("Cannot create " + resource + " from " + path + ": " + e.getMessage(), e);
        }
    }
}
