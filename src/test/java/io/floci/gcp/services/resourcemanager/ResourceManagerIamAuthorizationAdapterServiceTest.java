package io.floci.gcp.services.resourcemanager;

import io.floci.gcp.services.iam.IamResource;
import io.floci.gcp.services.iam.authorization.IamOperation;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ResourceManagerIamAuthorizationAdapterServiceTest {

    private final ResourceManagerIamAuthorizationAdapter adapter = new ResourceManagerIamAuthorizationAdapter();

    @Test
    void domainScopedProjectNamesKeepTheirProject() {
        String project = "projects/example.com:p";

        IamResource get = adapter.checks(new IamOperation("GetProject", project)).getFirst().resource();

        assertEquals(project, get.name());
        assertEquals(project, get.policyResource());
    }
}
