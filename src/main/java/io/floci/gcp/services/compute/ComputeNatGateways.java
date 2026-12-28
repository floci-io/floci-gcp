package io.floci.gcp.services.compute;

import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static io.floci.gcp.services.compute.ComputeFieldErrors.choice;
import static io.floci.gcp.services.compute.ComputeFieldErrors.choices;
import static io.floci.gcp.services.compute.ComputeFieldErrors.dropEmpty;
import static io.floci.gcp.services.compute.ComputeFieldErrors.invalid;
import static io.floci.gcp.services.compute.ComputeFieldErrors.missing;
import static io.floci.gcp.services.compute.ComputeFieldErrors.name;
import static io.floci.gcp.services.compute.ComputeFieldErrors.notFound;
import static io.floci.gcp.services.compute.ComputeFieldErrors.number;
import static io.floci.gcp.services.compute.ComputeFieldErrors.relative;
import static io.floci.gcp.services.compute.ComputeFieldErrors.render;
import static io.floci.gcp.services.compute.ComputeFieldErrors.strings;

/** The Cloud NAT gateways of a router: public NAT for IPv4. No traffic is translated. */
final class ComputeNatGateways {
    private static final String SOURCE = "sourceSubnetworkIpRangesToNat";
    private static final String ALL_RANGES = "ALL_IP_RANGES";
    private static final String PRIMARY = "PRIMARY_IP_RANGE";
    private static final String SECONDARY = "LIST_OF_SECONDARY_IP_RANGES";
    private static final int MAX_PORTS_PER_VM = 57344;
    private static final List<String> TIMEOUTS = List.of("udpIdleTimeoutSec", "icmpIdleTimeoutSec",
            "tcpEstablishedIdleTimeoutSec", "tcpTransitoryIdleTimeoutSec", "tcpTimeWaitTimeoutSec");

    private ComputeNatGateways() {}

    /** Checks a router's gateways, fills in their defaults and marks the reserved addresses they use. */
    static void settle(ComputeService.Context c, ObjectNode router, List<ObjectNode> before) {
        releaseAddresses(c, router);
        List<ObjectNode> others = otherGateways(c, router);
        Set<String> names = new HashSet<>();
        Set<String> addresses = new HashSet<>();
        int index = 0;
        for (ObjectNode nat : ComputeService.objectArray(router, "nats")) {
            String path = "resource.nats[" + index++ + "]";
            List.of("natIps", "drainNatIps", "endpointTypes").forEach(field -> strings(nat, field));
            dropEmpty(nat);
            String name = JsonNodes.text(nat.path("name"), "");
            if (name.isEmpty()) {
                throw missing(path + ".name");
            }
            name(path + ".name", name);
            if (!names.add(name)) {
                throw invalid(path + ".name", name, "Duplicate Nat name: " + name + ".");
            }
            ObjectNode previous = before.stream().filter(n -> JsonNodes.text(n.path("name")).equals(name)).findFirst().orElse(null);
            type(nat, previous, path);
            choice(nat, "natIpAllocateOption", Set.of("AUTO_ONLY", "MANUAL_ONLY"));
            if (!nat.has("natIpAllocateOption")) {
                throw missing(path + ".natIpAllocateOption");
            }
            choice(nat, SOURCE, Set.of("ALL_SUBNETWORKS_ALL_IP_RANGES", "ALL_SUBNETWORKS_ALL_PRIMARY_IP_RANGES", "LIST_OF_SUBNETWORKS"));
            if (!nat.has(SOURCE)) {
                throw invalid(path, render(nat), "You must provide at least one of the subnetworksIpRangeToNat or subnetworksIpRangeToNat64");
            }
            nat.put("type", "PUBLIC");
            subnetworks(c, router, nat, path);
            conflicts(nat, others, path);
            others.add(nat);
            portsAndTimeouts(nat, path);
            logging(nat);
            choices(nat, "endpointTypes", Set.of("ENDPOINT_TYPE_VM", "ENDPOINT_TYPE_SWG", "ENDPOINT_TYPE_MANAGED_PROXY_LB"));
            if (!nat.has("endpointTypes")) {
                nat.putArray("endpointTypes").add("ENDPOINT_TYPE_VM");
            }
            addresses(c, router, nat, previous, path, addresses);
        }
    }

