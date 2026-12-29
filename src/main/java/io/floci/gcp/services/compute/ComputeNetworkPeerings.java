package io.floci.gcp.services.compute;

import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.JsonNodes;
import io.floci.gcp.core.common.ProjectNumbers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static io.floci.gcp.services.compute.ComputeFieldErrors.invalid;
import static io.floci.gcp.services.compute.ComputeFieldErrors.missing;
import static io.floci.gcp.services.compute.ComputeFieldErrors.relative;

/**
 * VPC Network Peering. Each network stores its own side of a peering, which is ACTIVE while the other network has a
 * peering back. The other side of a private services connection belongs to Google, and always peers back.
 */
final class ComputeNetworkPeerings {
    private static final String WAITING = "Waiting for peer network to connect.";
    private static final String FAILED = "Peer network tried to connect and failed.";
    private static final String CONNECTED = "Connected.";
    /** The switches an add or an update can set, with the value a new peering has. */
    private static final Map<String, Boolean> SWITCHES = Map.of("exportCustomRoutes", false, "importCustomRoutes", false,
            "exportSubnetRoutesWithPublicIp", true, "importSubnetRoutesWithPublicIp", false);
    private static final String IMPORT_PUBLIC = "importSubnetRoutesWithPublicIpFromPeer";
    /** Every IPv4 range https://docs.cloud.google.com/vpc/docs/subnets#valid-ranges lists as private. */
    private static final List<String> PRIVATE_RANGES = List.of("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "100.64.0.0/10",
            "192.0.0.0/24", "192.0.2.0/24", "198.51.100.0/24", "203.0.113.0/24", "192.88.99.0/24", "198.18.0.0/15", "240.0.0.0/4");
    private static final Set<String> STACK_TYPES = Set.of("IPV4_ONLY", "IPV4_IPV6");

    private ComputeNetworkPeerings() {}

    static void add(ComputeService.Context c, ObjectNode network, ObjectNode body) {
        boolean current = body.hasNonNull("networkPeering");
        ObjectNode input = current ? ComputeService.requireObject(body.get("networkPeering"), "networkPeering") : body;
        if (current && body.hasNonNull("name")) {
            throw invalid("name", JsonNodes.text(body.path("name")), "A network peering add request has both name and "
                    + "network_peering/name set while only one, preferably network_peering/name, is expected.");
        }
        String peerField = current ? "network" : "peerNetwork";
        if (!input.hasNonNull(peerField)) {
            throw missing("peerNetwork");
        }
        if (!input.hasNonNull("name")) {
            throw missing("name");
        }
        String name = JsonNodes.text(input.path("name"));
        ComputeFieldErrors.name(current ? "networkPeering.name" : "name", name);
        String reference = JsonNodes.text(input.path(peerField));
        String peer = c.path(reference);
        if (!peer.matches("global/networks/[^/]+")) {
            throw invalid(current ? "networkPeering.network" : peerField, reference, "The URL is malformed.");
        }
        String link = c.link(peer);
        if (link.equals(selfLink(network))) {
            throw refused("A network cannot create a peering with itself. Select another network to peer with.");
        }
        if (!JsonNodes.asBoolean(input.path(current ? "exchangeSubnetRoutes" : "autoCreateRoutes"))) {
            throw refused("Only full mesh configuration across peered networks is supported currently "
                    + "(autoCreateRoutes/exchangeSubnetRoutes must be set to true in the API request).");
        }
        for (JsonNode existing : network.path("peerings")) {
            boolean sameName = name.equals(name(existing));
            boolean sameNetwork = link.equals(JsonNodes.text(existing.path("network")));
            if (sameName && sameNetwork) {
                return;
            }
            if (sameNetwork) {
                throw refused("There is already a peering (" + name(existing) + ") with the same network. Select another network.");
            }
            if (sameName) {
                throw refused("There is already a peering with the same name. Enter a different name.");
            }
        }
        ObjectNode peering = store(network, name, link);
        settings(peering, input);
        if (otherSide(c, network, peering).isPresent()) {
            requireNoOverlap(c, network, c.state.resources.get(peer));
        }
        refreshBoth(c, network, peering);
    }

    static void update(ComputeService.Context c, ObjectNode network, ObjectNode body) {
        if (!body.hasNonNull("networkPeering")) {
            throw refused("A network peering update request is missing network peering information.");
        }
        ObjectNode input = ComputeService.requireObject(body.get("networkPeering"), "networkPeering");
        ObjectNode peering = require(c, network, name(input));
        settings(peering, input);
        refreshBoth(c, network, peering);
    }

