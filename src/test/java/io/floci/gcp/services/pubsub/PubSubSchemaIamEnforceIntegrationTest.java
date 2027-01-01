package io.floci.gcp.services.pubsub;

import io.floci.gcp.testing.IamEnforceProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;

@QuarkusTest
@TestProfile(IamEnforceProfile.class)
class PubSubSchemaIamEnforceIntegrationTest extends PubSubSchemaIamEnforcementContract {
    @Override
    boolean enforced() {
        return true;
    }
}