    private static void type(ObjectNode nat, ObjectNode previous, String path) {
        choice(nat, "type", Set.of("PUBLIC", "PRIVATE"));
        if (JsonNodes.text(nat.path("type"), "PUBLIC").equals("PRIVATE")) {
            if (previous != null) {
                throw invalid(path + ".type", "PRIVATE", "Changing type of NAT is forbidden.");
            }
            throw GcpException.unimplemented("Private NAT is not implemented");
        }
        if (nat.has("sourceSubnetworkIpRangesToNat64") || nat.has("nat64Subnetworks")) {
            throw GcpException.unimplemented("NAT64 is not implemented");
        }
    }

    private static void subnetworks(ComputeService.Context c, ObjectNode router, ObjectNode nat, String path) {
        boolean listed = JsonNodes.text(nat.path(SOURCE)).equals("LIST_OF_SUBNETWORKS");
        List<ObjectNode> subnets = ComputeService.objectArray(nat, "subnetworks");
        if (listed && subnets.isEmpty()) {
            throw invalid(path + ".subnetworks", "", "Must provide some subnetworks if Nat is configured with option LIST_OF_SUBNETWORKS.");
        }
        if (!listed && !subnets.isEmpty()) {
            throw invalid(path + ".subnetworks", "", "No subnetworks should be provided if Nat is not configured with option LIST_OF_SUBNETWORKS.");
        }
        int index = 0;
        for (ObjectNode entry : subnets) {
            String field = path + ".subnetworks[" + index++ + "]";
            List.of("sourceIpRangesToNat", "secondaryIpRangeNames").forEach(list -> strings(entry, list));
            dropEmpty(entry);
            if (!entry.has("name")) {
                throw missing(field + ".name");
            }
            String key = c.path(JsonNodes.text(entry.path("name")));
            if (!key.matches("regions/[^/]+/subnetworks/[^/]+")) {
                throw invalid(field + ".name", JsonNodes.text(entry.path("name")), "The URL is malformed.");
            }
            ObjectNode subnet = c.state.resources.get(key);
            if (subnet == null) {
                throw notFound(c, key);
            }
            if (!key.startsWith(c.scope() + "/")) {
                throw invalid(field, render(entry), "Can not configure Subnetwork for Nat service that does not belong to the same region.");
            }
            if (!subnet.path("network").equals(router.path("network"))) {
                throw invalid(field, render(entry), "Specified subnetwork does not belong to the network of the Router.");
            }
            entry.set("name", subnet.path("selfLink"));
            choices(entry, "sourceIpRangesToNat", Set.of(ALL_RANGES, PRIMARY, SECONDARY));
            if (!entry.has("sourceIpRangesToNat")) {
                entry.putArray("sourceIpRangesToNat").add(ALL_RANGES);
            }
            if (texts(entry, "sourceIpRangesToNat").contains(SECONDARY)) {
                secondaryRanges(entry, subnet, field);
            }
        }
    }

    private static void secondaryRanges(ObjectNode entry, ObjectNode subnet, String field) {
        List<String> names = texts(entry, "secondaryIpRangeNames");
        if (names.isEmpty()) {
            throw invalid(field + ".secondaryIpRangeNames", "",
                    "Secondary IP ranges must be provided if the subnetwork is configured with LIST_OF_SECONDARY_IP_RANGES.");
        }
        Set<String> known = new HashSet<>();
        subnet.path("secondaryIpRanges").forEach(range -> known.add(JsonNodes.text(range.path("rangeName"))));
        for (String name : names) {
            if (!known.contains(name)) {
                throw new ComputeOperationFailure("INVALID_USAGE", "Secondary range " + name + " not found.");
            }
        }
    }