    static void remove(ComputeService.Context c, ObjectNode network, String name) {
        ObjectNode peering = require(c, network, name);
        ArrayNode kept = ComputeService.object().putArray("peerings");
        for (JsonNode existing : network.path("peerings")) {
            if (!name.equals(name(existing))) {
                kept.add(existing);
            }
        }
        if (kept.isEmpty()) {
            network.remove("peerings");
        } else {
            network.set("peerings", kept);
        }
        ObjectNode peer = c.state.resources.get(localPeer(c, peering));
        if (peer != null) {
            peeringWith(peer, network).ifPresent(back -> refresh(c, peer, back));
        }
    }

    /** Shows a changed MTU on the peerings other networks have with this one. */
    static void refreshPeers(ComputeService.Context c, ObjectNode network) {
        for (JsonNode peering : network.path("peerings")) {
            ObjectNode peer = c.state.resources.get(localPeer(c, peering));
            if (peer != null) {
                peeringWith(peer, network).ifPresent(back -> refresh(c, peer, back));
            }
        }
    }

    /** A deleted network takes its peerings along, and the networks it was connected to lose their connection. */
    static void removeAll(ComputeService.Context c, ObjectNode network) {
        for (ObjectNode peering : ComputeService.objectArray(network, "peerings")) {
            remove(c, network, name(peering));
        }
    }

    /** {@code networks.listPeeringRoutes}: the subnet routes an active peering exchanges, whose region does not matter. */
    static ObjectNode routes(ComputeService.Context c, ObjectNode network, Map<String, String> query) {
        String name = query.getOrDefault("peeringName", "");
        if (name.isEmpty()) {
            throw missing("peeringName");
        }
        String direction = query.getOrDefault("direction", "");
        if (!Set.of("INCOMING", "OUTGOING").contains(direction)) {
            throw missing("direction");
        }
        String region = query.getOrDefault("region", "");
        if (region.isEmpty()) {
            throw missing("region");
        }
        if (!c.regions().contains(region)) {
            throw invalid("region", region, "The specified region is not a valid region.");
        }
        ObjectNode peering = find(network, name)
                .orElseThrow(() -> invalid("peeringName", name, "The specified peering does not exist."));
        if (!active(peering)) {
            throw invalid("peeringName", name, "The specified peering is not active.");
        }
        ObjectNode result = ComputeService.object().put("kind", "compute#exchangedPeeringRoutesList");
        ArrayNode items = result.putArray("items");
        ObjectNode source = direction.equals("OUTGOING") ? network : c.state.resources.get(localPeer(c, peering));
        if (source == null) {
            return result;
        }
        for (ObjectNode subnet : ComputeSubnetworkResources.subnets(c, source)) {
            String home = JsonNodes.text(subnet.path("region"));
            for (String range : ComputeRouteResources.ranges(subnet)) {
                if (!exchanged(peering, range, direction.equals("OUTGOING") ? "exportSubnetRoutesWithPublicIpToPeer" : IMPORT_PUBLIC)) {
                    continue;
                }
                items.addObject().put("destRange", range).put("type", "SUBNET_PEERING_ROUTE")
                        .put("nextHopRegion", home.substring(home.lastIndexOf('/') + 1)).put("priority", 0).put("imported", true);
            }
        }
        return result;
    }

    /** A subnet range behind an active peering, whether the network has a route to it, and whether static routes may go inside. */
    record PeerRange(String peering, String range, boolean routed, boolean sharesRoutes) {}

    /** Ranges outside Google's private ones are exchanged only when one side exports and the other imports them. */
    private static boolean exchanged(JsonNode peering, String range, String publicSwitch) {
        return PRIVATE_RANGES.stream().anyMatch(block -> ComputeRouteResources.contains(block, range))
                || JsonNodes.asBoolean(peering.path("connectionStatus").path("trafficConfiguration").path(publicSwitch));
    }

    static List<PeerRange> activeRanges(ComputeService.Context c, ObjectNode network) {
        List<PeerRange> ranges = new ArrayList<>();
        for (JsonNode peering : network.path("peerings")) {
            ObjectNode peer = c.state.resources.get(localPeer(c, peering));
            if (peer == null || !active(peering)) {
                continue;
            }
            for (ObjectNode subnet : ComputeSubnetworkResources.subnets(c, peer)) {
                for (String range : ComputeRouteResources.ranges(subnet)) {
                    ranges.add(new PeerRange(name(peering), range, exchanged(peering, range, IMPORT_PUBLIC),
                            ComputeSubnetworkResources.sharesRoutes(subnet)));
                }
            }
        }
        return ranges;
    }

