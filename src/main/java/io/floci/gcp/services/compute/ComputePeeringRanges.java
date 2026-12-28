package io.floci.gcp.services.compute;

import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.JsonNodes;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.floci.gcp.services.compute.ComputeFieldErrors.invalid;
import static io.floci.gcp.services.compute.ComputeFieldErrors.isRange;
import static io.floci.gcp.services.compute.ComputeFieldErrors.notFound;
import static io.floci.gcp.services.compute.ComputeFieldErrors.relative;

/** Global internal addresses with the purpose VPC_PEERING: ranges of a network kept for a service producer. */
final class ComputePeeringRanges {
    static final String PURPOSE = "VPC_PEERING";
    private static final String SPECIFY =
            "The field must be specified for reserving internal IP Addresses. Please set a valid value for the field and retry the operation.";
    /** Where a range is looked for when the request names no address. */
    private static final List<String> POOLS = List.of("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16");

    private ComputePeeringRanges() {}

    static void create(ComputeService.Context c, ObjectNode r) {
        String purpose = JsonNodes.text(r.path("purpose"));
        if (purpose.equals("PRIVATE_SERVICE_CONNECT")) {
            throw GcpException.unimplemented("Private Service Connect addresses are not implemented");
        }
        if (purpose.equals("GCE_ENDPOINT")) {
            throw invalid("resource.purpose", purpose, "The given purpose cannot be set on Global Internal Addresses. Please check if the "
                    + "address you are trying to reserve should be a regional address or an external address.");
        }
        if (!purpose.equals(PURPOSE)) {
            throw invalid("resource.purpose", "UNSPECIFIED_PURPOSE", SPECIFY);
        }
        if (r.hasNonNull("subnetwork")) {
            throw invalid("resource.subnetwork", JsonNodes.text(r.path("subnetwork")),
                    "The field cannot be specified for reserving internal IP Addresses. Please unset the field and retry the operation.");
        }
        String reference = JsonNodes.text(r.path("network"), "");
        if (reference.isEmpty()) {
            throw invalid("resource.network", "", SPECIFY);
        }
        String path = c.path(reference);
        if (!path.matches("global/networks/[^/]+")) {
            throw invalid("resource.network", reference, "The URL is malformed.");
        }
        ObjectNode network = c.state.resources.get(path);
        if (network == null) {
            throw notFound(c, path);
        }
        r.put("network", c.link(path));
        int prefix = prefix(r);
        String address = JsonNodes.text(r.path("address"), "");
        if (address.isEmpty()) {
            address = free(c, network, prefix);
        } else {
            if (address.contains("/") || address.contains(":") || !isRange(address)) {
                throw invalid("resource.address", address, "Must be a valid IP address.");
            }
            if (!isRange(address + "/" + prefix)) {
                throw invalid("resource.address", address, "The field is not a valid IP address or does not match the given prefix length");
            }
            requireFree(c, network, address + "/" + prefix);
        }
        r.put("address", address).put("prefixLength", prefix).put("addressType", "INTERNAL").put("status", "RESERVED")
                .put("networkTier", "PREMIUM");
        // An insert ignores labels here; only setLabels sets them.
        r.remove("labels");
        if (!r.has("description")) {
            r.put("description", "");
        }
    }

    private static int prefix(ObjectNode r) {
        String value = JsonNodes.text(r.path("prefixLength"), "");
        if (value.isEmpty()) {
            throw invalid("resource.prefixLength", "0", SPECIFY);
        }
        int prefix;
        try {
            prefix = Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw invalid("resource.prefixLength", value, "Must be an integer");
        }
        if (prefix < 8 || prefix > 30) {
            throw invalid("resource.prefixLength", value, "The given prefix_length value is invalid, choose a value from 8 to 30.");
        }
        return prefix;
    }

