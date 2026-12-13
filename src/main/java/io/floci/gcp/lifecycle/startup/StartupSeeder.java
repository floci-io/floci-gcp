package io.floci.gcp.lifecycle.startup;

import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.ProjectRegistry;
import io.floci.gcp.services.gcs.GcsService;
import io.floci.gcp.services.pubsub.PubSubService;
import io.grpc.Status;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

@ApplicationScoped
public class StartupSeeder {

    private static final Logger LOG = Logger.getLogger(StartupSeeder.class);

    private final EmulatorConfig config;
    private final ProjectRegistry projects;
    private final Instance<GcsService> gcs;
    private final Instance<PubSubService> pubsub;

    @Inject
    public StartupSeeder(EmulatorConfig config, ProjectRegistry projects,
                         Instance<GcsService> gcs, Instance<PubSubService> pubsub) {
        this.config = config;
        this.projects = projects;
        this.gcs = gcs;
        this.pubsub = pubsub;
    }

    public void seed() {
        Path path = Path.of(config.startupConfigPath());
        StartupResources resources = StartupResources.read(path, config.defaultProjectId());
        for (StartupResources.Bucket bucket : resources.buckets()) {
            String project = observe(path, bucket.project());
            create(path, "gs://" + bucket.name(), () -> gcs.get().createBucket(
                    bucket.name(), project, config.effectiveBaseUrl(), bucketBody(bucket)));
        }
        for (StartupResources.Topic topic : resources.topics()) {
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