    /** The active peering whose network has a static route inside a range, whether or not the two exchange their routes. */
    static Optional<String> peeringWithRouteInside(ComputeService.Context c, ObjectNode network, String range) {
        return ComputeService.objectArray(network, "peerings").stream()
                .filter(peering -> active(peering) && ComputeRouteResources.inside(c, peering.path("network"), range).isPresent())
                .map(ComputeNetworkPeerings::name).findFirst();
    }

    /** Adds the consumer's side of a private services connection, which is active at once. */
    static void addProducer(ComputeService.Context c, ObjectNode network, String name, String producerNetwork) {
        ObjectNode peering = store(network, name, producerNetwork);
        settings(peering, ComputeService.object().put("exportSubnetRoutesWithPublicIp", false));
        refresh(c, network, peering);
    }

    static boolean has(ObjectNode network, String name) {
        return find(network, name).isPresent();
    }

    private static ObjectNode store(ObjectNode network, String name, String peer) {
        ObjectNode peering = network.withArray("peerings").addObject().put("name", name).put("network", peer)
                .put("autoCreateRoutes", true).put("exchangeSubnetRoutes", true).put("stackType", "IPV4_ONLY")
                .put("updateStrategy", "INDEPENDENT");
        SWITCHES.forEach(peering::put);
        return peering;
    }

    /** Compute Engine ignores the other fields of an update, and a stack type it does not know. */
    private static void settings(ObjectNode peering, ObjectNode input) {
        if (JsonNodes.text(input.path("updateStrategy")).equals("CONSENSUS")) {
            throw GcpException.unimplemented("Consensus peerings are not implemented");
        }
        for (String field : SWITCHES.keySet()) {
            if (input.hasNonNull(field)) {
                peering.put(field, JsonNodes.asBoolean(input.path(field)));
            }
        }
        String stackType = JsonNodes.text(input.path("stackType"));
        if (STACK_TYPES.contains(stackType)) {
            peering.put("stackType", stackType);
        }
    }

    private static void refreshBoth(ComputeService.Context c, ObjectNode network, ObjectNode peering) {
        refresh(c, network, peering);
        ObjectNode peer = c.state.resources.get(localPeer(c, peering));
        if (peer != null) {
            peeringWith(peer, network).ifPresent(back -> refresh(c, peer, back));
        }
    }

    /** Works out the state of one side from the other side. */
    private static void refresh(ComputeService.Context c, ObjectNode network, ObjectNode peering) {
        Optional<ObjectNode> other = otherSide(c, network, peering);
        boolean wasActive = active(peering);
        peering.remove(List.of("connectionStatus", "peerMtu"));
        if (other.isEmpty()) {
            if (wasActive || !peering.has("state")) {
                state(peering, "INACTIVE", wasActive ? FAILED : WAITING);
            }
            return;
        }
        state(peering, "ACTIVE", CONNECTED);
        ObjectNode peer = c.state.resources.get(localPeer(c, peering));
        if (peer != null && peer.has("mtu")) {
            peering.set("peerMtu", peer.get("mtu"));
        }
        ObjectNode back = other.get();
        boolean dualStack = both(peering, back, "stackType", "stackType", "IPV4_IPV6");
        peering.putObject("connectionStatus").put("updateStrategy", "INDEPENDENT").putObject("trafficConfiguration")
                .put("stackType", dualStack ? "IPV4_IPV6" : "IPV4_ONLY")
                .put("importCustomRoutesFromPeer", both(peering, back, "importCustomRoutes", "exportCustomRoutes", "true"))
                .put("exportCustomRoutesToPeer", both(peering, back, "exportCustomRoutes", "importCustomRoutes", "true"))
                .put("importSubnetRoutesWithPublicIpFromPeer",
                        both(peering, back, "importSubnetRoutesWithPublicIp", "exportSubnetRoutesWithPublicIp", "true"))
                .put("exportSubnetRoutesWithPublicIpToPeer",
                        both(peering, back, "exportSubnetRoutesWithPublicIp", "importSubnetRoutesWithPublicIp", "true"));
    }

    private static boolean both(ObjectNode peering, ObjectNode back, String field, String backField, String value) {
        return JsonNodes.text(peering.path(field)).equals(value) && JsonNodes.text(back.path(backField)).equals(value);
    }

    private static void state(ObjectNode peering, String state, String details) {
        peering.put("state", state).put("stateDetails", "[" + Instant.now().truncatedTo(ChronoUnit.MILLIS) + "]: " + details);
    }

