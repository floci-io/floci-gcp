package io.floci.gcp.services.compute;

import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.JsonNodes;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static io.floci.gcp.services.compute.ComputeFieldErrors.dropEmpty;
import static io.floci.gcp.services.compute.ComputeFieldErrors.invalid;
import static io.floci.gcp.services.compute.ComputeFieldErrors.isRange;
import static io.floci.gcp.services.compute.ComputeFieldErrors.missing;
import static io.floci.gcp.services.compute.ComputeFieldErrors.name;
import static io.floci.gcp.services.compute.ComputeFieldErrors.notFound;
import static io.floci.gcp.services.compute.ComputeFieldErrors.number;
import static io.floci.gcp.services.compute.ComputeFieldErrors.relative;
import static io.floci.gcp.services.compute.ComputeFieldErrors.strings;

/**
 * Static routes, and the routes Compute Engine creates itself. A network's default internet route is stored, because
 * it can be deleted. Subnet and peering routes are worked out on every read, because they only ever follow the subnets and peerings.
 */
@ApplicationScoped
public class ComputeRouteResources implements ComputeResourceHandler {
    private static final String DEFAULT_GATEWAY = "global/gateways/default-internet-gateway";
    private static final List<String> NEXT_HOPS =
            List.of("nextHopGateway", "nextHopIp", "nextHopInstance", "nextHopVpnTunnel", "nextHopIlb");
    private static final Set<String> OUTPUT_ONLY = Set.of("nextHopNetwork", "nextHopPeering", "nextHopHub", "nextHopMed",
            "nextHopOrigin", "nextHopInterRegionCost", "nextHopInterconnectAttachment", "routeType", "routeStatus",
            "asPaths", "warnings", "params");

    @Override
    public boolean handles(String collection) {
        return collection.equals("routes");
    }

    @Override
    public void create(ComputeService.Context c, ObjectNode r) {
        c.scope("global");
        if (isSubnetRoute(c) || isPeeringRoute(c)) {
            throw GcpException.alreadyExists("Resource already exists: " + c.key());
        }
        r.remove(OUTPUT_ONLY);
        strings(r, "tags");
        dropEmpty(r);
        if (!r.has("network")) {
            throw missing("resource.network");
        }
        String network = c.path(JsonNodes.text(r.path("network")));
        if (!network.matches("global/networks/[^/]+")) {
            throw invalid("resource.network", JsonNodes.text(r.path("network")), "The URL is malformed.");
        }
        if (!c.state.resources.containsKey(network)) {
            throw notFound(c, network);
        }
        r.put("network", c.link(network));
        String range = JsonNodes.text(r.path("destRange"), "");
        if (range.isEmpty()) {
            throw invalid("resource.destRange", "", " is not a valid IP address range.");
        }
        if (!isRange(range)) {
            throw invalid("resource.destRange", range, "Must be a CIDR address range.");
        }
        number(r, "priority", "resource.priority", 0, 65535);
        if (!r.has("priority")) {
            r.put("priority", 1000);
        }
        int index = 0;
        for (JsonNode tag : r.path("tags")) {
            name("resource.tags[" + index++ + "]", JsonNodes.text(tag));
        }
        List<String> subnets = subnetRanges(c, c.link(network));
        nextHop(c, r, subnets);
        ObjectNode owner = c.state.resources.get(network);
        for (ObjectNode subnet : ComputeSubnetworkResources.subnets(c, owner)) {
            if (ComputeSubnetworkResources.sharesRoutes(subnet)) {
                continue;
            }
            for (String taken : ranges(subnet)) {
                if (contains(taken, range)) {
                    throw new ComputeOperationFailure("UNSUPPORTED_OPERATION", range + " hides the address space of the network (" + taken
                            + "). Cannot change the routing of packets destined for the network.");
                }
            }
        }
        for (ObjectNode reserved : ComputePeeringRanges.reserved(c, owner)) {
            String taken = ComputePeeringRanges.range(reserved);
            if (contains(taken, range)) {
                throw new ComputeOperationFailure("UNSUPPORTED_OPERATION", range + " hides the reserved IP range (" + taken + ").");
            }
        }
        for (ComputeNetworkPeerings.PeerRange peer : ComputeNetworkPeerings.activeRanges(c, owner)) {
            if (!peer.sharesRoutes() && contains(peer.range(), range)) {
                throw new ComputeOperationFailure("UNSUPPORTED_OPERATION", range + " hides the address space of the peer network from peering ("
                        + peer.peering() + "). Cannot change the routing of packets destined for the peer network.");
            }
        }
        if (!r.has("description")) {
            r.put("description", "");
        }
    }

    /** A subnet range cannot take in a static route's destination, just as no route can be created inside one. */
    static void requireNoneInside(ComputeService.Context c, JsonNode network, String range) {
        inside(c, network, range).ifPresent(route -> {
            throw new ComputeOperationFailure("INVALID_USAGE", "The destination range " + JsonNodes.text(route.path("destRange")) + " of route "
                    + JsonNodes.text(route.path("name")) + " hides the subnetwork IP range " + range + ".");
        });
    }

