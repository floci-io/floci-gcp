package io.floci.gcp.services.compute;

import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.JsonNodes;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import static io.floci.gcp.services.compute.ComputeNetworkResources.cidr;
import static io.floci.gcp.services.compute.ComputeNetworkResources.invalidValue;
import static io.floci.gcp.services.compute.ComputeNetworkResources.ip;
import static io.floci.gcp.services.compute.ComputeService.fingerprint;
import static io.floci.gcp.services.compute.ComputeService.object;
import static io.floci.gcp.services.compute.ComputeService.objectArray;
import static io.floci.gcp.services.compute.ComputeService.requireObject;
import static io.floci.gcp.services.compute.ComputeService.required;

/** Regional subnetworks, including the ones an auto mode network creates for itself. */
@ApplicationScoped
public class ComputeSubnetworkResources implements ComputeResourceHandler {
    private static final Set<String> INTERVALS = Set.of("INTERVAL_5_SEC", "INTERVAL_30_SEC", "INTERVAL_1_MIN",
            "INTERVAL_5_MIN", "INTERVAL_10_MIN", "INTERVAL_15_MIN");
    private static final Set<String> LOG_METADATA = Set.of("EXCLUDE_ALL_METADATA", "INCLUDE_ALL_METADATA", "CUSTOM_METADATA");
    /** Fields Compute Engine can patch and the emulator cannot. */
    private static final Set<String> UNSUPPORTED_UPDATES = Set.of("purpose", "role", "stackType", "ipv6AccessType", "ipCollection",
            "privateIpv6GoogleAccess", "resolveSubnetMask");

    @Override
    public boolean handles(String kind) { return kind.equals("subnetworks"); }

    @Override
    public void create(ComputeService.Context c, ObjectNode r) {
        c.scope("regions");
        ObjectNode network = c.reference(r, "network", "networks");
        String range = primaryRange(required(r, "ipCidrRange"), "resource.ipCidrRange", "Must be a CIDR address range.");
        requireOutsideBlock(network, range, "resource.ipCidrRange");
        List<ObjectNode> secondary = secondaryRanges(r);
        List<String> own = new ArrayList<>(List.of(range));
        for (int i = 0; i < secondary.size(); i++) {
            String added = JsonNodes.text(secondary.get(i).path("ipCidrRange"));
            requireOutsideBlock(network, added, "resource.secondaryIpRanges[" + i + "].ipCidrRange");
            for (String other : own) {
                if (overlap(added, other)) {
                    throw invalidValue("resource.secondaryIpRanges[" + i + "].ipCidrRange", added,
                            "Secondary range overlaps with another range in this subnetwork: " + other + ".");
                }
            }
            own.add(added);
        }
        if (secondary.isEmpty()) { r.remove("secondaryIpRanges"); }
        ObjectNode logging = object();
        for (String field : List.of("logConfig", "enableFlowLogs")) {
            if (r.has(field)) { logging.set(field, r.remove(field)); }
        }
        flowLogs(r, logging);
        for (String added : own) { requireFree(c, r, added); }
        complete(r, range);
        network.withArray("subnetworks").add(JsonNodes.text(r.path("selfLink")));
    }

