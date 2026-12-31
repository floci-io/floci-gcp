package io.floci.gcp.core.common.docker;

import io.floci.core.docker.CurrentContainerNetworkResolver;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.dns.EmbeddedDnsServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

/** The embedded DNS server is used by a container only when it is on the network of that container. */
@ExtendWith(MockitoExtension.class)
class ContainerBuilderEmbeddedDnsTest {

    private static final String FLOCI_IP = "172.18.0.2";

    @Mock
    EmulatorConfig config;

    @Mock
    EmulatorConfig.DockerConfig dockerConfig;

    @Mock
    EmulatorConfig.DnsConfig dnsConfig;

    @Mock
    EmbeddedDnsServer dnsServer;

    @Mock
    CurrentContainerNetworkResolver networkResolver;

    @BeforeEach
    void setUp() {
        lenient().when(config.docker()).thenReturn(dockerConfig);
        lenient().when(config.dns()).thenReturn(dnsConfig);
        when(dnsServer.getServerIp()).thenReturn(Optional.of(FLOCI_IP));
    }

    @Test
    void aContainerOnTheNetworkOfFlociUsesTheEmbeddedDnsServer() {
        when(networkResolver.resolveContainerIpOn("floci")).thenReturn(Optional.of(FLOCI_IP));

        assertEquals(List.of(FLOCI_IP), dnsServersOn("floci"));
    }

    @Test
    void aContainerOnANetworkWithoutFlociKeepsTheDnsServersOfDocker() {
        when(networkResolver.resolveContainerIpOn("other")).thenReturn(Optional.empty());

        assertEquals(List.of(), dnsServersOn("other"));
    }

    @Test
    void aContainerOnASecondNetworkOfFlociKeepsTheDnsServersOfDocker() {
        when(networkResolver.resolveContainerIpOn("second")).thenReturn(Optional.of("172.19.0.2"));

        assertEquals(List.of(), dnsServersOn("second"));
    }

    @Test
    void aContainerWithPublishedPortsAlsoReachesFlociOnTheDefaultBridge() {
        when(networkResolver.resolveContainerIpOn("other")).thenReturn(Optional.empty());
        lenient().when(networkResolver.resolveContainerIpOn("bridge")).thenReturn(Optional.of(FLOCI_IP));

        assertEquals(List.of(), dnsServersOn("other"));
        assertEquals(List.of(FLOCI_IP), containerOn("other").withDynamicPort(8080).withEmbeddedDns().build().dnsServers());
    }

    @Test
    void aContainerWithoutANetworkIsOnTheDefaultBridge() {
        when(networkResolver.resolveContainerIpOn("bridge")).thenReturn(Optional.of(FLOCI_IP));

        assertEquals(List.of(FLOCI_IP), new ContainerBuilder(config, null, dnsServer, networkResolver)
                .newContainer("busybox:stable").withEmbeddedDns().build().dnsServers());
    }

    private List<String> dnsServersOn(String network) {
        return containerOn(network).withEmbeddedDns().build().dnsServers();
    }

    private ContainerBuilder.Builder containerOn(String network) {
        return new ContainerBuilder(config, null, dnsServer, networkResolver)
                .newContainer("busybox:stable")
                .withDockerNetwork(Optional.of(network));
    }
}