    /** A static route of a network whose whole destination lies in a range. */
    static Optional<ObjectNode> inside(ComputeService.Context c, JsonNode network, String range) {
        return c.state.resources.values().stream().filter(route -> JsonNodes.text(route.path("kind")).equals("compute#route")
                && route.path("network").equals(network) && contains(range, JsonNodes.text(route.path("destRange")))).findFirst();
    }

    private static void nextHop(ComputeService.Context c, ObjectNode r, List<String> subnets) {
        List<String> hops = NEXT_HOPS.stream().filter(r::has).toList();
        if (hops.size() != 1) {
            throw GcpException.invalidArgument("Invalid resource usage: 'A Route must specify at "
                    + (hops.isEmpty() ? "least" : "most") + " one type of next hop.'.").withReason("invalidResourceUsage");
        }
        String field = hops.getFirst();
        String value = JsonNodes.text(r.path(field));
        String path = c.path(value);
        switch (field) {
            case "nextHopGateway" -> {
                if (!path.contains("/")) {
                    throw GcpException.notFound("Permission denied on resource or it may not exist.");
                }
                if (!path.equals(DEFAULT_GATEWAY)) {
                    throw invalid("resource.nextHopGateway", value, "Invalid gateway specified for Route: " + relative(c, path));
                }
                r.put(field, c.link(path));
            }
            case "nextHopIp" -> {
                if (value.contains("/") || !isRange(value)) {
                    throw invalid("resource.nextHopIp", value, "Must be a valid IP address.");
                }
                if (value.contains(":")) {
                    throw GcpException.unimplemented("IPv6 next hops are not implemented");
                }
                if (subnets.stream().noneMatch(subnet -> contains(subnet, value))) {
                    throw invalid("resource.nextHopIp", value,
                            value + " must lie within the address spaces of (" + String.join(", ", subnets) + ").");
                }
            }
            case "nextHopInstance" -> {
                if (!path.matches("zones/[^/]+/instances/[^/]+")) {
                    throw invalid("resource.nextHopInstance", value, "The URL is malformed.");
                }
                r.put(field, c.link(path));
            }
            default -> {
                if (!path.contains("/")) {
                    throw GcpException.unimplemented("Routes through " + field + " are not implemented");
                }
                // The emulator serves no VPN tunnels and no regional forwarding rules, so none can be found.
                throw new ComputeOperationFailure("RESOURCE_NOT_FOUND", notFound(c, path).getMessage());
            }
        }
    }

    /** Creates the route every new network starts with. */
    static void createDefault(ComputeService.Context c, ObjectNode network) {
        String name = defaultRouteName(network);
        ObjectNode route = route(c, network, name, "Default route to the Internet.", "0.0.0.0/0", 1000);
        route.put("creationTimestamp", JsonNodes.text(network.path("creationTimestamp")));
        route.put("nextHopGateway", c.link(DEFAULT_GATEWAY));
        c.put("global/routes/" + name, route);
    }

    /** The default route goes with its network; a route a user created keeps the network in use. */
    static void deleteDefault(ComputeService.Context c, ObjectNode network) {
        c.state.resources.remove("global/routes/" + defaultRouteName(network));
    }

    static void requireDeletable(ComputeService.Context c) {
        if (isSubnetRoute(c)) {
            throw GcpException.invalidArgument("The local route cannot be deleted.").withReason("badRequest");
        }
        if (isPeeringRoute(c)) {
            throw GcpException.invalidArgument("The auto-generated peering route cannot be deleted.").withReason("badRequest");
        }
    }

    private static boolean isSubnetRoute(ComputeService.Context c) {
        return subnetRoutes(c).stream().anyMatch(route -> JsonNodes.text(route.path("name")).equals(c.name()));
    }

    private static boolean isPeeringRoute(ComputeService.Context c) {
        return peeringRoutes(c).stream().anyMatch(route -> JsonNodes.text(route.path("name")).equals(c.name()));
    }

    /** Adds what is worked out on every read to a private copy of the project: subnet routes and next hop warnings. */
    static void addComputed(ComputeService.Context c) {
        for (ObjectNode route : c.state.resources.values()) {
            if (JsonNodes.text(route.path("kind")).equals("compute#route")) {
                warnings(c, route);
            }
        }
        List<ObjectNode> computed = new ArrayList<>(subnetRoutes(c));
        computed.addAll(peeringRoutes(c));
        for (ObjectNode route : computed) {
            c.put("global/routes/" + JsonNodes.text(route.path("name")), route);
        }
    }

    /** The subnet routes every network has through its active peerings. */
    private static List<ObjectNode> peeringRoutes(ComputeService.Context c) {
        List<ObjectNode> routes = new ArrayList<>();
        for (ObjectNode network : c.state.resources.values()) {
            for (ComputeNetworkPeerings.PeerRange peer : ComputeNetworkPeerings.activeRanges(c, network)) {
                if (!peer.routed()) {
                    continue;
                }
                String name = "peering-route-" + hash(JsonNodes.text(network.path("id")) + " " + JsonNodes.text(network.path("selfLink"))
                        + " " + peer.peering() + " " + peer.range());
                ObjectNode route = route(c, network, name, "Auto generated route via peering [" + peer.peering() + "].", peer.range(), 0);
                route.put("creationTimestamp", JsonNodes.text(network.path("creationTimestamp")));
                route.put("nextHopPeering", peer.peering());
                routes.add(route);
            }
        }
        return routes;
    }

