package io.floci.gcp.services.resourcemanager;

import io.floci.core.storage.InMemoryStorage;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.ProjectRecord;
import io.floci.gcp.core.common.ProjectRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ResourceManagerOrgPolicyServiceTest {

    private static final String SKIP_NETWORK = "constraints/compute.skipDefaultNetworkCreation";
    private static final String SERIAL_PORT = "constraints/compute.disableSerialPortAccess";

    private ResourceManagerOrgPolicyService service;

    @BeforeEach
    void setUp() {
        ProjectRegistry projects = mock(ProjectRegistry.class);
        when(projects.require(anyString())).thenAnswer(invocation -> {
            ProjectRecord record = new ProjectRecord();
            record.setProjectId(invocation.getArgument(0));
            return record;
        });
        service = new ResourceManagerOrgPolicyService(new InMemoryStorage<>(), projects);
    }

    private static Map<String, Object> booleanPolicy(String constraint, boolean enforced) {
        return Map.of("policy", Map.of("constraint", constraint, "booleanPolicy", Map.of("enforced", enforced)));
    }

    @Test
    void setReturnsThePolicyWithAnEtagAndUpdateTime() {
        Map<String, Object> set = service.setOrgPolicy("proj-a", booleanPolicy(SKIP_NETWORK, true));

        assertEquals(SKIP_NETWORK, set.get("constraint"));
        assertEquals(Map.of("enforced", true), set.get("booleanPolicy"));
        assertNotNull(set.get("etag"));
        assertNotNull(set.get("updateTime"));
        assertEquals(set, service.getOrgPolicy("proj-a", Map.of("constraint", SKIP_NETWORK)));
    }

    @Test
    void setReplacesThePolicyOfTheSameConstraintWithANewEtag() {
        Map<String, Object> first = service.setOrgPolicy("proj-a", booleanPolicy(SKIP_NETWORK, true));
        Map<String, Object> second = service.setOrgPolicy("proj-a", booleanPolicy(SKIP_NETWORK, false));

        assertNotEquals(first.get("etag"), second.get("etag"));
        Map<String, Object> read = service.getOrgPolicy("proj-a", Map.of("constraint", SKIP_NETWORK));
        assertEquals(Map.of("enforced", false), read.get("booleanPolicy"));
        assertEquals(1, ((List<?>) service.listOrgPolicies("proj-a").get("policies")).size());
    }

    @Test
    void getOfAConstraintWithoutAPolicyNamesOnlyTheConstraint() {
        assertEquals(Map.of("constraint", SKIP_NETWORK),
                service.getOrgPolicy("proj-a", Map.of("constraint", SKIP_NETWORK)));
    }

    @Test
    void listReturnsTheProjectPoliciesOrderedByConstraint() {
        service.setOrgPolicy("proj-a", booleanPolicy(SKIP_NETWORK, true));
        service.setOrgPolicy("proj-a", booleanPolicy(SERIAL_PORT, true));
        service.setOrgPolicy("proj-b", booleanPolicy("constraints/iam.disableServiceAccountKeyCreation", true));

        List<?> listed = (List<?>) service.listOrgPolicies("proj-a").get("policies");

        assertEquals(2, listed.size());
        assertEquals(SERIAL_PORT, ((Map<?, ?>) listed.get(0)).get("constraint"));
        assertEquals(SKIP_NETWORK, ((Map<?, ?>) listed.get(1)).get("constraint"));
    }

    @Test
    void listWithoutPoliciesOmitsThePoliciesField() {
        assertFalse(service.listOrgPolicies("proj-a").containsKey("policies"));
    }

    @Test
    void policiesOfOneProjectAreNotVisibleInAnother() {
        service.setOrgPolicy("proj-a", booleanPolicy(SKIP_NETWORK, true));

        assertEquals(Map.of("constraint", SKIP_NETWORK),
                service.getOrgPolicy("proj-b", Map.of("constraint", SKIP_NETWORK)));
        assertFalse(service.listOrgPolicies("proj-b").containsKey("policies"));
    }

    @Test
    void clearRemovesThePolicyAndToleratesAConstraintWithoutOne() {
        service.setOrgPolicy("proj-a", booleanPolicy(SKIP_NETWORK, true));

        service.clearOrgPolicy("proj-a", Map.of("constraint", SKIP_NETWORK));
        service.clearOrgPolicy("proj-a", Map.of("constraint", SKIP_NETWORK));

        assertEquals(Map.of("constraint", SKIP_NETWORK),
                service.getOrgPolicy("proj-a", Map.of("constraint", SKIP_NETWORK)));
        assertFalse(service.listOrgPolicies("proj-a").containsKey("policies"));
    }

    @Test
    void anEtagThatIsNotTheStoredPolicysAbortsTheWrite() {
        Map<String, Object> first = service.setOrgPolicy("proj-a", booleanPolicy(SKIP_NETWORK, true));
        Map<String, Object> stale = Map.of("constraint", SKIP_NETWORK, "etag", "c3RhbGU=");

        assertEquals(409, assertThrows(GcpException.class,
                () -> service.setOrgPolicy("proj-a", Map.of("policy", stale))).getHttpStatus());
        assertEquals(409, assertThrows(GcpException.class,
                () -> service.clearOrgPolicy("proj-a", stale)).getHttpStatus());
        assertEquals(409, assertThrows(GcpException.class,
                () -> service.clearOrgPolicy("proj-b", stale)).getHttpStatus());

        assertEquals(first.get("etag"),
                service.getOrgPolicy("proj-a", Map.of("constraint", SKIP_NETWORK)).get("etag"));
    }

    @Test
    void aRequestWithoutAConstraintIsRejected() {
        assertEquals(400, assertThrows(GcpException.class,
                () -> service.setOrgPolicy("proj-a", Map.of("policy", Map.of("booleanPolicy", Map.of())))).getHttpStatus());
        assertEquals(400, assertThrows(GcpException.class,
                () -> service.setOrgPolicy("proj-a", Map.of())).getHttpStatus());
        assertEquals(400, assertThrows(GcpException.class,
                () -> service.getOrgPolicy("proj-a", Map.of())).getHttpStatus());
        assertEquals(400, assertThrows(GcpException.class,
                () -> service.clearOrgPolicy("proj-a", Map.of("constraint", " "))).getHttpStatus());
    }
}
