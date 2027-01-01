package io.floci.gcp.services.pubsub;

import com.google.pubsub.v1.CloudStorageConfig;

/**
 * What a Cloud Storage subscription needs from Cloud Storage, apart from {@link PubSubService}, which Cloud Storage
 * depends on.
 */
interface CloudStorageExportWriter {

    /** Accepts every bucket, for a service that has no Cloud Storage. */
    CloudStorageExportWriter NONE = new CloudStorageExportWriter() {
        @Override
        public void requireBucket(String bucket) {
        }

        @Override
        public CloudStorageConfig.State state() {
            return CloudStorageConfig.State.ACTIVE;
        }
    };

    /**
     * Refuses a bucket that does not exist. On an update it runs inside the subscription's lock, so it may read stores
     * and must take no Pub/Sub lock.
     */
    void requireBucket(String bucket);

    /** The state of every Cloud Storage subscription: ACTIVE, or PERMISSION_DENIED without Cloud Storage. */
    CloudStorageConfig.State state();
}
