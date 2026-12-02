package io.floci.gcp.services.bigquery;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.ws.rs.Path;

/**
 * {@link BigQueryInternalController}'s routes under the deprecated {@code /_floci-gcp/bigquery} prefix.
 * floci-gcp itself builds callback URLs on {@code /_floci/bigquery}; this alias answers until the
 * {@code /_floci-gcp} prefix is removed.
 */
@Singleton // a normal scope would need a no-args constructor the superclass cannot give its client proxy
@Path("/_floci-gcp/bigquery")
public class LegacyBigQueryInternalController extends BigQueryInternalController {

    @Inject
    public LegacyBigQueryInternalController(BigQueryService service, BigQueryLoadFiles loadFiles, ObjectMapper mapper) {
        super(service, loadFiles, mapper);
    }
}
