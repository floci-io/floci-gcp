package io.floci.gcp.services.compute;

import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.JsonNodes;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static io.floci.gcp.services.compute.ComputeService.*;

@ApplicationScoped
public class ComputeNetworkResources implements ComputeResourceHandler {
    public boolean handles(String kind) { return Set.of("networks", "firewalls", "addresses").contains(kind); }
    public void create(ComputeService.Context c, ObjectNode r) {
        switch (c.collection()) {
            case "networks" -> {
                c.scope("global");
                if (!r.hasNonNull("autoCreateSubnetworks")) {
                    throw GcpException.invalidArgument("Creation of legacy mode networks is deprecated. Please create a subnet mode network "
                            + "instead by removing the IPv4Range field and adding the autoCreateSubnetworks field to your network insert request.")
                            .withReason("badRequest");
                }
                mtu(r, r);
                ObjectNode requested = object();
                for (String field : List.of("routingConfig", "networkFirewallPolicyEnforcementOrder")) {
                    if (r.has(field)) { requested.set(field, r.remove(field)); }
                }
                networkSettings(r, requested);
                r.remove(List.of("subnetworks", "peerings"));
                if (JsonNodes.asBoolean(r.path("autoCreateSubnetworks"))) { ComputeSubnetworkResources.createAuto(c, r); }
                ComputeRouteResources.createDefault(c, r);
            }
            case "firewalls" -> {
                c.scope("global"); c.reference(r, "network", "networks"); firewall(r);
            }
            case "addresses" -> {
                if (!c.scope().equals("global")) { c.scope("regions"); }
                String type = JsonNodes.text(r.path("addressType"), "EXTERNAL");
                if (!Set.of("INTERNAL", "EXTERNAL").contains(type)) { throw GcpException.invalidArgument("Invalid addressType"); }
                if (type.equals("INTERNAL") && c.scope().equals("global")) {
                    ComputePeeringRanges.create(c, r);
                    return;
                }
                if (JsonNodes.text(r.path("purpose")).equals(ComputePeeringRanges.PURPOSE)) {
                    throw ComputeFieldErrors.invalid("resource.purpose", ComputePeeringRanges.PURPOSE,
                            "The type/purpose values are invalid for subnetwork address.");
                }
                r.put("addressType", type).put("ipVersion", "IPV4");
                if (type.equals("INTERNAL")) {
                    c.scope("regions");
                    ObjectNode subnet = c.reference(r, "subnetwork", "subnetworks");
                    if (!JsonNodes.text(subnet.path("region")).equals(c.link(c.scope()))) { throw GcpException.invalidArgument("Address and subnet regions differ"); }
                    r.put("address", allocatePrivate(c, subnet, JsonNodes.text(r.path("address"), "")));
                } else if (!r.has("address")) { r.put("address", allocateExternal(c)); }
                ipv4(required(r, "address"));
                if (used(c, JsonNodes.text(r.path("address")))) { throw GcpException.invalidArgument("Address already reserved or in use"); }
                r.put("status", "RESERVED"); r.putArray("users");
            }
            default -> throw GcpException.unimplemented("Unknown network resource");
        }
    }
    public void update(ComputeService.Context c, ObjectNode r, ObjectNode body, String verb) {
        if (c.collection().equals("networks") && verb.equals("PATCH")) {
            patchNetwork(r, body);
            if (body.has("mtu")) { ComputeNetworkPeerings.refreshPeers(c, r); }
            return;
        }
        if (!c.collection().equals("firewalls")) { ComputeResourceHandler.super.update(c, r, body, verb); return; }
        for (var e : body.properties()) {
            if (Set.of("name", "id", "selfLink", "creationTimestamp").contains(e.getKey())) { continue; }
            r.set(e.getKey(), e.getValue());
        }
        c.reference(r, "network", "networks"); firewall(r);
    }
    @Override
    public String updateOperationType(ComputeService.Context c, ObjectNode body, String verb) {
        if (!c.collection().equals("networks")) { return ComputeResourceHandler.super.updateOperationType(c, body, verb); }
        return body.has("mtu") ? "updateNetwork" : "compute.networks.patch";
    }
    @Override
    public void action(ComputeService.Context c, ObjectNode r, String action, ObjectNode body, Map<String, String> query) {
        switch (c.collection().equals("networks") ? action : "") {
            case "addPeering" -> ComputeNetworkPeerings.add(c, r, body);
            case "updatePeering" -> ComputeNetworkPeerings.update(c, r, body);
            case "removePeering" -> ComputeNetworkPeerings.remove(c, r, JsonNodes.text(body.path("name"), ""));
            case "switchToCustomMode" -> switchToCustomMode(r);
            default -> ComputeResourceHandler.super.action(c, r, action, body, query);
        }
    }
    @Override
    public String actionVerb(String action) { return action.equals("updatePeering") ? "PATCH" : "POST"; }
    @Override
    public ObjectNode read(ComputeService.Context c, ObjectNode r, String action, Map<String, String> query) {
        if (!c.collection().equals("networks") || !action.equals("listPeeringRoutes")) {
            return ComputeResourceHandler.super.read(c, r, action, query);
        }
        return ComputeNetworkPeerings.routes(c, r, query);
    }
    private static void switchToCustomMode(ObjectNode r) {
        if (!JsonNodes.asBoolean(r.path("autoCreateSubnetworks"))) {
            throw GcpException.invalidArgument("Invalid resource usage: 'The network is already in custom subnet mode.'.").withReason("invalidResourceUsage");
        }
        r.put("autoCreateSubnetworks", false);
    }
    /** An auto mode network takes its automatic subnets with it; a custom mode one must be empty. */
    @Override
    public void delete(ComputeService.Context c, ObjectNode r) {
        if (c.collection().equals("networks")) {
            ComputeNetworkPeerings.removeAll(c, r);
            ComputeRouteResources.deleteDefault(c, r);
            c.state.serviceRanges.remove(JsonNodes.text(r.path("id")));
        }
        if (c.collection().equals("addresses")) {
            for (JsonNode user : r.path("users")) {
                if (JsonNodes.text(user).contains("/routers/")) {
                    throw GcpException.invalidArgument("External address used for NAT cannot be deleted.").withReason("badRequest");
                }
            }
        }
        if (c.collection().equals("networks") && JsonNodes.asBoolean(r.path("autoCreateSubnetworks"))) {
            ComputeSubnetworkResources.deleteAuto(c, r);
        }
    }
    /** {@code networks.patch}. A fingerprint is accepted and not checked, as on Compute Engine. */
    private static void patchNetwork(ObjectNode r, ObjectNode body) {
        for (Map.Entry<String, JsonNode> e : body.properties()) {
            if (Set.of("routingConfig", "mtu", "networkFirewallPolicyEnforcementOrder", "fingerprint").contains(e.getKey())
                    || e.getValue().equals(r.path(e.getKey())) || e.getValue().isNull() && !r.has(e.getKey())) { continue; }
            if (Set.of("enableUlaInternalIpv6", "internalIpv6Range").contains(e.getKey())) {
                if (e.getValue().isBoolean() && !JsonNodes.asBoolean(e.getValue())) { continue; }
                throw GcpException.unimplemented("IPv6 networks are not implemented");
            }
            throw invalidValue("resource." + e.getKey(), JsonNodes.text(e.getValue()), "Updating this field is not supported.");
        }
        mtu(r, body);
        networkSettings(r, body);
    }
    /** Merges the routing and firewall order settings of {@code input} into a network, filling in the defaults. */
    private static void networkSettings(ObjectNode r, ObjectNode input) {
        String order = JsonNodes.text(input.path("networkFirewallPolicyEnforcementOrder"),
                JsonNodes.text(r.path("networkFirewallPolicyEnforcementOrder"), "AFTER_CLASSIC_FIREWALL"));
        if (!Set.of("AFTER_CLASSIC_FIREWALL", "BEFORE_CLASSIC_FIREWALL").contains(order)) {
            throw GcpException.invalidArgument("Invalid networkFirewallPolicyEnforcementOrder");
        }
        ObjectNode routing = objectField(r, "routingConfig");
        if (input.hasNonNull("routingConfig")) {
            for (Map.Entry<String, JsonNode> e : requireObject(input.get("routingConfig"), "routingConfig").properties()) {
                if (e.getValue().isNull()) { routing.remove(e.getKey()); } else { routing.set(e.getKey(), e.getValue()); }
            }
        }
        if (!routing.has("routingMode")) { routing.put("routingMode", "REGIONAL"); }
        if (!Set.of("REGIONAL", "GLOBAL").contains(JsonNodes.text(routing.path("routingMode")))) {
            throw GcpException.invalidArgument("Required field 'resource.routingConfig.routingMode' not specified").withReason("required");
        }
        if (!routing.has("bgpBestPathSelectionMode")) { routing.put("bgpBestPathSelectionMode", "LEGACY"); }
        String selection = JsonNodes.text(routing.path("bgpBestPathSelectionMode"));
        String cost = JsonNodes.text(routing.path("bgpInterRegionCost"), "DEFAULT");
        if (!Set.of("LEGACY", "STANDARD").contains(selection)) { throw GcpException.invalidArgument("Invalid bgpBestPathSelectionMode"); }
        if (!Set.of("DEFAULT", "ADD_COST_TO_MED").contains(cost)) { throw GcpException.invalidArgument("Invalid bgpInterRegionCost"); }
        if (selection.equals("STANDARD")) {
            routing.put("effectiveBgpAlwaysCompareMed", JsonNodes.asBoolean(routing.path("bgpAlwaysCompareMed")));
            routing.put("effectiveBgpInterRegionCost", cost);
        } else {
            if (routing.has("bgpAlwaysCompareMed")) { throw legacyBgp("bgp_always_compare_med"); }
            if (!cost.equals("DEFAULT")) { throw legacyBgp("bgp_inter_region_cost"); }
            routing.remove(List.of("effectiveBgpAlwaysCompareMed", "effectiveBgpInterRegionCost"));
        }
        r.put("networkFirewallPolicyEnforcementOrder", order);
    }
    private static GcpException legacyBgp(String field) {
        return GcpException.invalidArgument("Field " + field + " is not supported for LEGACY BGP Best Path Selection algorithm.").withReason("badRequest");
    }
    /** Sets an MTU the caller gave. Compute Engine shows none on a network that uses the default of 1460. */
    private static void mtu(ObjectNode r, ObjectNode input) {
        if (!input.has("mtu")) { return; }
        if (input.path("mtu").isNull()) {
            r.remove("mtu");
            return;
        }
        int mtu = JsonNodes.asInt(input.path("mtu"));
        if (mtu < 1300 || mtu > 8896) {
            throw invalidValue("resource.mtu", JsonNodes.text(input.path("mtu")), "MTU is out of range (1300 to 8896).");
        }
        r.put("mtu", mtu);
    }
    static GcpException invalidValue(String field, String value, String why) {
        return GcpException.invalidArgument("Invalid value for field '" + field + "': '" + value + "'. " + why);
    }
    private static void firewall(ObjectNode r) {
        r.put("priority", integer(JsonNodes.text(r.path("priority"), "1000"), 0, 65535, "priority"));
        String direction = JsonNodes.text(r.path("direction"), "INGRESS");
        if (!Set.of("INGRESS", "EGRESS").contains(direction)) { throw GcpException.invalidArgument("Invalid firewall direction"); }
        r.put("direction", direction);
        boolean allowed = !r.path("allowed").isEmpty(), denied = !r.path("denied").isEmpty();
        if (allowed == denied) { throw GcpException.invalidArgument("Specify exactly one of allowed or denied"); }
        JsonNode rules = allowed ? r.get("allowed") : r.get("denied");
        if (!rules.isArray() || rules.isEmpty()) { throw GcpException.invalidArgument("Empty firewall rules"); }
        for (JsonNode rule : rules) {
            String protocol = JsonNodes.text(rule.path("IPProtocol"));
            if (!Set.of("tcp", "udp", "icmp", "all", "6", "17", "1").contains(protocol)) { throw GcpException.unimplemented("Firewall protocol: " + protocol); }
            for (JsonNode port : rule.path("ports")) {
                if (!Set.of("tcp", "udp", "6", "17").contains(protocol)) { throw GcpException.invalidArgument("Ports require TCP or UDP"); }
                String[] range = JsonNodes.text(port).split("-", -1);
                int start = integer(range[0], 0, 65535, "port");
                if (range.length > 2 || range.length == 2 && integer(range[1], 0, 65535, "port") < start) { throw GcpException.invalidArgument("Invalid port range"); }
            }
        }
        for (String field : List.of("sourceRanges", "destinationRanges")) { r.path(field).forEach(n -> cidr(JsonNodes.text(n))); }
        for (String field : List.of("targetTags", "sourceTags")) { r.path(field).forEach(n -> name(JsonNodes.text(n))); }
    }
    static String allocatePrivate(ComputeService.Context c, ObjectNode subnet, String requested) {
        long[] bounds = cidr(JsonNodes.text(subnet.path("ipCidrRange")));
        if (!requested.isBlank()) {
            long address = ipv4(requested);
            if (address < bounds[0] + 2 || address > bounds[1] - 2 || used(c, requested)) { throw GcpException.invalidArgument("Private address unavailable"); }
            return requested;
        }
        for (long value = bounds[0] + 2; value <= bounds[1] - 2; value++) {
            String address = ip(value); if (!used(c, address)) { return address; }
        }
        throw GcpException.resourceExhausted("Subnet address space exhausted");
    }
    static String allocateExternal(ComputeService.Context c) {
        for (int i = 1; i <= 254; i++) {
            String address = "203.0.113." + i; if (!used(c, address)) { return address; }
        }
        throw GcpException.resourceExhausted("Emulator external IPv4 pool exhausted");
    }
    static void claim(ObjectNode address, String owner) {
        var users = address.withArray("users");
        boolean present = false;
        for (JsonNode user : users) { if (JsonNodes.text(user).equals(owner)) { present = true; } }
        if (!present) { users.add(owner); }
        address.put("status", "IN_USE");
    }
    static void release(ObjectNode address, String owner) {
        var remaining = object().putArray("users");
        for (JsonNode user : address.path("users")) {
            if (!JsonNodes.text(user).equals(owner)) { remaining.add(user); }
        }
        address.set("users", remaining);
        address.put("status", remaining.isEmpty() ? "RESERVED" : "IN_USE");
    }
    static boolean used(ComputeService.Context c, String address) {
        for (ObjectNode r : c.state.resources.values()) {
            if (JsonNodes.text(r.path("address")).equals(address) || JsonNodes.text(r.path("IPAddress")).equals(address)) { return true; }
            for (JsonNode nic : r.path("networkInterfaces")) {
                if (JsonNodes.text(nic.path("networkIP")).equals(address)) { return true; }
                for (JsonNode access : nic.path("accessConfigs")) { if (JsonNodes.text(access.path("natIP")).equals(address)) { return true; } }
            }
        }
        return false;
    }
    static long[] cidr(String value) {
        String[] parts = value.split("/", -1);
        if (parts.length != 2) { throw GcpException.invalidArgument("Invalid IPv4 CIDR"); }
        long ip = ipv4(parts[0]);
        int bits = integer(parts[1], 0, 32, "CIDR prefix");
        long mask = bits == 0 ? 0 : (0xffffffffL << (32 - bits)) & 0xffffffffL;
        if ((ip & mask) != ip) { throw GcpException.invalidArgument("CIDR must start at a network boundary"); }
        return new long[]{ip, ip | (0xffffffffL ^ mask)};
    }
    static long ipv4(String value) {
        String[] octets = value.split("\\.", -1);
        if (octets.length != 4) { throw GcpException.invalidArgument("Invalid IPv4 address"); }
        long result = 0;
        for (String octet : octets) { result = (result << 8) | integer(octet, 0, 255, "IPv4 octet"); }
        return result;
    }
    static String ip(long value) { return ((value >>> 24) & 255) + "." + ((value >>> 16) & 255) + "." + ((value >>> 8) & 255) + "." + (value & 255); }
}
