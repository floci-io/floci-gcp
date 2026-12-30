package io.floci.gcp.services.bigtable;

import io.floci.gcp.testing.IamEnforceProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;

@QuarkusTest
@TestProfile(IamEnforceProfile.class)
class BigtableIamEnforceIntegrationTest extends BigtableIamEnforcementContract {
    @Override
    boolean enforced() {
        return true;
    }
}
