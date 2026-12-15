package io.floci.gcp.services.cloudlogging;

import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.List;
import java.util.Map;

import static io.floci.gcp.services.cloudlogging.AuditForwardedCallerIpIntegrationTest.CLIENT;
import static io.floci.gcp.services.cloudlogging.AuditForwardedCallerIpIntegrationTest.callerIps;
import static io.floci.gcp.services.cloudlogging.AuditForwardedCallerIpIntegrationTest.createServiceAccount;
import static io.floci.gcp.services.cloudlogging.AuditForwardedCallerIpIntegrationTest.createSink;
import static io.floci.gcp.services.cloudlogging.AuditLogIntegrationTest.project;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
@TestProfile(AuditUntrustedForwardedCallerIpIntegrationTest.OtherTrustedProxy.class)
class AuditUntrustedForwardedCallerIpIntegrationTest {

    @TestHTTPResource
    URI endpoint;

    @Test
    void callsFromAnUntrustedPeerRecordThePeerOverRestAndGrpc() throws Exception {
        String project = project();
        createServiceAccount(project, given().header("X-Forwarded-For", CLIENT));
        createSink(endpoint, project, CLIENT);

        List<String> callerIps = callerIps(project);
        assertEquals(2, callerIps.size());
        callerIps.forEach(AuditForwardedCallerIpIntegrationTest::assertLoopback);
    }

    public static class OtherTrustedProxy implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of(
                    "quarkus.http.proxy.proxy-address-forwarding", "true",
                    "quarkus.http.proxy.allow-x-forwarded", "true",
                    "quarkus.http.proxy.trusted-proxies", "192.0.2.1");
        }
    }
}