    /** A subnet range may use one gateway only, across every router of the network in the region. */
    private static void conflicts(ObjectNode nat, List<ObjectNode> others, String path) {
        String option = JsonNodes.text(nat.path(SOURCE));
        for (ObjectNode other : others) {
            String existing = JsonNodes.text(other.path(SOURCE));
            if (!existing.equals("LIST_OF_SUBNETWORKS")) {
                throw invalid(path + "." + SOURCE, option, "Can not create new Nats since a Nat with option " + existing + " exists.");
            }
        }
        if (!others.isEmpty() && !option.equals("LIST_OF_SUBNETWORKS")) {
            throw invalid(path + "." + SOURCE, option, "Can not create the Nat with option " + option + " since it conflicts with  existing Nats.");
        }
        List<ObjectNode> configured = new ArrayList<>();
        others.forEach(other -> configured.addAll(ComputeService.objectArray(other, "subnetworks")));
        int index = 0;
        for (ObjectNode entry : ComputeService.objectArray(nat, "subnetworks")) {
            String field = path + ".subnetworks[" + index++ + "]";
            for (ObjectNode other : configured) {
                if (other.path("name").equals(entry.path("name"))) {
                    overlap(entry, other, field);
                }
            }
            configured.add(entry);
        }
    }

    /** Fails the operation when a gateway lists one of the secondary ranges a subnet is about to lose. */
    static void requireUnlisted(ComputeService.Context c, ObjectNode subnet, List<String> ranges) {
        for (ObjectNode router : c.state.resources.values()) {
            if (!JsonNodes.text(router.path("kind")).equals("compute#router")) {
                continue;
            }
            for (ObjectNode nat : ComputeService.objectArray(router, "nats")) {
                for (ObjectNode entry : ComputeService.objectArray(nat, "subnetworks")) {
                    if (entry.path("name").equals(subnet.path("selfLink"))
                            && texts(entry, "secondaryIpRangeNames").stream().anyMatch(ranges::contains)) {
                        throw new ComputeOperationFailure("RESOURCE_IN_USE_BY_ANOTHER_RESOURCE", "The subnetwork resource '"
                                + relative(c, c.path(JsonNodes.text(subnet.path("selfLink")))) + "' is already being used by '"
                                + relative(c, c.path(JsonNodes.text(router.path("selfLink")))).replace("/routers/", "/nats/") + "-Nat'");
                    }
                }
            }
        }
    }

    private static void overlap(ObjectNode entry, ObjectNode other, String field) {
        List<String> options = texts(entry, "sourceIpRangesToNat");
        List<String> taken = texts(other, "sourceIpRangesToNat");
        if (taken.contains(ALL_RANGES) || options.contains(ALL_RANGES)) {
            throw invalid(field + ".sourceIpRangesToNat", "", "The subnetwork is already configured with "
                    + (taken.contains(ALL_RANGES) ? ALL_RANGES : taken.getFirst())
                    + " for Nat which conflicts with the specified IpRangeToNatOption options in this Nat.");
        }
        if (options.contains(PRIMARY) && taken.contains(PRIMARY)) {
            throw invalid(field + ".sourceIpRangesToNat[" + options.indexOf(PRIMARY) + "]", PRIMARY,
                    "Can not specify PRIMARY_IP_RANGE for the Subnetwork since it is already configured for Nat with the option PRIMARY_IP_RANGE.");
        }
        List<String> names = texts(entry, "secondaryIpRangeNames");
        for (String name : texts(other, "secondaryIpRangeNames")) {
            if (names.contains(name)) {
                throw invalid(field + ".secondaryIpRangeNames[" + names.indexOf(name) + "]", name,
                        "A secondary IP range can only be configured once for Nat. The secondary IP range of the subnetwork is "
                                + "already configured for Nat and thus can not be specified here.");
            }
        }
    }

