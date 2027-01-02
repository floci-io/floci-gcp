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
        public boolean hasBucket(String bucket) {
            return true;
        }

        @Override
        public void write(String bucket, String object, byte[] data) {
        }

        @Override
        public CloudStorageConfig.State state() {
            return CloudStorageConfig.State.ACTIVE;
        }
    };

    /**
     * Whether the bucket exists. Always true without Cloud Storage. An update calls this inside the subscription's
     * lock, so it may read stores and must take no Pub/Sub lock.
     */
    boolean hasBucket(String bucket);

    /** Stores a new object. It can publish a notification of the bucket, so the caller holds no Pub/Sub lock. */
    void write(String bucket, String object, byte[] data);

    /** The state of every Cloud Storage subscription: ACTIVE, or PERMISSION_DENIED without Cloud Storage. */
    CloudStorageConfig.State state();
}
