package io.floci.gcp.services.compute;

import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.JsonNodes;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * The network side of a private services connection. The peering and the ranges the producer may use live in the
 * Compute project state, so each change of the two is one saved change.
 */
@ApplicationScoped
public class ComputeServiceConnections {
    public static final String PEERING = "servicenetworking-googleapis-com";
    /** The smallest range a producer accepts. */
    private static final int LONGEST_PREFIX = 24;
    private static final Map<String, String> SIZE =
            Map.of("max_length", String.valueOf(LONGEST_PREFIX), "service", "servicenetworking.googleapis.com");

    private final ComputeService compute;

    @Inject
    public ComputeServiceConnections(ComputeService compute) {
        this.compute = compute;
    }

    /** The ranges of the network's connection, or empty when the network or its peering does not exist. */
    public Optional<List<String>> ranges(String project, String network) {
        return compute.inspect(project, c -> network(c, network)
                .filter(found -> ComputeNetworkPeerings.has(found, PEERING))
                .map(found -> allocated(c, found)));
    }

    /** Connects a network. The ranges of an existing connection cannot change here, and naming none keeps them. */
    public void connect(String project, String network, List<String> ranges) {
        compute.change(project, c -> {
            ObjectNode found = network(c, network).orElse(null);
            List<String> existing = found == null ? List.of() : allocated(c, found);
            if (existing.isEmpty()) {
                if (ranges.isEmpty()) {
                    throw refused("UPDATE_PEERING_NEEDS_VALID_RANGE", "Must provide at least one valid allocated range having prefix length at most "
                            + LONGEST_PREFIX + " when connecting to service 'servicenetworking.googleapis.com'.", SIZE);
                }
                requireUsable(c, found, ranges);
                allocate(c, found, ranges);
                return null;
            }
            if (!ranges.isEmpty() && !ranges.equals(existing)) {
                String remedy = ". To update to a new range or reconnect after deleting the VPC peering, please use UpdateConnection with "
                        + "the force flag set (e.g. 'gcloud services vpc-peerings update --ranges=<NEW_RANGE> --force')";
                throw refused("UPDATE_PEERING_MODIFY_RANGE_IN_CREATE", "Cannot modify allocated ranges in CreateConnection. Please use UpdateConnection. "
                        + "Existing allocated IP ranges: " + existing + remedy + ".",
                        Map.of("existing_ranges_name_list", existing.toString(), "remediation_hint", remedy));
            }
            peer(c, found);
            return null;
        });
    }

    /** Replaces the ranges of a connection. Taking one away needs {@code force}. */
    public void update(String project, String network, List<String> ranges, boolean force) {
        compute.change(project, c -> {
            ObjectNode found = network(c, network).orElse(null);
            List<String> existing = found == null ? List.of() : allocated(c, found);
            requireUsable(c, found, ranges);
            if (!force && !ranges.containsAll(existing)) {
                throw refused("UPDATE_PEERING_NEEDS_FORCE_TO_REMOVE_PREVIOUSLY_ALLOCATED_RANGE",
                        "Please set force field to true to remove any previously allocated range.", Map.of());
            }
            allocate(c, found, ranges);
            return null;
        });
    }

    /** Removes a connection and its peering. Returns false when the network never had one. */
    public boolean delete(String project, String network) {
        return compute.change(project, c -> {
            ObjectNode found = network(c, network).orElse(null);
            if (found == null || c.state.serviceRanges.remove(id(found)) == null) {
                return false;
            }
            if (ComputeNetworkPeerings.has(found, PEERING)) {
                ComputeNetworkPeerings.remove(c, found, PEERING);
            }
            return true;
        });
    }

    /** Every range must be reserved in the network, and one must be large enough. */
    private static void requireUsable(ComputeService.Context c, ObjectNode network, List<String> ranges) {
        Map<String, ObjectNode> reserved = network == null ? Map.of() : ComputePeeringRanges.reserved(c, network).stream()
                .collect(Collectors.toMap(range -> JsonNodes.text(range.path("name")), range -> range));
        boolean usable = false;
        for (String name : ranges) {
            ObjectNode range = reserved.get(name);
            if (range == null) {
                throw refused("ALLOCATED_RANGE_NOT_IN_NETWORK",
                        "Allocated IP range '" + name + "' not found in network.", Map.of("range", name));
            }
            usable |= JsonNodes.asInt(range.path("prefixLength")) <= LONGEST_PREFIX;
        }
        if (!usable) {
            throw refused("SERVICE_REQUIRED_MINIMUM_SIZED_RANGE", "Service 'servicenetworking.googleapis.com' requires at least one allocated "
                    + "range to have minimal size; please make sure at least one allocated range will have prefix length at most '"
                    + LONGEST_PREFIX + "'.", SIZE);
        }
    }

    private static void allocate(ComputeService.Context c, ObjectNode network, List<String> ranges) {
        c.state.serviceRanges.put(id(network), new ArrayList<>(ranges));
        peer(c, network);
    }

    private static void peer(ComputeService.Context c, ObjectNode network) {
        if (!ComputeNetworkPeerings.has(network, PEERING)) {
            String tenant = "floci-" + id(network) + "-tp";
            ComputeNetworkPeerings.addProducer(c, network, PEERING,
                    "https://www.googleapis.com/compute/v1/projects/" + tenant + "/global/networks/servicenetworking");
        }
    }

    private static List<String> allocated(ComputeService.Context c, ObjectNode network) {
        return c.state.serviceRanges.getOrDefault(id(network), List.of());
    }

    private static Optional<ObjectNode> network(ComputeService.Context c, String name) {
        return Optional.ofNullable(c.state.resources.get("global/networks/" + name));
    }

    private static String id(ObjectNode network) {
        return JsonNodes.text(network.path("id"));
    }

    private static Refusal refused(String reason, String message, Map<String, String> metadata) {
        return new Refusal("FLOW_SN_PF_" + reason, message, metadata);
    }

    /** A change that is accepted and then fails its operation. */
    public static final class Refusal extends GcpException {
        private Refusal(String reason, String message, Map<String, String> metadata) {
            super(GcpException.failedPrecondition(message).withErrorInfo(reason, "servicenetworking.googleapis.com", metadata));
        }
    }
}