    private static void portsAndTimeouts(ObjectNode nat, String path) {
        number(nat, "minPortsPerVm", path + ".minPortsPerVm", 2, Integer.MAX_VALUE);
        number(nat, "maxPortsPerVm", path + ".maxPortsPerVm", 2, Integer.MAX_VALUE);
        long min = JsonNodes.asLong(nat.path("minPortsPerVm"));
        if (min > MAX_PORTS_PER_VM) {
            throw new ComputeOperationFailure("INVALID_USAGE", "Min ports per VM cannot be more than 56K: " + min + " ports requested.");
        }
        if (!nat.has("enableEndpointIndependentMapping")) {
            nat.put("enableEndpointIndependentMapping", false);
        }
        if (JsonNodes.asBoolean(nat.path("enableDynamicPortAllocation"))) {
            if (JsonNodes.asBoolean(nat.path("enableEndpointIndependentMapping"))) {
                throw invalid(path + ".enableDynamicPortAllocation", "true",
                        "Dynamic Port Allocation cannot be enabled when using endpoint independent mapping.");
            }
            long max = JsonNodes.asLong(nat.path("maxPortsPerVm"));
            if (nat.has("maxPortsPerVm") && (Long.bitCount(max) != 1 || max <= (min == 0 ? 32 : min))) {
                throw invalid(path + ".maxPortsPerVm", Long.toString(max), "When Dynamic Port Allocation is enabled, if maxPortsPerVm is set, "
                        + "maxPortsPerVm must be power of two greater than minPortsPerVm if minPortsPerVm is set, or a power of two "
                        + "greater than 32 if minPortsPerVm is not set");
            }
        }
        for (String field : TIMEOUTS) {
            number(nat, field, path + "." + field, 1, Integer.MAX_VALUE);
        }
        nat.put("effectiveTcpTimeWaitTimeoutSec", nat.has("tcpTimeWaitTimeoutSec") ? JsonNodes.asLong(nat.path("tcpTimeWaitTimeoutSec")) : 30);
    }

    private static void logging(ObjectNode nat) {
        if (!nat.has("logConfig")) {
            return;
        }
        ObjectNode log = ComputeService.requireObject(nat.get("logConfig"), "logConfig");
        choice(log, "filter", Set.of("ALL", "ERRORS_ONLY", "TRANSLATIONS_ONLY"));
        if (!log.has("filter")) {
            log.put("filter", "ALL");
        }
    }

    private static void addresses(ComputeService.Context c, ObjectNode router, ObjectNode nat, ObjectNode previous,
                                  String path, Set<String> taken) {
        if (JsonNodes.text(nat.path("natIpAllocateOption")).equals("AUTO_ONLY")) {
            if (nat.has("natIps")) {
                throw invalid(path + ".natIps", "", "No Nat IPs should be provided if Nat is configured with option AUTO_ONLY.");
            }
            choice(nat, "autoNetworkTier", Set.of("PREMIUM", "STANDARD"));
            if (!nat.has("autoNetworkTier")) {
                nat.put("autoNetworkTier", "PREMIUM");
            }
        } else if (!nat.has("natIps")) {
            throw invalid(path + ".natIps", "", "Must provide some Nat IPs if Nat is configured with option MANUAL_ONLY.");
        }
        claim(c, router, nat, "natIps", path, taken);
        Set<Long> numbers = new HashSet<>();
        int index = 0;
        for (ObjectNode rule : ComputeService.objectArray(nat, "rules")) {
            String field = path + ".rules[" + index++ + "]";
            dropEmpty(rule);
            if (!rule.has("ruleNumber")) {
                throw missing(field + ".ruleNumber");
            }
            number(rule, "ruleNumber", field + ".ruleNumber", 0, 65000);
            if (!numbers.add(JsonNodes.asLong(rule.path("ruleNumber")))) {
                throw invalid(field + ".ruleNumber", JsonNodes.text(rule.path("ruleNumber")), "Rule numbers must be unique within a Nat.");
            }
            if (!rule.has("match")) {
                throw missing(field + ".match");
            }
            ObjectNode action = ComputeService.objectField(rule, "action");
            List.of("sourceNatActiveIps", "sourceNatDrainIps").forEach(list -> strings(action, list));
            dropEmpty(action);
            if (action.has("sourceNatActiveRanges") || action.has("sourceNatDrainRanges")) {
                throw GcpException.unimplemented("Private NAT is not implemented");
            }
            claim(c, router, action, "sourceNatActiveIps", field + ".action", taken);
        }
        Set<String> used = new HashSet<>();
        if (previous != null) {
            used.addAll(texts(previous, "natIps"));
            used.addAll(texts(previous, "drainNatIps"));
            for (JsonNode rule : previous.path("rules")) {
                used.addAll(texts(rule.path("action"), "sourceNatActiveIps"));
                used.addAll(texts(rule.path("action"), "sourceNatDrainIps"));
            }
        }
        drain(c, router, nat, "drainNatIps", path, taken, used);
        index = 0;
        for (ObjectNode rule : ComputeService.objectArray(nat, "rules")) {
            drain(c, router, (ObjectNode) rule.get("action"), "sourceNatDrainIps", path + ".rules[" + index++ + "].action", taken, used);
        }
    }

