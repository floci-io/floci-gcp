package io.floci.gcp.test;

import com.google.api.gax.core.NoCredentialsProvider;
import com.google.api.gax.rpc.InvalidArgumentException;
import com.google.api.gax.rpc.NotFoundException;
import com.google.cloud.compute.v1.*;
import org.junit.jupiter.api.Test;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;

class ComputeContractTest {
    private static String endpoint() { return TestFixtures.endpoint() + "/"; }
    @Test void g2VirtualWorkstationCatalogMatchesDocumentedShape() throws Exception {
        String project = TestFixtures.uniqueName("java-g2"), zone = "us-central1-a";
        NoCredentialsProvider auth = NoCredentialsProvider.create();
        try (MachineTypesClient machines = MachineTypesClient.create(MachineTypesSettings.newBuilder().setEndpoint(endpoint()).setCredentialsProvider(auth).build());
             AcceleratorTypesClient accelerators = AcceleratorTypesClient.create(AcceleratorTypesSettings.newBuilder().setEndpoint(endpoint()).setCredentialsProvider(auth).build())) {
            MachineType machine = machines.get(project, zone, "g2-standard-8");
            assertThat(machine.getGuestCpus()).isEqualTo(8);
            assertThat(machine.getMemoryMb()).isEqualTo(32768);
            assertThat(machine.getAcceleratorsList()).hasSize(1);
            assertThat(machine.getAccelerators(0).getGuestAcceleratorType()).isEqualTo("nvidia-l4");
            assertThat(machine.getAccelerators(0).getGuestAcceleratorCount()).isEqualTo(1);
            assertThat(accelerators.get(project, zone, "nvidia-l4-vws").getName()).isEqualTo("nvidia-l4-vws");
        }
    }
    @Test void projectCommonInstanceMetadataRoundTrips() throws Exception {
        String project = TestFixtures.uniqueName("java-project-md");
        NoCredentialsProvider auth = NoCredentialsProvider.create();
        try (ProjectsClient projects = ProjectsClient.create(ProjectsSettings.newBuilder().setEndpoint(endpoint()).setCredentialsProvider(auth).build())) {
            Project before = projects.get(project);
            assertThat(before.getName()).isEqualTo(project);
            assertThat(before.getCommonInstanceMetadata().getFingerprint()).isNotEmpty();
            Metadata metadata = Metadata.newBuilder().setFingerprint(before.getCommonInstanceMetadata().getFingerprint())
                    .addItems(Items.newBuilder().setKey("ssh-keys").setValue("alice:ssh-ed25519 AAAA alice").build()).build();
            projects.setCommonInstanceMetadataAsync(project, metadata).get(20, TimeUnit.SECONDS);
            Project after = projects.get(project);
            assertThat(after.getCommonInstanceMetadata().getItemsList()).extracting(Items::getKey).containsExactly("ssh-keys");
            assertThat(after.getCommonInstanceMetadata().getFingerprint()).isNotEqualTo(before.getCommonInstanceMetadata().getFingerprint());
            assertThatThrownBy(() -> projects.setCommonInstanceMetadataAsync(project, metadata).get(20, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class);
        }
    }
    @Test void networksAndSubnetsUpdate() throws Exception {
        String project = TestFixtures.uniqueName("java-net"), region = "us-central1";
        NoCredentialsProvider auth = NoCredentialsProvider.create();
        try (NetworksClient networks = NetworksClient.create(NetworksSettings.newBuilder().setEndpoint(endpoint()).setCredentialsProvider(auth).build());
             SubnetworksClient subnets = SubnetworksClient.create(SubnetworksSettings.newBuilder().setEndpoint(endpoint()).setCredentialsProvider(auth).build())) {
            networks.insertAsync(project, Network.newBuilder().setName("auto").setAutoCreateSubnetworks(true).build()).get(20, TimeUnit.SECONDS);
            assertThat(subnets.get(project, region, "auto").getIpCidrRange()).isEqualTo("10.128.0.0/20");
            networks.switchToCustomModeAsync(project, "auto").get(20, TimeUnit.SECONDS);
            assertThat(networks.get(project, "auto").getAutoCreateSubnetworks()).isFalse();
            networks.patchAsync(project, "auto", Network.newBuilder().setRoutingConfig(NetworkRoutingConfig.newBuilder().setRoutingMode("GLOBAL")).build()).get(20, TimeUnit.SECONDS);
            assertThat(networks.get(project, "auto").getRoutingConfig().getRoutingMode()).isEqualTo("GLOBAL");
            subnets.expandIpCidrRangeAsync(project, region, "auto", SubnetworksExpandIpCidrRangeRequest.newBuilder().setIpCidrRange("10.128.0.0/16").build()).get(20, TimeUnit.SECONDS);
            subnets.setPrivateIpGoogleAccessAsync(project, region, "auto", SubnetworksSetPrivateIpGoogleAccessRequest.newBuilder().setPrivateIpGoogleAccess(true).build()).get(20, TimeUnit.SECONDS);
            Subnetwork current = subnets.get(project, region, "auto");
            assertThat(current.getIpCidrRange()).isEqualTo("10.128.0.0/16");
            assertThat(current.getPrivateIpGoogleAccess()).isTrue();
            subnets.patchAsync(project, region, "auto", Subnetwork.newBuilder().setFingerprint(current.getFingerprint())
                    .addSecondaryIpRanges(SubnetworkSecondaryRange.newBuilder().setRangeName("pods").setIpCidrRange("10.20.0.0/20")).build()).get(20, TimeUnit.SECONDS);
            assertThat(subnets.get(project, region, "auto").getSecondaryIpRanges(0).getRangeName()).isEqualTo("pods");
            assertThatThrownBy(() -> subnets.expandIpCidrRangeAsync(project, region, "auto",
                    SubnetworksExpandIpCidrRangeRequest.newBuilder().setIpCidrRange("10.128.0.0/9").build()).get(20, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class).hasCauseInstanceOf(InvalidArgumentException.class);
            assertThat(subnets.get(project, region, "auto").getIpCidrRange()).isEqualTo("10.128.0.0/16");
        }
    }

    @Test void routersCloudNatAndRoutes() throws Exception {
        String project = TestFixtures.uniqueName("java-router"), region = "us-central1";
        NoCredentialsProvider auth = NoCredentialsProvider.create();
        try (NetworksClient networks = NetworksClient.create(NetworksSettings.newBuilder().setEndpoint(endpoint()).setCredentialsProvider(auth).build());
             RoutersClient routers = RoutersClient.create(RoutersSettings.newBuilder().setEndpoint(endpoint()).setCredentialsProvider(auth).build());
             RoutesClient routes = RoutesClient.create(RoutesSettings.newBuilder().setEndpoint(endpoint()).setCredentialsProvider(auth).build())) {
            networks.insertAsync(project, Network.newBuilder().setName("net").setAutoCreateSubnetworks(false).build()).get(20, TimeUnit.SECONDS);
            assertThat(routes.list(project).iterateAll()).extracting(Route::getDestRange).containsExactly("0.0.0.0/0");
            routes.insertAsync(project, Route.newBuilder().setName("egress").setNetwork("global/networks/net").setDestRange("192.0.2.0/24")
                    .setNextHopGateway("global/gateways/default-internet-gateway").build()).get(20, TimeUnit.SECONDS);
            assertThat(routes.get(project, "egress").getPriority()).isEqualTo(1000);

            routers.insertAsync(project, region, Router.newBuilder().setName("router").setNetwork("global/networks/net")
                    .setBgp(RouterBgp.newBuilder().setAsn(64514)).build()).get(20, TimeUnit.SECONDS);
            RouterNat nat = RouterNat.newBuilder().setName("nat").setNatIpAllocateOption("AUTO_ONLY")
                    .setSourceSubnetworkIpRangesToNat("ALL_SUBNETWORKS_ALL_IP_RANGES").build();
            routers.patchAsync(project, region, "router", Router.newBuilder().addNats(nat).build()).get(20, TimeUnit.SECONDS);
            Router current = routers.get(project, region, "router");
            assertThat(current.getBgp().getAsn()).isEqualTo(64514);
            assertThat(current.getNats(0).getType()).isEqualTo("PUBLIC");
            assertThat(current.getNats(0).getEffectiveTcpTimeWaitTimeoutSec()).isEqualTo(30);
            assertThat(routers.getRouterStatus(project, region, "router").getResult().getNatStatus(0).getName()).isEqualTo("nat");
            assertThatThrownBy(() -> routers.patchAsync(project, region, "router", Router.newBuilder().addNats(nat).addNats(nat.toBuilder().setName("nat2")).build())
                    .get(20, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class).hasCauseInstanceOf(InvalidArgumentException.class);
            assertThatThrownBy(() -> networks.deleteAsync(project, "net").get(20, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class);

            routers.deleteAsync(project, region, "router").get(20, TimeUnit.SECONDS);
            routes.deleteAsync(project, "egress").get(20, TimeUnit.SECONDS);
            networks.deleteAsync(project, "net").get(20, TimeUnit.SECONDS);
            assertThat(routes.list(project).iterateAll()).isEmpty();
        }
    }
    @Test void networkPeeringAndReservedRanges() throws Exception {
        String project = TestFixtures.uniqueName("java-peering"), region = "us-central1";
        NoCredentialsProvider auth = NoCredentialsProvider.create();
        try (NetworksClient networks = NetworksClient.create(NetworksSettings.newBuilder().setEndpoint(endpoint()).setCredentialsProvider(auth).build());
             SubnetworksClient subnets = SubnetworksClient.create(SubnetworksSettings.newBuilder().setEndpoint(endpoint()).setCredentialsProvider(auth).build());
             GlobalAddressesClient addresses = GlobalAddressesClient.create(GlobalAddressesSettings.newBuilder().setEndpoint(endpoint()).setCredentialsProvider(auth).build())) {
            for (String name : new String[]{"a", "b"}) {
                networks.insertAsync(project, Network.newBuilder().setName(name).setAutoCreateSubnetworks(false).build()).get(20, TimeUnit.SECONDS);
                subnets.insertAsync(project, region, Subnetwork.newBuilder().setName(name).setNetwork("global/networks/" + name)
                        .setIpCidrRange(name.equals("a") ? "10.10.0.0/24" : "10.20.0.0/24").build()).get(20, TimeUnit.SECONDS);
            }
            for (String name : new String[]{"a", "b"}) {
                String peer = name.equals("a") ? "b" : "a";
                networks.addPeeringAsync(project, name, NetworksAddPeeringRequest.newBuilder().setNetworkPeering(NetworkPeering.newBuilder()
                        .setName("to-" + peer).setNetwork("global/networks/" + peer).setExchangeSubnetRoutes(true)).build()).get(20, TimeUnit.SECONDS);
            }
            assertThat(networks.get(project, "a").getPeerings(0).getState()).isEqualTo("ACTIVE");
            networks.updatePeeringAsync(project, "a", NetworksUpdatePeeringRequest.newBuilder().setNetworkPeering(NetworkPeering.newBuilder()
                    .setName("to-b").setExportCustomRoutes(true)).build()).get(20, TimeUnit.SECONDS);
            assertThat(networks.get(project, "a").getPeerings(0).getExportCustomRoutes()).isTrue();
            assertThat(networks.listPeeringRoutes(ListPeeringRoutesNetworksRequest.newBuilder().setProject(project).setNetwork("a")
                    .setPeeringName("to-b").setRegion(region).setDirection("INCOMING").build()).iterateAll())
                    .extracting(ExchangedPeeringRoute::getDestRange).containsExactly("10.20.0.0/24");

            addresses.insertAsync(project, Address.newBuilder().setName("services").setAddressType("INTERNAL").setPurpose("VPC_PEERING")
                    .setNetwork("global/networks/a").setPrefixLength(16).build()).get(20, TimeUnit.SECONDS);
            assertThat(addresses.get(project, "services").getPrefixLength()).isEqualTo(16);
            assertThat(addresses.get(project, "services").getAddress()).isNotEmpty();

            networks.removePeeringAsync(project, "b", NetworksRemovePeeringRequest.newBuilder().setName("to-a").build()).get(20, TimeUnit.SECONDS);
            assertThat(networks.get(project, "b").getPeeringsList()).isEmpty();
            assertThat(networks.get(project, "a").getPeerings(0).getState()).isEqualTo("INACTIVE");
        }
    }

    @Test void lifecycleImagesSnapshotsAndRetainedDisks() throws Exception {
        String project = TestFixtures.uniqueName("java-compute"), zone = "us-central1-a";
        NoCredentialsProvider auth = NoCredentialsProvider.create();
        try (NetworksClient networks = NetworksClient.create(NetworksSettings.newBuilder().setEndpoint(endpoint()).setCredentialsProvider(auth).build());
             SubnetworksClient subnets = SubnetworksClient.create(SubnetworksSettings.newBuilder().setEndpoint(endpoint()).setCredentialsProvider(auth).build());
             InstancesClient instances = InstancesClient.create(InstancesSettings.newBuilder().setEndpoint(endpoint()).setCredentialsProvider(auth).build());
             DisksClient disks = DisksClient.create(DisksSettings.newBuilder().setEndpoint(endpoint()).setCredentialsProvider(auth).build());
             ImagesClient images = ImagesClient.create(ImagesSettings.newBuilder().setEndpoint(endpoint()).setCredentialsProvider(auth).build());
             SnapshotsClient snapshots = SnapshotsClient.create(SnapshotsSettings.newBuilder().setEndpoint(endpoint()).setCredentialsProvider(auth).build())) {
            try {
                networks.insertAsync(project, Network.newBuilder().setName("net").setAutoCreateSubnetworks(false).build()).get(20, TimeUnit.SECONDS);
                subnets.insertAsync(project, "us-central1", Subnetwork.newBuilder().setName("subnet").setNetwork("global/networks/net").setIpCidrRange("10.40.0.0/24").build()).get(20, TimeUnit.SECONDS);
                Instance vm = Instance.newBuilder().setName("vm").setMachineType("zones/" + zone + "/machineTypes/n2-standard-4")
                        .addNetworkInterfaces(NetworkInterface.newBuilder().setSubnetwork("regions/us-central1/subnetworks/subnet"))
                        .addDisks(AttachedDisk.newBuilder().setBoot(true).setAutoDelete(false).setInitializeParams(AttachedDiskInitializeParams.newBuilder().setDiskSizeGb(20))).build();
                instances.insertAsync(project, zone, vm).get(20, TimeUnit.SECONDS);
                assertThat(instances.get(project, zone, "vm").getStatus()).isEqualTo("RUNNING");
                Instance current = instances.get(project, zone, "vm");
                InstancesSetLabelsRequest labels = InstancesSetLabelsRequest.newBuilder().setLabelFingerprint(current.getLabelFingerprint()).putLabels("purpose", "contract").build();
                instances.setLabelsAsync(project, zone, "vm", labels).get(20, TimeUnit.SECONDS);
                assertThatThrownBy(() -> instances.setLabelsAsync(project, zone, "vm", labels).get(20, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class);
                instances.setMetadataAsync(project, zone, "vm", Metadata.newBuilder().setFingerprint(current.getMetadata().getFingerprint())
                        .addItems(Items.newBuilder().setKey("startup-script").setValue("echo synthetic")).build()).get(20, TimeUnit.SECONDS);
                instances.setTagsAsync(project, zone, "vm", Tags.newBuilder().setFingerprint(current.getTags().getFingerprint()).addItems("desktop").build()).get(20, TimeUnit.SECONDS);
                assertThat(instances.get(project, zone, "vm").getTags().getItemsList()).containsExactly("desktop");
                instances.stopAsync(project, zone, "vm").get(20, TimeUnit.SECONDS);
                instances.setMachineTypeAsync(project, zone, "vm", InstancesSetMachineTypeRequest.newBuilder().setMachineType("zones/" + zone + "/machineTypes/n2-standard-8").build()).get(20, TimeUnit.SECONDS);
                instances.startAsync(project, zone, "vm").get(20, TimeUnit.SECONDS);
                instances.resetAsync(project, zone, "vm").get(20, TimeUnit.SECONDS);
                disks.insertAsync(project, zone, Disk.newBuilder().setName("data").setSizeGb(100).setType("zones/" + zone + "/diskTypes/hyperdisk-balanced").setProvisionedIops(4000).setProvisionedThroughput(200).build()).get(20, TimeUnit.SECONDS);
                disks.updateAsync(project, zone, "data", Disk.newBuilder().setProvisionedIops(6000).setProvisionedThroughput(300).build()).get(20, TimeUnit.SECONDS);
                assertThat(disks.get(project, zone, "data").getProvisionedIops()).isEqualTo(6000);
                instances.attachDiskAsync(project, zone, "vm", AttachedDisk.newBuilder().setSource("zones/" + zone + "/disks/data").setDeviceName("data").build()).get(20, TimeUnit.SECONDS);
                assertThatThrownBy(() -> disks.deleteAsync(project, zone, "data").get(20, TimeUnit.SECONDS)).hasCauseInstanceOf(InvalidArgumentException.class);
                instances.detachDiskAsync(project, zone, "vm", "data").get(20, TimeUnit.SECONDS);
                snapshots.insertAsync(project, Snapshot.newBuilder().setName("snapshot").setSourceDisk("zones/" + zone + "/disks/data").build()).get(20, TimeUnit.SECONDS);
                snapshots.setLabelsAsync(project, "snapshot", GlobalSetLabelsRequest.newBuilder()
                        .setLabelFingerprint(snapshots.get(project, "snapshot").getLabelFingerprint()).putLabels("purpose", "restore").build()).get(20, TimeUnit.SECONDS);
                assertThat(snapshots.get(project, "snapshot").getLabelsMap()).containsEntry("purpose", "restore");
                assertThatThrownBy(() -> disks.insertAsync(project, zone, Disk.newBuilder().setName("missing-source").setSourceSnapshot("global/snapshots/missing").build()).get(20, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(NotFoundException.class);
                disks.insertAsync(project, "us-central1-b", Disk.newBuilder().setName("restored").setSourceSnapshot("global/snapshots/snapshot").build()).get(20, TimeUnit.SECONDS);
                assertThat(disks.get(project, "us-central1-b", "restored").getSizeGb()).isEqualTo(100);
                images.insertAsync(project, Image.newBuilder().setName("image").setFamily("desktop").setSourceDisk("zones/" + zone + "/disks/data").build()).get(20, TimeUnit.SECONDS);
                images.insertAsync(project, Image.newBuilder().setName("copy").setFamily("desktop").setSourceImage("global/images/image").build()).get(20, TimeUnit.SECONDS);
                assertThat(images.getFromFamily(project, "desktop").getName()).isEqualTo("copy");
                assertThat(images.list(ListImagesRequest.newBuilder().setProject(project).setMaxResults(1).build()).iterateAll()).hasSize(2);
                instances.deleteAsync(project, zone, "vm").get(20, TimeUnit.SECONDS);
                assertThat(disks.get(project, zone, "vm").getSizeGb()).isEqualTo(20);
            } finally {
                for (Instance vm : instances.list(project, zone).iterateAll()) { instances.deleteAsync(project, zone, vm.getName()).get(20, TimeUnit.SECONDS); }
                for (Image image : images.list(project).iterateAll()) { images.deleteAsync(project, image.getName()).get(20, TimeUnit.SECONDS); }
                for (Snapshot snapshot : snapshots.list(project).iterateAll()) { snapshots.deleteAsync(project, snapshot.getName()).get(20, TimeUnit.SECONDS); }
                for (String z : new String[]{zone, "us-central1-b"}) {
                    for (Disk disk : disks.list(project, z).iterateAll()) { disks.deleteAsync(project, z, disk.getName()).get(20, TimeUnit.SECONDS); }
                }
                for (Subnetwork subnet : subnets.list(project, "us-central1").iterateAll()) { subnets.deleteAsync(project, "us-central1", subnet.getName()).get(20, TimeUnit.SECONDS); }
                for (Network network : networks.list(project).iterateAll()) { networks.deleteAsync(project, network.getName()).get(20, TimeUnit.SECONDS); }
            }
        }
    }
}
