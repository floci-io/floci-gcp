package io.floci.gcp.lifecycle;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LegacyPrefixDeprecationFilterTest {

    @Test
    void warnsOncePerLegacyPath() {
        LegacyPrefixDeprecationFilter filter = new LegacyPrefixDeprecationFilter();

        assertTrue(filter.shouldWarn("/_floci-gcp/health"));
        assertFalse(filter.shouldWarn("/_floci-gcp/health"));
        assertTrue(filter.shouldWarn("/_floci-gcp/state/reset"));
        assertFalse(filter.shouldWarn("/_floci-gcp/state/reset"));
    }

    @Test
    void neverWarnsForTheCanonicalPrefixOtherRoutesOrThePersistedGkeWebhook() {
        LegacyPrefixDeprecationFilter filter = new LegacyPrefixDeprecationFilter();

        assertFalse(filter.shouldWarn("/_floci/health"));
        assertFalse(filter.shouldWarn("/health"));
        assertFalse(filter.shouldWarn("/_floci-gcpx/health"));
        assertFalse(filter.shouldWarn("/_floci-gcp/gke/token-webhook"));
        assertFalse(filter.shouldWarn(null));
    }

    @Test
    void messageNamesTheFlociReplacement() {
        assertEquals("/_floci/health", LegacyPrefixDeprecationFilter.replacement("/_floci-gcp/health"));
        assertEquals("/_floci/bigquery/projects/p/load-files/f",
                LegacyPrefixDeprecationFilter.replacement("/_floci-gcp/bigquery/projects/p/load-files/f"));
        assertEquals("Deprecated path /_floci-gcp/tls-cert called; use /_floci/tls-cert instead. "
                        + "The /_floci-gcp prefix will be removed in a future release.",
                LegacyPrefixDeprecationFilter.message("/_floci-gcp/tls-cert"));
    }

    @Test
    void stopsTrackingNewPathsAtTheBound() {
        LegacyPrefixDeprecationFilter filter = new LegacyPrefixDeprecationFilter();
        for (int i = 0; i < LegacyPrefixDeprecationFilter.MAX_TRACKED_PATHS; i++) {
            assertTrue(filter.shouldWarn("/_floci-gcp/x" + i));
        }
        assertFalse(filter.shouldWarn("/_floci-gcp/one-too-many"));
    }
}
