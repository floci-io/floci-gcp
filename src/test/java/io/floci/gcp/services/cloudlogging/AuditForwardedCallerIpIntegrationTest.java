package io.floci.gcp.services.cloudlogging;

import com.google.logging.v2.ConfigServiceV2Grpc;
import com.google.logging.v2.CreateSinkRequest;
import com.google.logging.v2.LogSink;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.stub.MetadataUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static io.floci.gcp.services.cloudlogging.AuditLogIntegrationTest.activity;
import static io.floci.gcp.services.cloudlogging.AuditLogIntegrationTest.payload;
import static io.floci.gcp.services.cloudlogging.AuditLogIntegrationTest.project;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(AuditForwardedCallerIpIntegrationTest.TrustedLoopbackProxy.class)
class AuditForwardedCallerIpIntegrationTest {

    static final String CLIENT = "203.0.113.9";
    private static final Metadata.Key<String> X_FORWARDED_FOR =
            Metadata.Key.of("x-forwarded-for", Metadata.ASCII_STRING_MARSHALLER);

    @TestHTTPResource
    URI endpoint;

    @Test
    void restCallFromATrustedProxyRecordsTheForwardedAddress() {
        String project = project();
        createServiceAccount(project, given().header("X-Forwarded-For", CLIENT));

        assertEquals(List.of(CLIENT), callerIps(project));
    }

    @Test
    void grpcCallFromATrustedProxyRecordsTheForwardedAddress() throws Exception {
        String project = project();
        createSink(endpoint, project, CLIENT);

        assertEquals(List.of(CLIENT), callerIps(project));
    }

    @Test
    void callsWithoutAForwardedAddressRecordThePeer() throws Exception {
        String project = project();
        createServiceAccount(project, given());
        createSink(endpoint, project, null);

        List<String> callerIps = callerIps(project);
        assertEquals(2, callerIps.size());
        callerIps.forEach(AuditForwardedCallerIpIntegrationTest::assertLoopback);
    }

    static void createServiceAccount(String project, RequestSpecification request) {
        request.contentType("application/json").body(Map.of("accountId", "forwarded"))
                .when().post("/v1/projects/" + project + "/serviceAccounts").then().statusCode(200);
    }

    static void createSink(URI endpoint, String project, String forwardedFor) throws InterruptedException {
        ManagedChannel channel = ManagedChannelBuilder.forAddress(endpoint.getHost(), endpoint.getPort())
                .usePlaintext().build();
        try {
            Metadata headers = new Metadata();
            if (forwardedFor != null) {
                headers.put(X_FORWARDED_FOR, forwardedFor);
            }
            ConfigServiceV2Grpc.newBlockingStub(channel)
                    .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
                    .withDeadlineAfter(10, TimeUnit.SECONDS)
                    .createSink(CreateSinkRequest.newBuilder().setParent("projects/" + project)
                            .setSink(LogSink.newBuilder().setName("forwarded")
                                    .setDestination("storage.googleapis.com/forwarded-" + project))
                            .build());
        } finally {
            channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    static List<String> callerIps(String project) {
        return activity(project).stream()
                .map(entry -> payload(entry).getString("requestMetadata.callerIp")).toList();
    }

    static void assertLoopback(String callerIp) {
        try {
            assertTrue(InetAddress.getByName(callerIp).isLoopbackAddress(), callerIp);
        } catch (UnknownHostException e) {
            throw new AssertionError(callerIp, e);
        }
    }

    public static class TrustedLoopbackProxy implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of(
                    "quarkus.http.proxy.proxy-address-forwarding", "true",
                    "quarkus.http.proxy.allow-x-forwarded", "true",
                    "quarkus.http.proxy.trusted-proxies", "127.0.0.1,[0:0:0:0:0:0:0:1]");
        }
    }
}