    /** A range over a peer's subnet is allowed, as in Compute Engine; only an automatically chosen one avoids it. */
    private static void requireFree(ComputeService.Context c, ObjectNode network, String range) {
        if (JsonNodes.asBoolean(network.path("autoCreateSubnetworks")) && ComputeSubnetworkResources.overlap(range, ComputeAutoSubnets.BLOCK)) {
            throw unsupported("Invalid IP CIDR range: " + range + " conflicts with the range " + ComputeAutoSubnets.BLOCK
                    + " that is allocated for auto subnet mode subnetworks.");
        }
        for (Map.Entry<String, String> taken : taken(c, network)) {
            if (ComputeSubnetworkResources.overlap(range, taken.getKey())) {
                throw unsupported("Invalid IP CIDR range: " + range + " conflicts with IP range " + taken.getKey()
                        + " that was allocated by resource " + taken.getValue() + ".");
            }
        }
        for (ObjectNode route : routes(c, network)) {
            String destination = JsonNodes.text(route.path("destRange"));
            if (ComputeRouteResources.contains(range, destination)) {
                throw unsupported("Invalid IP CIDR range: " + range + " is hidden by destination range " + destination
                        + " of route " + relative(c, c.path(JsonNodes.text(route.path("selfLink")))) + ".");
            }
        }
    }

    /** The first range of this size that no subnet, reserved range or peer of the network uses, and that holds no route. */
    private static String free(ComputeService.Context c, ObjectNode network, int prefix) {
        List<String> used = new ArrayList<>(taken(c, network).stream().map(Map.Entry::getKey).toList());
        ComputeNetworkPeerings.activeRanges(c, network).forEach(range -> used.add(range.range()));
        if (JsonNodes.asBoolean(network.path("autoCreateSubnetworks"))) {
            used.add(ComputeAutoSubnets.BLOCK);
        }
        List<String> destinations = routes(c, network).stream().map(route -> JsonNodes.text(route.path("destRange"))).toList();
        long size = 1L << (32 - prefix);
        for (String pool : POOLS) {
            long[] bounds = ComputeNetworkResources.cidr(pool);
            for (long start = bounds[0]; start + size - 1 <= bounds[1]; start += size) {
                String address = ComputeNetworkResources.ip(start);
                String range = address + "/" + prefix;
                if (used.stream().noneMatch(taken -> ComputeSubnetworkResources.overlap(range, taken))
                        && destinations.stream().noneMatch(destination -> ComputeRouteResources.contains(range, destination))) {
                    return address;
                }
            }
        }
        throw unsupported("Failed to find a range for the request.");
    }

    /** Every subnet range and reserved range of a network, with the resource that holds it. */
    private static List<Map.Entry<String, String>> taken(ComputeService.Context c, ObjectNode network) {
        List<Map.Entry<String, String>> taken = new ArrayList<>();
        for (ObjectNode subnet : ComputeSubnetworkResources.subnets(c, network)) {
            String holder = relative(c, c.path(JsonNodes.text(subnet.path("selfLink"))));
            ComputeRouteResources.ranges(subnet).forEach(range -> taken.add(Map.entry(range, holder)));
        }
        for (ObjectNode range : reserved(c, network)) {
            taken.add(Map.entry(range(range), relative(c, c.path(JsonNodes.text(range.path("selfLink"))))));
        }
        return taken;
    }

    static List<ObjectNode> reserved(ComputeService.Context c, ObjectNode network) {
        return c.state.resources.values().stream().filter(r -> JsonNodes.text(r.path("kind")).equals("compute#address")
                && JsonNodes.text(r.path("purpose")).equals(PURPOSE) && r.has("prefixLength")
                && r.path("network").equals(network.path("selfLink"))).toList();
    }

    static String range(ObjectNode reserved) {
        return JsonNodes.text(reserved.path("address")) + "/" + JsonNodes.text(reserved.path("prefixLength"));
    }

    private static List<ObjectNode> routes(ComputeService.Context c, ObjectNode network) {
        return c.state.resources.values().stream().filter(r -> JsonNodes.text(r.path("kind")).equals("compute#route")
                && r.path("network").equals(network.path("selfLink"))).toList();
    }

    private static ComputeOperationFailure unsupported(String message) {
        return new ComputeOperationFailure("UNSUPPORTED_OPERATION", message);
    }
}
