package io.floci.gcp.core.common;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ProjectNumberPathFilterTest {

    private static final Function<String, Optional<String>> KNOWN =
            number -> Optional.ofNullable(Map.of("123456789012", "my-project").get(number));

    @Test
    void aKnownNumberAfterTheApiPrefixBecomesTheId() {
        assertEquals("/v1/projects/my-project/secrets/s",
                ProjectNumberPathFilter.canonicalPath("/v1/projects/123456789012/secrets/s", KNOWN));
        assertEquals("/v1/projects/my-project",
                ProjectNumberPathFilter.canonicalPath("/v1/projects/123456789012", KNOWN));
        assertEquals("/v3/projects/my-project/timeSeries",
                ProjectNumberPathFilter.canonicalPath("/v3/projects/123456789012/timeSeries", KNOWN));
        assertEquals("/storage/v1/projects/my-project/hmacKeys",
                ProjectNumberPathFilter.canonicalPath("/storage/v1/projects/123456789012/hmacKeys", KNOWN));
        assertEquals("/storage/v1/projects/my-project/serviceAccount",
                ProjectNumberPathFilter.canonicalPath("/storage/v1/projects/123456789012/serviceAccount", KNOWN));
        assertEquals("/dns/v1/projects/my-project/managedZones/z/rrsets",
                ProjectNumberPathFilter.canonicalPath("/dns/v1/projects/123456789012/managedZones/z/rrsets", KNOWN));
        assertEquals("/run/v2/projects/my-project/locations/l/services/s",
                ProjectNumberPathFilter.canonicalPath("/run/v2/projects/123456789012/locations/l/services/s", KNOWN));
        assertEquals("/v1alpha/projects/my-project/locations/l/servers",
                ProjectNumberPathFilter.canonicalPath("/v1alpha/projects/123456789012/locations/l/servers", KNOWN));
        assertEquals("/v1alpha/projects/my-project/locations/l/operations/o",
                ProjectNumberPathFilter.canonicalPath("/v1alpha/projects/123456789012/locations/l/operations/o", KNOWN));
        assertEquals("/upload/bigquery/v2/projects/my-project/jobs",
                ProjectNumberPathFilter.canonicalPath("/upload/bigquery/v2/projects/123456789012/jobs", KNOWN));
        assertEquals("/compute/v1/projects/my-project/zones/z/instances",
                ProjectNumberPathFilter.canonicalPath("/compute/v1/projects/123456789012/zones/z/instances", KNOWN));
        assertEquals("/upload/bigquery/v2/projects/my-project/jobs",
                ProjectNumberPathFilter.canonicalPath("/upload/bigquery/v2/projects/123456789012/jobs", KNOWN));
        assertEquals("/_floci/bigquery/projects/my-project/x",
                ProjectNumberPathFilter.canonicalPath("/_floci/bigquery/projects/123456789012/x", KNOWN));
    }

    @Test
    void aCustomMethodSuffixIsKept() {
        assertEquals("/v1/projects/my-project:getIamPolicy",
                ProjectNumberPathFilter.canonicalPath("/v1/projects/123456789012:getIamPolicy", KNOWN));
        assertEquals("/v1/projects/my-project/secrets/s:addVersion",
                ProjectNumberPathFilter.canonicalPath("/v1/projects/123456789012/secrets/s:addVersion", KNOWN));
    }

    @Test
    void anUnknownNumberAnIdOrALongerDigitRunIsLeftAlone() {
        assertNull(ProjectNumberPathFilter.canonicalPath("/v1/projects/999999999999/secrets/s", KNOWN));
        assertNull(ProjectNumberPathFilter.canonicalPath("/v1/projects/my-project/secrets/s", KNOWN));
        assertNull(ProjectNumberPathFilter.canonicalPath("/v1/projects/123456789012x/secrets/s", KNOWN));
        assertNull(ProjectNumberPathFilter.canonicalPath("/health", KNOWN));
    }

    @Test
    void onlyTheProjectRightAfterTheApiPrefixIsRead() {
        assertNull(ProjectNumberPathFilter.canonicalPath(
                "/v1/projects/other/secrets/projects/123456789012", KNOWN));
        assertEquals("/v1/projects/my-project/sinks/projects/123456789012",
                ProjectNumberPathFilter.canonicalPath("/v1/projects/123456789012/sinks/projects/123456789012", KNOWN));
    }

    @Test
    void gcsXmlObjectPathsThatImitateAnApiPathAreLeftAlone() {
        assertNull(ProjectNumberPathFilter.canonicalPath("/my-bucket/v1/projects/123456789012/file", KNOWN));
        assertNull(ProjectNumberPathFilter.canonicalPath("/projects/123456789012/file", KNOWN));
        assertNull(ProjectNumberPathFilter.canonicalPath("/my-bucket/storage/v1/projects/123456789012", KNOWN));
        assertNull(ProjectNumberPathFilter.canonicalPath("/storage/v1/projects/123456789012/file", KNOWN));
        assertNull(ProjectNumberPathFilter.canonicalPath("/upload/v1/projects/123456789012/file", KNOWN));
        assertNull(ProjectNumberPathFilter.canonicalPath("/compute/v2/projects/123456789012/file", KNOWN));
        assertNull(ProjectNumberPathFilter.canonicalPath("/v100/projects/123456789012/file", KNOWN));
        assertNull(ProjectNumberPathFilter.canonicalPath("/run/v2/projects/123456789012/x", KNOWN));
        assertNull(ProjectNumberPathFilter.canonicalPath("/dns/v1/projects/123456789012/x", KNOWN));
        assertNull(ProjectNumberPathFilter.canonicalPath("/upload/bigquery/v2/projects/123456789012/x", KNOWN));
        assertNull(ProjectNumberPathFilter.canonicalPath("/v1alpha/projects/123456789012/file", KNOWN));
    }

    @Test
    void aPercentEncodedNumberIsReadAsItsDigits() {
        assertEquals("/v1/projects/my-project/secrets/s",
                ProjectNumberPathFilter.canonicalPath("/v1/projects/%31%32%33456789012/secrets/s", KNOWN));
    }

    @Test
    void serviceUsageKeepsTheNumberItNamesTheConsumerBy() {
        assertNull(ProjectNumberPathFilter.canonicalPath("/v1/projects/123456789012/services/compute.googleapis.com", KNOWN));
        assertNull(ProjectNumberPathFilter.canonicalPath("/v1/projects/123456789012/services:batchEnable", KNOWN));
        assertNull(ProjectNumberPathFilter.canonicalPath("/v1/projects/123456789012/services", KNOWN));
        assertNull(ProjectNumberPathFilter.canonicalPath(
                "/v1beta1/projects/123456789012/services/run.googleapis.com:generateServiceIdentity", KNOWN));
        assertEquals("/v1/projects/my-project/serviceAccounts/a",
                ProjectNumberPathFilter.canonicalPath("/v1/projects/123456789012/serviceAccounts/a", KNOWN));
    }
}