    private static void claim(ComputeService.Context c, ObjectNode router, ObjectNode parent, String field, String path, Set<String> taken) {
        List<String> references = texts(parent, field);
        List<String> links = new ArrayList<>();
        for (int i = 0; i < references.size(); i++) {
            String at = path + "." + field + "[" + i + "]";
            ObjectNode address = address(c, references.get(i), at);
            String link = JsonNodes.text(address.path("selfLink"));
            if (!taken.add(link) || !address.path("users").isEmpty()) {
                throw invalid(at, relative(c, c.path(link)), "Specified Nat IP is already used for Nats.");
            }
            links.add(link);
        }
        store(c, router, parent, field, links);
    }

    /** An address being drained stays in use, but must have served this gateway and no longer do so. */
    private static void drain(ComputeService.Context c, ObjectNode router, ObjectNode parent, String field, String path,
                              Set<String> taken, Set<String> used) {
        List<String> references = texts(parent, field);
        List<String> links = new ArrayList<>();
        for (int i = 0; i < references.size(); i++) {
            String link = JsonNodes.text(address(c, references.get(i), path + "." + field + "[" + i + "]").path("selfLink"));
            String name = relative(c, c.path(link));
            if (!used.contains(link)) {
                throw invalid(path + "." + field, "", "Draining IP " + name + " should be used as NAT IP of this NAT previously.");
            }
            if (!taken.add(link)) {
                throw invalid(path + "." + field, "", "Draining IP " + name + " is already used.");
            }
            links.add(link);
        }
        store(c, router, parent, field, links);
    }

    private static void store(ComputeService.Context c, ObjectNode router, ObjectNode parent, String field, List<String> links) {
        if (links.isEmpty()) {
            return;
        }
        ArrayNode stored = parent.putArray(field);
        for (String link : links) {
            stored.add(link);
            ComputeNetworkResources.claim(c.state.resources.get(c.path(link)), JsonNodes.text(router.path("selfLink")));
        }
    }

    private static ObjectNode address(ComputeService.Context c, String reference, String field) {
        String key = c.path(reference);
        if (!key.matches("(global|regions/[^/]+)/addresses/[^/]+")) {
            throw invalid(field, reference, "The URL is malformed.");
        }
        ObjectNode address = c.state.resources.get(key);
        if (address == null) {
            throw notFound(c, key);
        }
        if (!key.startsWith(c.scope() + "/")) {
            throw invalid(field, relative(c, key), "Can not use Nat IPs that do not belong to the same region.");
        }
        if (!JsonNodes.text(address.path("addressType")).equals("EXTERNAL")) {
            throw invalid(field, relative(c, key), "Nat IPs must be external addresses.");
        }
        return address;
    }

