package io.floci.gcp.services.pubsub;

import com.google.pubsub.v1.BigQueryConfig;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.RequestScopes;
import io.floci.gcp.services.bigquery.BigQueryService;
import io.floci.gcp.services.bigquery.model.Table;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Optional;

/**
 * Reaches BigQuery for the subscriptions that export to it. The table can be in another project than the
 * request's, so every call runs as the table's project: its store is the one that holds the table.
 */
@ApplicationScoped
public class PubSubBigQueryWriter implements BigQueryExportWriter {

    static final String TABLE_NOT_FOUND = "The BigQuery table or dataset specified cannot be found.";

    private final BigQueryService bigquery;
    private final EmulatorConfig config;

    @Inject
    public PubSubBigQueryWriter(BigQueryService bigquery, EmulatorConfig config) {
        this.bigquery = bigquery;
        this.config = config;
    }

    @Override
    public BigQueryConfig.State validate(String subscription, BigQueryExportConfig exportConfig) {
        if (!config.services().bigquery().enabled()) {
            return BigQueryConfig.State.PERMISSION_DENIED;
        }
        BigQueryExportConfig.TableRef ref = exportConfig.tableRef();
        Table table;
        try {
            table = RequestScopes.callAs(ref.project(),
                    () -> bigquery.getTable(ref.project(), ref.dataset(), ref.table()));
        } catch (GcpException e) {
            if ("NOT_FOUND".equals(e.getGcpStatus())) {
                throw GcpException.notFound(TABLE_NOT_FOUND);
            }
            throw e;
        }
        String type = kind(table);
        if (type != null && !"TABLE".equals(type)) {
            throw GcpException.invalidArgument("The BigQuery table " + exportConfig.table() + " is a "
                    + type + ", not a table.");
        }
        Optional<String> mismatch = BigQueryMessageRows.incompatibility(table.getSchema(), exportConfig);
        if (mismatch.isPresent()) {
            throw GcpException.invalidArgument("The schema of BigQuery table " + exportConfig.table()
                    + " is not compatible with the subscription: " + mismatch.get());
        }
        return BigQueryConfig.State.ACTIVE;
    }

    /** A table made over REST with an external data configuration and no type is stored as a TABLE. */
    private static String kind(Table table) {
        if (table.getExtra().get("externalDataConfiguration") != null) {
            return "EXTERNAL";
        }
        return table.getType();
    }
}