    private static List<ObjectNode> subnetRoutes(ComputeService.Context c) {
        List<ObjectNode> routes = new ArrayList<>();
        for (ObjectNode subnet : c.state.resources.values()) {
            if (!JsonNodes.text(subnet.path("kind")).equals("compute#subnetwork")) {
                continue;
            }
            ObjectNode network = c.state.resources.get(c.path(JsonNodes.text(subnet.path("network"))));
            for (String range : ranges(subnet)) {
                String name = "default-route-r-" + hash(JsonNodes.text(subnet.path("id")) + " "
                        + JsonNodes.text(subnet.path("selfLink")) + " " + range);
                ObjectNode route = route(c, network, name, "Default local route to the subnetwork " + range + ".", range, 0);
                route.put("creationTimestamp", JsonNodes.text(subnet.path("creationTimestamp")));
                route.set("nextHopNetwork", network.path("selfLink"));
                routes.add(route);
            }
        }
        return routes;
    }

    private static ObjectNode route(ComputeService.Context c, ObjectNode network, String name, String description,
                                    String range, int priority) {
        long id = ByteBuffer.wrap(digest(name)).getLong() & Long.MAX_VALUE;
        ObjectNode route = c.object().put("kind", "compute#route").put("id", Long.toString(id)).put("name", name)
                .put("description", description).put("destRange", range).put("priority", priority)
                .put("selfLink", c.link("global/routes/" + name));
        route.set("network", network.path("selfLink"));
        return route;
    }

    private static void warnings(ComputeService.Context c, ObjectNode route) {
        if (route.has("nextHopIp")) {
            String address = JsonNodes.text(route.path("nextHopIp"));
            String network = JsonNodes.text(route.path("network"));
            if (!assigned(c, network, address)) {
                ObjectNode warning = warning(route, "NEXT_HOP_ADDRESS_NOT_ASSIGNED", "Next hop ip address '" + address
                        + "' is not assigned to the primary IP address of any instance on '" + network
                        + "'.  Please ensure that the address is assigned to the primary IP address of an instance on the route's network.");
                warning.withArray("data").addObject().put("key", "ip_address").put("value", address);
                warning.withArray("data").addObject().put("key", "route_network").put("value", network);
            }
        } else if (route.has("nextHopInstance")) {
            String instance = JsonNodes.text(route.path("nextHopInstance"));
            if (!c.state.resources.containsKey(c.path(instance))) {
                warning(route, "NEXT_HOP_INSTANCE_NOT_FOUND", "Next hop instance '" + instance + "' does not exist.")
                        .withArray("data").addObject().put("key", "instance").put("value", instance);
            }
        }
    }

    private static ObjectNode warning(ObjectNode route, String code, String message) {
        return route.putArray("warnings").addObject().put("code", code).put("message", message);
    }

    private static boolean assigned(ComputeService.Context c, String network, String address) {
        for (ObjectNode instance : c.state.resources.values()) {
            for (JsonNode nic : instance.path("networkInterfaces")) {
                if (JsonNodes.text(nic.path("network")).equals(network) && JsonNodes.text(nic.path("networkIP")).equals(address)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static List<String> subnetRanges(ComputeService.Context c, String network) {
        List<String> ranges = new ArrayList<>();
        for (ObjectNode subnet : c.state.resources.values()) {
            if (JsonNodes.text(subnet.path("kind")).equals("compute#subnetwork")
                    && JsonNodes.text(subnet.path("network")).equals(network)) {
                ranges.addAll(ranges(subnet));
            }
        }
        return ranges;
    }

    static List<String> ranges(ObjectNode subnet) {
        List<String> ranges = new ArrayList<>();
        ranges.add(JsonNodes.text(subnet.path("ipCidrRange")));
        for (JsonNode secondary : subnet.path("secondaryIpRanges")) {
            ranges.add(JsonNodes.text(secondary.path("ipCidrRange")));
        }
        return ranges;
    }

    /** Whether an IPv4 range or address lies inside {@code outer}. */
    static boolean contains(String outer, String inner) {
        if (inner.contains(":") || !isRange(outer)) {
            return false;
        }
        long[] within = ComputeNetworkResources.cidr(outer);
        long[] range = ComputeNetworkResources.cidr(inner.contains("/") ? inner : inner + "/32");
        return range[0] >= within[0] && range[1] <= within[1];
    }

    private static String defaultRouteName(ObjectNode network) {
        return "default-route-" + hash(JsonNodes.text(network.path("id")) + " " + JsonNodes.text(network.path("selfLink")));
    }

    private static String hash(String value) {
        return HexFormat.of().formatHex(digest(value), 0, 8);
    }

    private static byte[] digest(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