    static void releaseAddresses(ComputeService.Context c, ObjectNode router) {
        String owner = JsonNodes.text(router.path("selfLink"));
        for (ObjectNode resource : c.state.resources.values()) {
            if (JsonNodes.text(resource.path("kind")).equals("compute#address")
                    && texts(resource, "users").contains(owner)) {
                ComputeNetworkResources.release(resource, owner);
            }
        }
    }

    private static List<ObjectNode> otherGateways(ComputeService.Context c, ObjectNode router) {
        List<ObjectNode> gateways = new ArrayList<>();
        for (ObjectNode other : c.state.resources.values()) {
            if (JsonNodes.text(other.path("kind")).equals("compute#router") && other.path("network").equals(router.path("network"))
                    && other.path("region").equals(router.path("region")) && !other.path("selfLink").equals(router.path("selfLink"))) {
                gateways.addAll(ComputeService.objectArray(other, "nats"));
            }
        }
        return gateways;
    }

    static void status(ComputeService.Context c, ObjectNode router, ObjectNode result) {
        for (ObjectNode nat : ComputeService.objectArray(router, "nats")) {
            ObjectNode status = result.withArray("natStatus").addObject();
            status.set("name", nat.path("name"));
            if (nat.has("natIps")) {
                status.set("userAllocatedNatIpResources", nat.path("natIps"));
                addressValues(c, nat, "natIps").forEach(status.putArray("userAllocatedNatIps")::add);
            }
            if (nat.has("drainNatIps")) {
                addressValues(c, nat, "drainNatIps").forEach(status.putArray("drainUserAllocatedNatIps")::add);
            }
            status.put("minExtraNatIpsNeeded", 0).put("numVmEndpointsWithNatMappings", 0);
            for (JsonNode rule : nat.path("rules")) {
                ObjectNode ruleStatus = status.withArray("ruleStatus").addObject();
                ruleStatus.set("ruleNumber", rule.path("ruleNumber"));
                addressValues(c, rule.path("action"), "sourceNatActiveIps").forEach(ruleStatus.withArray("activeNatIps")::add);
                ruleStatus.put("minExtraIpsNeeded", 0).put("numVmEndpointsWithNatMappings", 0);
            }
        }
    }

    static ObjectNode ipInfo(ComputeService.Context c, ObjectNode router, String name) {
        ObjectNode response = c.object();
        ArrayNode result = response.putArray("result");
        for (ObjectNode nat : ComputeService.objectArray(router, "nats")) {
            if (name != null && !name.equals(JsonNodes.text(nat.path("name")))) {
                continue;
            }
            ObjectNode info = result.addObject();
            info.set("natName", nat.path("name"));
            List<String> addresses = new ArrayList<>(addressValues(c, nat, "natIps"));
            nat.path("rules").forEach(rule -> addresses.addAll(addressValues(c, rule.path("action"), "sourceNatActiveIps")));
            for (String address : addresses) {
                info.withArray("natIpInfoMappings").addObject().put("natIp", address).put("usage", "UNUSED").put("mode", "MANUAL");
            }
        }
        if (result.isEmpty()) {
            throw GcpException.invalidArgument("Nat name not found.").withReason("badRequest");
        }
        return response;
    }

    static ObjectNode mappingInfo(ComputeService.Context c, ObjectNode router) {
        if (!router.has("nats")) {
            throw GcpException.invalidArgument("No Nat mapping information is available in the given router.").withReason("badRequest");
        }
        return c.object().put("kind", "compute#vmEndpointNatMappingsList").put("nextPageToken", "");
    }

    private static List<String> addressValues(ComputeService.Context c, JsonNode parent, String field) {
        return texts(parent, field).stream()
                .map(link -> JsonNodes.text(c.state.resources.get(c.path(link)).path("address"))).toList();
    }

    private static List<String> texts(JsonNode parent, String field) {
        List<String> values = new ArrayList<>();
        parent.path(field).forEach(value -> values.add(JsonNodes.text(value)));
        return values;
    }
}
