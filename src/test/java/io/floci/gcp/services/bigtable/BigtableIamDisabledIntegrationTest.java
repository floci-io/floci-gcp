package io.floci.gcp.services.bigtable;

import io.quarkus.test.junit.QuarkusTest;

@QuarkusTest
class BigtableIamDisabledIntegrationTest extends BigtableIamEnforcementContract {
    @Override
    boolean enforced() {
        return false;
    }
}