    /** {@code subnetworks.patch}: one field at a time, guarded by the fingerprint. */
    @Override
    public void update(ComputeService.Context c, ObjectNode r, ObjectNode body, String verb) {
        if (!verb.equals("PATCH")) {
            ComputeResourceHandler.super.update(c, r, body, verb);
            return;
        }
        if (!body.hasNonNull("fingerprint")) {
            throw GcpException.invalidArgument("Required field 'resource.fingerprint' not specified").withReason("required");
        }
        if (!body.get("fingerprint").equals(r.path("fingerprint"))) { throw GcpException.conditionNotMet("Invalid fingerprint."); }
        List<String> fixed = new ArrayList<>();
        Set<String> modified = new HashSet<>();
        for (Map.Entry<String, JsonNode> e : body.properties()) {
            String field = e.getKey();
            JsonNode value = e.getValue();
            if (field.equals("fingerprint") || value.equals(r.path(field)) || field.equals("allowSubnetCidrRoutesOverlap") && value.isNull()
                    || !r.has(field) && (value.isNull() || value.isArray() && value.isEmpty())) { continue; }
            switch (field) {
                case "logConfig", "enableFlowLogs" -> modified.add("logConfig");
                case "secondaryIpRanges", "allowSubnetCidrRoutesOverlap" -> modified.add(field);
                default -> {
                    if (UNSUPPORTED_UPDATES.contains(field)) { throw GcpException.unimplemented("Updating subnetwork " + field + " is not implemented"); }
                    fixed.add(field);
                }
            }
        }
        if (!fixed.isEmpty()) {
            throw GcpException.invalidArgument("Invalid value for field 'resource'. The following field(s) specified in the request cannot be modified: " + fixed);
        }
        if (modified.size() > 1) {
            throw GcpException.invalidArgument("Invalid value for field 'resource'. Only one field at a time can be modified in the request. "
                    + "The modified fields were: "
                    + Stream.of("secondaryIpRanges", "allowSubnetCidrRoutesOverlap", "logConfig").filter(modified::contains).toList() + ".");
        }
        ObjectNode before = r.deepCopy();
        if (modified.contains("logConfig")) { flowLogs(r, body); }
        if (modified.contains("secondaryIpRanges")) { patchSecondaryRanges(c, r, body); }
        if (modified.contains("allowSubnetCidrRoutesOverlap")) { patchRoutesOverlap(c, r, body); }
        refreshFingerprint(r, before);
    }

    @Override
    public String updateOperationType(ComputeService.Context c, ObjectNode body, String verb) { return "compute.subnetworks.patch"; }

    @Override
    public void action(ComputeService.Context c, ObjectNode r, String action, ObjectNode body, Map<String, String> query) {
        ObjectNode before = r.deepCopy();
        switch (action) {
            case "expandIpCidrRange" -> expand(c, r, body);
            case "setPrivateIpGoogleAccess" -> r.put("privateIpGoogleAccess", JsonNodes.asBoolean(body.path("privateIpGoogleAccess")));
            default -> ComputeResourceHandler.super.action(c, r, action, body, query);
        }
        refreshFingerprint(r, before);
    }

    @Override
    public void delete(ComputeService.Context c, ObjectNode r) {
        ObjectNode network = c.require(JsonNodes.text(r.path("network")));
        if (automatic(network) && automaticSubnet(network, r)) {
            throw GcpException.invalidArgument("Invalid resource usage: 'Cannot delete auto subnetwork from an auto subnet mode network.'.")
                    .withReason("invalidResourceUsage");
        }
        ArrayNode members = network.putArray("subnetworks");
        for (ObjectNode subnet : subnets(c, network)) {
            if (!subnet.path("selfLink").equals(r.path("selfLink"))) { members.add(JsonNodes.text(subnet.path("selfLink"))); }
        }
        if (members.isEmpty()) { network.remove("subnetworks"); }
    }

    /** Creates the subnet an auto mode network has in every region the emulator serves. */
    static void createAuto(ComputeService.Context c, ObjectNode network) {
        String name = JsonNodes.text(network.path("name"));
        ArrayNode members = network.withArray("subnetworks");
        for (String region : c.regions()) {
            Optional<String> range = ComputeAutoSubnets.range(region);
            if (range.isEmpty()) { continue; }
            ComputeService.Context child = c.child("regions/" + region + "/subnetworks/" + name);
            if (c.state.resources.containsKey(child.key())) { throw GcpException.alreadyExists("Resource already exists: " + child.key()); }
            ObjectNode subnet = object().put("name", name);
            child.identify(subnet);
            subnet.put("network", JsonNodes.text(network.path("selfLink"))).put("ipCidrRange", range.get());
            complete(subnet, range.get());
            c.put(child.key(), subnet);
            members.add(JsonNodes.text(subnet.path("selfLink")));
        }
    }

    /** Deletes an auto mode network's automatic subnets. Any other subnet stays, and so blocks the network's deletion. */
    static void deleteAuto(ComputeService.Context c, ObjectNode network) {
        network.remove("subnetworks");
        for (ObjectNode subnet : subnets(c, network)) {
            if (!automaticSubnet(network, subnet)) { continue; }
            String link = JsonNodes.text(subnet.path("selfLink"));
            String key = c.path(link);
            c.noReferences(link, key);
            c.state.resources.remove(key);
            c.dropIamPolicy(key);
        }
    }

