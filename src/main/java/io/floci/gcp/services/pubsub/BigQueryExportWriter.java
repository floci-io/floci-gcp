package io.floci.gcp.services.pubsub;

import com.google.pubsub.v1.BigQueryConfig;

/** What a BigQuery subscription needs from BigQuery, apart from {@link PubSubService}, which BigQuery depends on. */
interface BigQueryExportWriter {

    /** Accepts every config, for a service that has no BigQuery. */
    BigQueryExportWriter NONE = (subscription, config) -> BigQueryConfig.State.ACTIVE;

    /**
     * Checks the table a subscription would write to, and returns the state the config starts in: ACTIVE, or
     * PERMISSION_DENIED when there is no BigQuery to write to. Throws NOT_FOUND for a missing table or dataset and
     * INVALID_ARGUMENT for a schema the config does not fit. On an update it runs inside the subscription's lock, so
     * it may read stores and must take no Pub/Sub lock.
     */
    BigQueryConfig.State validate(String subscription, BigQueryExportConfig config);
}
