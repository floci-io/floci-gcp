package io.floci.gcp.test;

import com.google.api.gax.core.NoCredentialsProvider;
import com.google.api.gax.rpc.InvalidArgumentException;
import com.google.api.gax.rpc.NotFoundException;
import com.google.cloud.compute.v1.*;
import org.junit.jupiter.api.Test;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;

class ComputeRoutingContractTest {
    @Test void globalLoadBalancerMembershipAndPathUpdates() throws Exception {
        String project = TestFixtures.uniqueName("java-routing"), zone = "us-central1-a", endpoint = TestFixtures.endpoint() + "/";
        NoCredentialsProvider auth = NoCredentialsProvider.create();
        try (NetworksClient networks = NetworksClient.create(NetworksSettings.newBuilder().setEndpoint(endpoint).setCredentialsProvider(auth).build());
             SubnetworksClient subnets = SubnetworksClient.create(SubnetworksSettings.newBuilder().setEndpoint(endpoint).setCredentialsProvider(auth).build());
             InstancesClient instances = InstancesClient.create(InstancesSettings.newBuilder().setEndpoint(endpoint).setCredentialsProvider(auth).build());
             NetworkEndpointGroupsClient groups = NetworkEndpointGroupsClient.create(NetworkEndpointGroupsSettings.newBuilder().setEndpoint(endpoint).setCredentialsProvider(auth).build());
             HealthChecksClient health = HealthChecksClient.create(HealthChecksSettings.newBuilder().setEndpoint(endpoint).setCredentialsProvider(auth).build());
             BackendServicesClient backends = BackendServicesClient.create(BackendServicesSettings.newBuilder().setEndpoint(endpoint).setCredentialsProvider(auth).build());
             UrlMapsClient maps = UrlMapsClient.create(UrlMapsSettings.newBuilder().setEndpoint(endpoint).setCredentialsProvider(auth).build());
             TargetHttpProxiesClient proxies = TargetHttpProxiesClient.create(TargetHttpProxiesSettings.newBuilder().setEndpoint(endpoint).setCredentialsProvider(auth).build());
             GlobalAddressesClient addresses = GlobalAddressesClient.create(GlobalAddressesSettings.newBuilder().setEndpoint(endpoint).setCredentialsProvider(auth).build());
             GlobalForwardingRulesClient forwarding = GlobalForwardingRulesClient.create(GlobalForwardingRulesSettings.newBuilder().setEndpoint(endpoint).setCredentialsProvider(auth).build())) {
            try {
                networks.insertAsync(project, Network.newBuilder().setName("net").setAutoCreateSubnetworks(false).build()).get(20, TimeUnit.SECONDS);
                subnets.insertAsync(project, "us-central1", Subnetwork.newBuilder().setName("subnet").setNetwork("global/networks/net").setIpCidrRange("10.50.0.0/24").build()).get(20, TimeUnit.SECONDS);
                instances.insertAsync(project, zone, Instance.newBuilder().setName("vm").setMachineType("zones/" + zone + "/machineTypes/n2-standard-4")
                        .addNetworkInterfaces(NetworkInterface.newBuilder().setSubnetwork("regions/us-central1/subnetworks/subnet"))
                        .addDisks(AttachedDisk.newBuilder().setBoot(true).setAutoDelete(true).setInitializeParams(AttachedDiskInitializeParams.newBuilder().setDiskSizeGb(20))).build()).get(20, TimeUnit.SECONDS);
                groups.insertAsync(project, zone, NetworkEndpointGroup.newBuilder().setName("neg").setNetworkEndpointType("GCE_VM_IP_PORT").setNetwork("global/networks/net").setSubnetwork("regions/us-central1/subnetworks/subnet").build()).get(20, TimeUnit.SECONDS);
                NetworkEndpoint member = NetworkEndpoint.newBuilder().setInstance("vm").setPort(8080).build();
                groups.attachNetworkEndpointsAsync(project, zone, "neg", NetworkEndpointGroupsAttachEndpointsRequest.newBuilder().addNetworkEndpoints(member).build()).get(20, TimeUnit.SECONDS);
                assertThat(groups.listNetworkEndpoints(project, zone, "neg", NetworkEndpointGroupsListEndpointsRequest.getDefaultInstance()).iterateAll()).hasSize(1);
                health.insertAsync(project, HealthCheck.newBuilder().setName("health").setType("HTTP").setHttpHealthCheck(HTTPHealthCheck.newBuilder().setPort(8081)).build()).get(20, TimeUnit.SECONDS);
                backends.insertAsync(project, BackendService.newBuilder().setName("backend").setProtocol("HTTP").setLoadBalancingScheme("EXTERNAL_MANAGED")
                        .addHealthChecks("global/healthChecks/health").addBackends(Backend.newBuilder().setGroup("zones/" + zone + "/networkEndpointGroups/neg").setBalancingMode("RATE").setMaxRatePerEndpoint(100)).build()).get(20, TimeUnit.SECONDS);
                PathMatcher.Builder matcher = PathMatcher.newBuilder().setName("paths").setDefaultService("global/backendServices/backend")
                        .addPathRules(PathRule.newBuilder().addPaths("/one/*").addPaths("/two/*").setService("global/backendServices/backend"));
                maps.insertAsync(project, UrlMap.newBuilder().setName("routes").setDefaultService("global/backendServices/backend")
                        .addHostRules(HostRule.newBuilder().addHosts("*").setPathMatcher("paths")).addPathMatchers(matcher).build()).get(20, TimeUnit.SECONDS);
                proxies.insertAsync(project, TargetHttpProxy.newBuilder().setName("proxy").setUrlMap("global/urlMaps/routes").build()).get(20, TimeUnit.SECONDS);
                addresses.insertAsync(project, Address.newBuilder().setName("frontend").build()).get(20, TimeUnit.SECONDS);
                forwarding.insertAsync(project, ForwardingRule.newBuilder().setName("frontend").setIPProtocol("TCP").setIPAddress("global/addresses/frontend")
                        .setPortRange("80").setTarget("global/targetHttpProxies/proxy").setLoadBalancingScheme("EXTERNAL_MANAGED").build()).get(20, TimeUnit.SECONDS);
                ForwardingRule firstRule = forwarding.get(project, "frontend");
                assertThatThrownBy(() -> forwarding.insertAsync(project, firstRule.toBuilder().setName("frontend2").clearId().clearSelfLink().build()).get(20, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(InvalidArgumentException.class);
                forwarding.insertAsync(project, firstRule.toBuilder().setName("frontend2").clearId().clearSelfLink().setPortRange("8080").build()).get(20, TimeUnit.SECONDS);
                assertThat(addresses.get(project, "frontend").getUsersList()).containsExactlyInAnyOrder(firstRule.getSelfLink(), forwarding.get(project, "frontend2").getSelfLink());
                addresses.insertAsync(project, Address.newBuilder().setName("other").build()).get(20, TimeUnit.SECONDS);
                assertThatThrownBy(() -> forwarding.patchAsync(project, "frontend", ForwardingRule.newBuilder().setFingerprint(firstRule.getFingerprint()).setIPAddress("global/addresses/other").build()).get(20, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(InvalidArgumentException.class);
                assertThat(forwarding.get(project, "frontend")).isEqualTo(firstRule);
                assertThat(addresses.get(project, "other").getUsersList()).isEmpty();
                forwarding.deleteAsync(project, "frontend2").get(20, TimeUnit.SECONDS);
                assertThat(addresses.get(project, "frontend").getUsersList()).containsExactly(firstRule.getSelfLink());
                addresses.deleteAsync(project, "frontend").get(20, TimeUnit.SECONDS);
                assertThatThrownBy(() -> addresses.get(project, "frontend")).isInstanceOf(NotFoundException.class);
                assertThat(forwarding.get(project, "frontend").getIPAddress()).isEqualTo(firstRule.getIPAddress());
                assertThatThrownBy(() -> addresses.insertAsync(project, Address.newBuilder().setName("reuse").setAddress(firstRule.getIPAddress()).build()).get(20, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(InvalidArgumentException.class);
                String fingerprint = maps.get(project, "routes").getFingerprint();
                matcher.clearPathRules().addPathRules(PathRule.newBuilder().addPaths("/two/*").setService("global/backendServices/backend"));
                maps.patchAsync(project, "routes", UrlMap.newBuilder().setFingerprint(fingerprint).addPathMatchers(matcher).build()).get(20, TimeUnit.SECONDS);
                assertThat(maps.get(project, "routes").getPathMatchers(0).getPathRules(0).getPathsList()).containsExactly("/two/*");
                assertThat(backends.get(project, "backend").getName()).isEqualTo("backend");
                groups.detachNetworkEndpointsAsync(project, zone, "neg", NetworkEndpointGroupsDetachEndpointsRequest.newBuilder().addNetworkEndpoints(member).build()).get(20, TimeUnit.SECONDS);
            } finally {
                for (ForwardingRule r : forwarding.list(project).iterateAll()) { forwarding.deleteAsync(project, r.getName()).get(20, TimeUnit.SECONDS); }
                for (Address r : addresses.list(project).iterateAll()) { addresses.deleteAsync(project, r.getName()).get(20, TimeUnit.SECONDS); }
                for (TargetHttpProxy r : proxies.list(project).iterateAll()) { proxies.deleteAsync(project, r.getName()).get(20, TimeUnit.SECONDS); }
                for (UrlMap r : maps.list(project).iterateAll()) { maps.deleteAsync(project, r.getName()).get(20, TimeUnit.SECONDS); }
                for (BackendService r : backends.list(project).iterateAll()) { backends.deleteAsync(project, r.getName()).get(20, TimeUnit.SECONDS); }
                for (HealthCheck r : health.list(project).iterateAll()) { health.deleteAsync(project, r.getName()).get(20, TimeUnit.SECONDS); }
                for (NetworkEndpointGroup r : groups.list(project, zone).iterateAll()) { groups.deleteAsync(project, zone, r.getName()).get(20, TimeUnit.SECONDS); }
                for (Instance r : instances.list(project, zone).iterateAll()) { instances.deleteAsync(project, zone, r.getName()).get(20, TimeUnit.SECONDS); }
                for (Subnetwork r : subnets.list(project, "us-central1").iterateAll()) { subnets.deleteAsync(project, "us-central1", r.getName()).get(20, TimeUnit.SECONDS); }
                for (Network r : networks.list(project).iterateAll()) { networks.deleteAsync(project, r.getName()).get(20, TimeUnit.SECONDS); }
            }
        }
    }

    @Test
    void sslPolicyAndHttpsRedirect() throws Exception {
        String project = TestFixtures.uniqueName("java-https"), endpoint = TestFixtures.endpoint() + "/";
        NoCredentialsProvider auth = NoCredentialsProvider.create();
        try (SslPoliciesClient policies = SslPoliciesClient.create(SslPoliciesSettings.newBuilder()
                     .setEndpoint(endpoint).setCredentialsProvider(auth).build());
             SslCertificatesClient certificates = SslCertificatesClient.create(SslCertificatesSettings.newBuilder()
                     .setEndpoint(endpoint).setCredentialsProvider(auth).build());
             UrlMapsClient maps = UrlMapsClient.create(UrlMapsSettings.newBuilder()
                     .setEndpoint(endpoint).setCredentialsProvider(auth).build());
             TargetHttpsProxiesClient proxies = TargetHttpsProxiesClient.create(TargetHttpsProxiesSettings.newBuilder()
                     .setEndpoint(endpoint).setCredentialsProvider(auth).build());
             GlobalForwardingRulesClient forwarding = GlobalForwardingRulesClient.create(GlobalForwardingRulesSettings.newBuilder()
                     .setEndpoint(endpoint).setCredentialsProvider(auth).build())) {
            policies.insertAsync(project, SslPolicy.newBuilder().setName("policy").setProfile("MODERN").setMinTlsVersion("TLS_1_2").build())
                    .get(20, TimeUnit.SECONDS);
            assertThat(policies.get(project, "policy").getEnabledFeaturesList()).hasSize(10);
            assertThat(policies.listAvailableFeatures(project).getFeaturesList()).hasSize(15);
            for (String name : new String[]{"one", "two"}) {
                certificates.insertAsync(project, SslCertificate.newBuilder().setName(name).setType("MANAGED")
                        .setManaged(SslCertificateManagedSslCertificate.newBuilder().addDomains(name + ".example.com")).build())
                        .get(20, TimeUnit.SECONDS);
            }
            for (String name : new String[]{"routes", "other"}) {
                maps.insertAsync(project, UrlMap.newBuilder().setName(name)
                        .setDefaultUrlRedirect(HttpRedirectAction.newBuilder().setHttpsRedirect(true).setStripQuery(false)).build())
                        .get(20, TimeUnit.SECONDS);
            }
            proxies.insertAsync(project, TargetHttpsProxy.newBuilder().setName("proxy").setUrlMap("global/urlMaps/routes")
                    .addSslCertificates("global/sslCertificates/one").build()).get(20, TimeUnit.SECONDS);
            forwarding.insertAsync(project, ForwardingRule.newBuilder().setName("rule").setIPProtocol("TCP").setPortRange("443")
                    .setTarget("global/targetHttpsProxies/proxy").setLoadBalancingScheme("EXTERNAL_MANAGED").build()).get(20, TimeUnit.SECONDS);
            proxies.setSslCertificatesAsync(project, "proxy", TargetHttpsProxiesSetSslCertificatesRequest.newBuilder()
                    .addSslCertificates("global/sslCertificates/two").build()).get(20, TimeUnit.SECONDS);
            proxies.setUrlMapAsync(project, "proxy", UrlMapReference.newBuilder().setUrlMap("global/urlMaps/other").build())
                    .get(20, TimeUnit.SECONDS);
            proxies.setSslPolicyAsync(project, "proxy", SslPolicyReference.newBuilder().setSslPolicy("global/sslPolicies/policy").build())
                    .get(20, TimeUnit.SECONDS);
            TargetHttpsProxy proxy = proxies.get(project, "proxy");
            assertThat(proxy.getSslCertificates(0)).endsWith("/sslCertificates/two");
            assertThat(proxy.getUrlMap()).endsWith("/urlMaps/other");
            assertThat(proxy.getSslPolicy()).endsWith("/sslPolicies/policy");
            assertThatThrownBy(() -> certificates.deleteAsync(project, "two").get(20, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(InvalidArgumentException.class);
            forwarding.deleteAsync(project, "rule").get(20, TimeUnit.SECONDS);
            proxies.deleteAsync(project, "proxy").get(20, TimeUnit.SECONDS);
            for (String name : new String[]{"one", "two"}) {
                certificates.deleteAsync(project, name).get(20, TimeUnit.SECONDS);
            }
            for (String name : new String[]{"routes", "other"}) {
                maps.deleteAsync(project, name).get(20, TimeUnit.SECONDS);
            }
            policies.deleteAsync(project, "policy").get(20, TimeUnit.SECONDS);
        }
    }
}