    private static void complete(ObjectNode r, String range) {
        r.put("gatewayAddress", ip(cidr(range)[0] + 1)).put("fingerprint", fingerprint()).put("stackType", "IPV4_ONLY");
        r.put("privateIpGoogleAccess", JsonNodes.asBoolean(r.path("privateIpGoogleAccess")));
        r.put("purpose", JsonNodes.text(r.path("purpose"), "PRIVATE"));
        r.put("allowSubnetCidrRoutesOverlap", JsonNodes.asBoolean(r.path("allowSubnetCidrRoutesOverlap")));
        r.put("privateIpv6GoogleAccess", JsonNodes.text(r.path("privateIpv6GoogleAccess"), "DISABLE_GOOGLE_ACCESS"));
    }

    private static void expand(ComputeService.Context c, ObjectNode r, ObjectNode body) {
        if (!body.hasNonNull("ipCidrRange")) {
            throw GcpException.invalidArgument("Required field 'ipCidrRange' not specified").withReason("required");
        }
        String range = primaryRange(JsonNodes.text(body.path("ipCidrRange")), "ipCidrRange", "Invalid IP address range.");
        String current = JsonNodes.text(r.path("ipCidrRange"));
        long[] wide = cidr(range), narrow = cidr(current);
        if (wide[0] > narrow[0] || wide[1] < narrow[1]) {
            throw invalidValue("ipCidrRange", range, "New IP CIDR range (" + range + ") should be larger than current IP CIDR range (" + current + ").");
        }
        ObjectNode network = c.require(JsonNodes.text(r.path("network")));
        if (!automaticSubnet(network, r)) {
            requireOutsideBlock(network, range, "ipCidrRange");
        } else if (automatic(network) && prefix(range) < 16) {
            throw invalidValue("ipCidrRange", range, "Cannot expand IP CIDR range in an auto subnet mode network beyond /16.");
        }
        r.remove("ipCidrRange");
        requireFree(c, r, range);
        r.put("ipCidrRange", range).put("gatewayAddress", ip(wide[0] + 1));
    }

    private static void patchSecondaryRanges(ComputeService.Context c, ObjectNode r, ObjectNode body) {
        if (body.path("secondaryIpRanges").isNull()) { body.remove("secondaryIpRanges"); }
        List<ObjectNode> wanted = secondaryRanges(body);
        List<ObjectNode> current = objectArray(r, "secondaryIpRanges");
        List<ObjectNode> kept = new ArrayList<>(), added = new ArrayList<>();
        for (int i = 0; i < wanted.size(); i++) {
            ObjectNode range = wanted.get(i);
            Optional<ObjectNode> existing = current.stream().filter(o -> o.path("rangeName").equals(range.path("rangeName"))).findFirst();
            if (existing.isEmpty()) {
                requireOutsideBlock(c.require(JsonNodes.text(r.path("network"))), JsonNodes.text(range.path("ipCidrRange")),
                        "resource.secondaryIpRanges[" + i + "].ipCidrRange");
                added.add(range);
            } else if (existing.get().path("ipCidrRange").equals(range.path("ipCidrRange"))) {
                kept.add(existing.get());
            } else {
                String value = JsonNodes.text(range.path("ipCidrRange"));
                throw invalidValue("resource.secondaryIpRanges[" + i + "].ipCidrRange", value, "Existing secondary range cannot be modified: " + value + ".");
            }
        }
        List<ObjectNode> removed = current.stream().filter(o -> !kept.contains(o)).toList();
        if (!added.isEmpty() && !removed.isEmpty()) {
            throw invalidValue("resource.secondaryIpRanges", "", "Cannot add and remove secondary IP ranges in the same request. Added ranges: "
                    + ranges(added) + ". Removed ranges: " + ranges(removed) + ".");
        }
        ComputeNatGateways.requireUnlisted(c, r, removed.stream().map(o -> JsonNodes.text(o.path("rangeName"))).toList());
        ArrayNode result = r.putArray("secondaryIpRanges");
        kept.forEach(result::add);
        for (ObjectNode range : added) {
            requireFree(c, r, JsonNodes.text(range.path("ipCidrRange")));
            result.add(range);
        }
        if (result.isEmpty()) { r.remove("secondaryIpRanges"); }
    }

