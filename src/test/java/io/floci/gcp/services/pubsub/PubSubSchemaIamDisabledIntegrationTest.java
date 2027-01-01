package io.floci.gcp.services.pubsub;

import io.quarkus.test.junit.QuarkusTest;

@QuarkusTest
class PubSubSchemaIamDisabledIntegrationTest extends PubSubSchemaIamEnforcementContract {
    @Override
    boolean enforced() {
        return false;
    }
}
