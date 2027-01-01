package io.floci.gcp.services.pubsub;

import com.google.pubsub.v1.CloudStorageConfig;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.gcs.GcsService;
import io.floci.gcp.services.gcs.model.GcsObjectPreconditions;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/** Reaches Cloud Storage for the subscriptions that export to it. A bucket name belongs to no project. */
@ApplicationScoped
public class PubSubCloudStorageWriter implements CloudStorageExportWriter {

    // So that a file never replaces another one.
    private static final GcsObjectPreconditions NEW_OBJECT = new GcsObjectPreconditions(0L, null, null, null);

    private final GcsService storage;
    private final EmulatorConfig config;

    @Inject
    public PubSubCloudStorageWriter(GcsService storage, EmulatorConfig config) {
        this.storage = storage;
        this.config = config;
    }

    @Override
    public boolean hasBucket(String bucket) {
        if (!config.services().gcs().enabled()) {
            return true;
        }
        try {
            storage.getBucket(bucket);
            return true;
        } catch (GcpException e) {
            if ("NOT_FOUND".equals(e.getGcpStatus())) {
                return false;
            }
            throw e;
        }
    }

    @Override
    public void write(String bucket, String object, byte[] data) {
        storage.putObject(bucket, object, "application/octet-stream", data, NEW_OBJECT,
                config.effectiveBaseUrl(), null);
    }

    @Override
    public CloudStorageConfig.State state() {
        return config.services().gcs().enabled()
                ? CloudStorageConfig.State.ACTIVE : CloudStorageConfig.State.PERMISSION_DENIED;
    }
}