    /** Turning the switch off fails the operation while a static route of the network or of a peer lies in one of the ranges. */
    private static void patchRoutesOverlap(ComputeService.Context c, ObjectNode r, ObjectNode body) {
        boolean allowed = sharesRoutes(body);
        if (!allowed) {
            ObjectNode network = c.require(JsonNodes.text(r.path("network")));
            List<String> ranges = new ArrayList<>(ranges(objectArray(r, "secondaryIpRanges")));
            ranges.add(JsonNodes.text(r.path("ipCidrRange")));
            for (String range : ranges) {
                if (ComputeRouteResources.inside(c, r.path("network"), range).isPresent()
                        || ComputeNetworkPeerings.peeringWithRouteInside(c, network, range).isPresent()) {
                    throw new ComputeOperationFailure("INVALID_USAGE", "Subnetwork secondary ranges: " + range + " conflict with user created route.");
                }
            }
        }
        r.put("allowSubnetCidrRoutesOverlap", allowed);
    }

    private static List<String> ranges(List<ObjectNode> secondary) {
        return secondary.stream().map(o -> JsonNodes.text(o.path("ipCidrRange"))).toList();
    }

    private static List<ObjectNode> secondaryRanges(ObjectNode body) {
        List<ObjectNode> ranges = objectArray(body, "secondaryIpRanges");
        Set<String> names = new HashSet<>();
        for (int i = 0; i < ranges.size(); i++) {
            String field = "resource.secondaryIpRanges[" + i + "].";
            String name = required(ranges.get(i), "rangeName");
            ComputeService.name(name);
            if (!names.add(name)) { throw invalidValue(field + "rangeName", name, "Range names must be distinct."); }
            boundary(required(ranges.get(i), "ipCidrRange"), field + "ipCidrRange", "Must be a CIDR address range.");
        }
        return ranges;
    }

    /**
     * Merges a flow log change. {@code enableFlowLogs} is the older switch for {@code logConfig.enable}, so both
     * always agree. Compute Engine drops an enum value it does not know, which leaves that field at its default.
     */
    private static void flowLogs(ObjectNode r, ObjectNode input) {
        if (!input.hasNonNull("logConfig") && !input.hasNonNull("enableFlowLogs")) { return; }
        ObjectNode log = r.has("logConfig") ? requireObject(r.get("logConfig"), "logConfig") : r.putObject("logConfig");
        if (input.hasNonNull("logConfig")) {
            for (Map.Entry<String, JsonNode> e : requireObject(input.get("logConfig"), "logConfig").properties()) {
                if (e.getValue().isNull()) { log.remove(e.getKey()); } else { log.set(e.getKey(), e.getValue()); }
            }
        }
        if (input.hasNonNull("enableFlowLogs") && !input.path("logConfig").has("enable")) {
            log.put("enable", JsonNodes.asBoolean(input.path("enableFlowLogs")));
        }
        log.put("enable", JsonNodes.asBoolean(log.path("enable")));
        if (!INTERVALS.contains(JsonNodes.text(log.path("aggregationInterval")))) { log.put("aggregationInterval", "INTERVAL_5_SEC"); }
        if (!LOG_METADATA.contains(JsonNodes.text(log.path("metadata")))) { log.put("metadata", "EXCLUDE_ALL_METADATA"); }
        if (!log.has("flowSampling")) { log.put("flowSampling", 0.5); }
        double sampling = JsonNodes.asDouble(log.path("flowSampling"), -1);
        if (sampling < 0 || sampling > 1) {
            throw invalidValue("resource.logConfig.flowSampling", JsonNodes.text(log.path("flowSampling")),
                    sampling > 1 ? "Must be less than or equal to 1.0" : "Must be greater than or equal to 0.0");
        }
        r.set("enableFlowLogs", log.get("enable"));
    }

    /** An auto mode network keeps a block for its automatic subnets, which no other range of it may touch. */
    private static void requireOutsideBlock(ObjectNode network, String range, String field) {
        if (automatic(network) && overlap(range, ComputeAutoSubnets.BLOCK)) {
            throw invalidValue(field, range,
                    "Extended subnetworks in auto subnet mode networks cannot overlap with " + ComputeAutoSubnets.BLOCK + ".");
        }
    }

