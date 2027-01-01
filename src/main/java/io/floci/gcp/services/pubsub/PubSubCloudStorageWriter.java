package io.floci.gcp.services.pubsub;

import com.google.pubsub.v1.CloudStorageConfig;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.gcs.GcsService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/** Reaches Cloud Storage for the subscriptions that export to it. A bucket name belongs to no project. */
@ApplicationScoped
public class PubSubCloudStorageWriter implements CloudStorageExportWriter {

    private final GcsService storage;
    private final EmulatorConfig config;

    @Inject
    public PubSubCloudStorageWriter(GcsService storage, EmulatorConfig config) {
        this.storage = storage;
        this.config = config;
    }

    @Override
    public void requireBucket(String bucket) {
        if (!config.services().gcs().enabled()) {
            return;
        }
        try {
            storage.getBucket(bucket);
        } catch (GcpException e) {
            if ("NOT_FOUND".equals(e.getGcpStatus())) {
                throw GcpException.permissionDenied("Caller does not have permission storage.objects.create on Cloud"
                        + " Storage bucket " + bucket + ", or the bucket does not exist.");
            }
            throw e;
        }
    }

    @Override
    public CloudStorageConfig.State state() {
        return config.services().gcs().enabled()
                ? CloudStorageConfig.State.ACTIVE : CloudStorageConfig.State.PERMISSION_DENIED;
    }
}