    /** The peering the other network has back to this one, or empty while it has none. */
    private static Optional<ObjectNode> otherSide(ComputeService.Context c, ObjectNode network, ObjectNode peering) {
        String path = localPeer(c, peering);
        if (path.isEmpty()) {
            return Optional.of(ComputeService.object().put("stackType", "IPV4_ONLY").put("importCustomRoutes", true)
                    .put("exportCustomRoutes", true));
        }
        ObjectNode peer = c.state.resources.get(path);
        return peer == null ? Optional.empty() : peeringWith(peer, network);
    }

    /** The key of the peer network in this project, or an empty string when it belongs to a service producer. */
    private static String localPeer(ComputeService.Context c, JsonNode peering) {
        String link = JsonNodes.text(peering.path("network"));
        String project = c.link("");
        return link.startsWith(project) ? link.substring(project.length()) : "";
    }

    private static Optional<ObjectNode> peeringWith(ObjectNode network, ObjectNode peer) {
        return ComputeService.objectArray(network, "peerings").stream()
                .filter(peering -> peering.path("network").equals(peer.path("selfLink"))).findFirst();
    }

    /** Networks cannot connect while their subnets overlap, or while a subnet of one holds a static route of the other. */
    private static void requireNoOverlap(ComputeService.Context c, ObjectNode localNetwork, ObjectNode peerNetwork) {
        List<ObjectNode> locals = ComputeSubnetworkResources.subnets(c, localNetwork);
        for (ObjectNode remote : ComputeSubnetworkResources.subnets(c, peerNetwork)) {
            for (String theirs : ComputeRouteResources.ranges(remote)) {
                for (ObjectNode local : locals) {
                    for (String ours : ComputeRouteResources.ranges(local)) {
                        if (ComputeSubnetworkResources.overlap(theirs, ours)) {
                            throw overlapping(c, localNetwork, peerNetwork, theirs, ours, local);
                        }
                    }
                }
                if (!ComputeSubnetworkResources.sharesRoutes(remote)) {
                    ComputeRouteResources.inside(c, localNetwork.path("selfLink"), theirs).ifPresent(route -> {
                        throw overlapping(c, localNetwork, peerNetwork, theirs, JsonNodes.text(route.path("destRange")), route);
                    });
                }
            }
        }
        for (ObjectNode local : locals) {
            if (ComputeSubnetworkResources.sharesRoutes(local)) {
                continue;
            }
            for (String ours : ComputeRouteResources.ranges(local)) {
                ComputeRouteResources.inside(c, peerNetwork.path("selfLink"), ours).ifPresent(route -> {
                    throw overlapping(c, localNetwork, peerNetwork, JsonNodes.text(route.path("destRange")), ours, local);
                });
            }
        }
    }

    /** Fails the new peering, which also changes what the waiting one of the peer network says. */
    private static ComputeOperationFailure overlapping(ComputeService.Context c, ObjectNode localNetwork, ObjectNode peerNetwork,
                                                       String theirs, String ours, ObjectNode holder) {
        String network = c.path(selfLink(localNetwork));
        String peer = c.path(selfLink(peerNetwork));
        return new ComputeOperationFailure("UNSUPPORTED_OPERATION", "An IP range in the peer network (" + theirs
                + ") overlaps with an IP range in the local network (" + ours + ") allocated by resource ("
                + relative(c, c.path(selfLink(holder))) + ").", kept -> peeringWith(kept.state.resources.get(peer),
                kept.state.resources.get(network)).ifPresent(waiting -> state(waiting, "INACTIVE", FAILED)));
    }

    private static ObjectNode require(ComputeService.Context c, ObjectNode network, String name) {
        return find(network, name).orElseThrow(() -> refused("There is no peering (" + name
                + ") for the network (GLOBAL:global/PROJECT:" + ProjectNumbers.of(c.project()) + "/NETWORK:" + name(network) + ")."));
    }

    private static Optional<ObjectNode> find(ObjectNode network, String name) {
        return ComputeService.objectArray(network, "peerings").stream()
                .filter(peering -> name(peering).equals(name)).findFirst();
    }

    private static boolean active(JsonNode peering) {
        return JsonNodes.text(peering.path("state")).equals("ACTIVE");
    }

    private static String name(JsonNode resource) {
        return JsonNodes.text(resource.path("name"));
    }

    private static String selfLink(ObjectNode resource) {
        return JsonNodes.text(resource.path("selfLink"));
    }

    private static GcpException refused(String message) {
        return GcpException.invalidArgument(message).withReason("badRequest");
    }
}