    /**
     * Fails the operation when a range overlaps a subnet or reserved range of the subnet's network, or a peer's subnet, or
     * holds the whole destination of a static route of the network or of a peer.
     */
    private static void requireFree(ComputeService.Context c, ObjectNode subnet, String range) {
        ObjectNode network = c.require(JsonNodes.text(subnet.path("network")));
        boolean sharesRoutes = sharesRoutes(subnet);
        for (ObjectNode reserved : ComputePeeringRanges.reserved(c, network)) {
            String taken = ComputePeeringRanges.range(reserved);
            if (overlap(range, taken)) {
                throw new ComputeOperationFailure("INVALID_USAGE", "Invalid IPCidrRange: " + range + " conflicts with reserved IP range '" + taken + "'.");
            }
        }
        for (ComputeNetworkPeerings.PeerRange peer : ComputeNetworkPeerings.activeRanges(c, network)) {
            if (overlap(range, peer.range())) {
                throw overlapsPeer(range, peer.peering());
            }
        }
        if (!sharesRoutes) {
            ComputeNetworkPeerings.peeringWithRouteInside(c, network, range).ifPresent(peering -> {
                throw overlapsPeer(range, peering);
            });
        }
        for (ObjectNode other : subnets(c, network)) {
            List<String> used = new ArrayList<>(ranges(objectArray(other, "secondaryIpRanges")));
            if (other.has("ipCidrRange")) { used.add(JsonNodes.text(other.path("ipCidrRange"))); }
            for (String taken : used) {
                if (overlap(range, taken)) {
                    String region = JsonNodes.text(other.path("region"));
                    throw new ComputeOperationFailure("INVALID_USAGE", "Invalid IPCidrRange: " + range + " conflicts with existing subnetwork '"
                            + JsonNodes.text(other.path("name")) + "' in region '" + region.substring(region.lastIndexOf('/') + 1) + "'.");
                }
            }
        }
        if (!sharesRoutes) {
            ComputeRouteResources.requireNoneInside(c, subnet.path("network"), range);
        }
    }

    private static ComputeOperationFailure overlapsPeer(String range, String peering) {
        return new ComputeOperationFailure("UNSUPPORTED_OPERATION", "New subnetwork IP range (" + range
                + ") overlaps with an active peer network (" + peering + ").");
    }

    /** Whether the subnet's ranges may hold the destinations of static routes. */
    static boolean sharesRoutes(ObjectNode subnet) {
        return JsonNodes.asBoolean(subnet.path("allowSubnetCidrRoutesOverlap"));
    }

    static List<ObjectNode> subnets(ComputeService.Context c, ObjectNode network) {
        return c.state.resources.values().stream().filter(s -> JsonNodes.text(s.path("kind")).equals("compute#subnetwork")
                && s.path("network").equals(network.path("selfLink"))).toList();
    }

    private static boolean automatic(ObjectNode network) { return JsonNodes.asBoolean(network.path("autoCreateSubnetworks")); }

    /** The automatic subnets carry the network's name and come from a block no other subnet of the network may use. */
    private static boolean automaticSubnet(ObjectNode network, ObjectNode subnet) {
        return subnet.path("name").equals(network.path("name")) && overlap(JsonNodes.text(subnet.path("ipCidrRange")), ComputeAutoSubnets.BLOCK);
    }

    /** Compute Engine's fingerprint follows the content, so a change that changes nothing keeps it. */
    private static void refreshFingerprint(ObjectNode r, ObjectNode before) {
        if (!r.equals(before)) { r.put("fingerprint", fingerprint()); }
    }

    private static String primaryRange(String range, String field, String malformed) {
        boundary(range, field, malformed);
        if (prefix(range) < 8 || prefix(range) > 29) {
            throw invalidValue(field, range, field.equals("ipCidrRange") ? malformed : "Invalid netmask: must be in the range [8, 29]");
        }
        return range;
    }

    private static void boundary(String range, String field, String malformed) {
        try {
            cidr(range);
        } catch (GcpException e) {
            throw invalidValue(field, range, malformed);
        }
    }

    private static int prefix(String range) { return Integer.parseInt(range.substring(range.indexOf('/') + 1)); }

    static boolean overlap(String a, String b) {
        long[] first = cidr(a), second = cidr(b);
        return first[0] <= second[1] && second[0] <= first[1];
    }
}
