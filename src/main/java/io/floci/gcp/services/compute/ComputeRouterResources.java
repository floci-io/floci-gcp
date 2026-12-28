package io.floci.gcp.services.compute;

import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.JsonNodes;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.floci.gcp.services.compute.ComputeFieldErrors.choice;
import static io.floci.gcp.services.compute.ComputeFieldErrors.choices;
import static io.floci.gcp.services.compute.ComputeFieldErrors.dropEmpty;
import static io.floci.gcp.services.compute.ComputeFieldErrors.invalid;
import static io.floci.gcp.services.compute.ComputeFieldErrors.isRange;
import static io.floci.gcp.services.compute.ComputeFieldErrors.missing;
import static io.floci.gcp.services.compute.ComputeFieldErrors.notFound;
import static io.floci.gcp.services.compute.ComputeFieldErrors.number;
import static io.floci.gcp.services.compute.ComputeFieldErrors.relative;
import static io.floci.gcp.services.compute.ComputeFieldErrors.render;
import static io.floci.gcp.services.compute.ComputeFieldErrors.strings;

/** Cloud Routers: their BGP settings, and the Cloud NAT gateways {@link ComputeNatGateways} checks. */
@ApplicationScoped
public class ComputeRouterResources implements ComputeResourceHandler {
    private static final List<String> SETTINGS = List.of("bgp", "nats", "interfaces", "bgpPeers", "md5AuthenticationKeys",
            "nccGateway", "encryptedInterconnectRouter");
    private static final Set<String> UNSUPPORTED = Set.of("interfaces", "bgpPeers", "md5AuthenticationKeys", "nccGateway");

    @Override
    public boolean handles(String collection) {
        return collection.equals("routers");
    }

    @Override
    public void create(ComputeService.Context c, ObjectNode r) {
        c.scope("regions");
        r.remove("params");
        dropEmpty(r);
        if (!r.has("network")) {
            throw missing("resource.network");
        }
        String network = networkPath(c, r);
        if (!c.state.resources.containsKey(network)) {
            throw notFound(c, network);
        }
        r.put("network", c.link(network));
        settle(c, r, List.of());
    }

    /**
     * {@code routers.patch} merges {@code bgp} and replaces the lists it names. {@code routers.update} replaces every
     * setting, but keeps a description the request leaves out.
     */
    @Override
    public void update(ComputeService.Context c, ObjectNode r, ObjectNode body, String verb) {
        if (body.hasNonNull("name") && !body.path("name").equals(r.path("name"))) {
            throw invalid("resource", render(body), "The resource name in the request needs to match the existing resource name.");
        }
        boolean replace = verb.equals("PUT");
        if (replace && !body.hasNonNull("network")) {
            throw missing("resource.network");
        }
        if (body.hasNonNull("network")) {
            String network = networkPath(c, body);
            if (!c.link(network).equals(JsonNodes.text(r.path("network")))) {
                throw invalid("resource.network", relative(c, network), "Router network cannot be changed once created.");
            }
        }
        List<ObjectNode> before = ComputeService.objectArray(r.deepCopy(), "nats");
        if (body.has("description")) {
            r.set("description", body.get("description"));
        }
        for (String field : SETTINGS) {
            JsonNode value = body.get(field);
            if (value == null) {
                if (replace) {
                    r.remove(field);
                }
            } else if (field.equals("bgp") && !replace && value.isObject()) {
                ObjectNode bgp = ComputeService.objectField(r, "bgp");
                for (Map.Entry<String, JsonNode> entry : value.properties()) {
                    bgp.set(entry.getKey(), entry.getValue());
                }
            } else {
                r.set(field, value);
            }
        }
        dropEmpty(r);
        settle(c, r, before);
    }

    @Override
    public String updateOperationType(ComputeService.Context c, ObjectNode body, String verb) {
        return verb.equals("PATCH") ? "patch" : "update";
    }

    @Override
    public void delete(ComputeService.Context c, ObjectNode r) {
        ComputeNatGateways.releaseAddresses(c, r);
    }

    @Override
    public ObjectNode read(ComputeService.Context c, ObjectNode r, String action, Map<String, String> query) {
        return switch (action) {
            case "getRouterStatus" -> {
                ObjectNode response = c.object().put("kind", "compute#routerStatusResponse");
                ObjectNode result = response.putObject("result");
                result.set("network", r.path("network"));
                ComputeNatGateways.status(c, r, result);
                yield response;
            }
            case "getNatIpInfo" -> ComputeNatGateways.ipInfo(c, r, query.get("natName"));
            case "getNatMappingInfo" -> ComputeNatGateways.mappingInfo(c, r);
            default -> ComputeResourceHandler.super.read(c, r, action, query);
        };
    }

    private static String networkPath(ComputeService.Context c, ObjectNode body) {
        String network = c.path(JsonNodes.text(body.path("network")));
        if (!network.matches("global/networks/[^/]+")) {
            throw invalid("resource.network", JsonNodes.text(body.path("network")), "The URL is malformed.");
        }
        return network;
    }

    private static void settle(ComputeService.Context c, ObjectNode r, List<ObjectNode> natsBefore) {
        for (String field : UNSUPPORTED) {
            if (r.has(field)) {
                throw GcpException.unimplemented("Router field " + field + " is not implemented");
            }
        }
        if (r.has("bgp")) {
            bgp(ComputeService.requireObject(r.get("bgp"), "bgp"));
        }
        if (!r.has("encryptedInterconnectRouter")) {
            r.put("encryptedInterconnectRouter", false);
        }
        ComputeNatGateways.settle(c, r, natsBefore);
    }

    private static void bgp(ObjectNode bgp) {
        strings(bgp, "advertisedGroups");
        dropEmpty(bgp);
        number(bgp, "asn", "resource.bgp.asn", 0, 4294967295L);
        if (bgp.has("asn")) {
            long asn = JsonNodes.asLong(bgp.path("asn"));
            if (asn != 16550 && (asn < 64512 || asn > 65534) && (asn < 4200000000L || asn > 4294967294L)) {
                throw invalid("resource.bgp.asn", Long.toString(asn), "Local ASN must be either in the RFC6996 private ASN ranges: "
                        + "[64512..65534], [4200000000..4294967294]; or be the value of [16550].");
            }
        }
        number(bgp, "keepaliveInterval", "resource.bgp.keepaliveInterval", 20, 60);
        if (!bgp.has("keepaliveInterval")) {
            bgp.put("keepaliveInterval", 20);
        }
        choices(bgp, "advertisedGroups", Set.of("ALL_SUBNETS"));
        int index = 0;
        for (ObjectNode advertised : ComputeService.objectArray(bgp, "advertisedIpRanges")) {
            String range = JsonNodes.text(advertised.path("range"), "");
            if (!isRange(range)) {
                throw invalid("resource.bgp.advertisedIpRanges[" + index + "].range", range, "Must be a CIDR address range.");
            }
            index++;
        }
        choice(bgp, "advertiseMode", Set.of("DEFAULT", "CUSTOM"));
        if (!bgp.has("advertiseMode")) {
            bgp.put("advertiseMode", "DEFAULT");
        }
        if (JsonNodes.text(bgp.path("advertiseMode")).equals("DEFAULT") && (bgp.has("advertisedGroups") || bgp.has("advertisedIpRanges"))) {
            throw invalid("resource.bgp.advertiseMode", "DEFAULT", "Router cannot have a custom advertisement configuration in default mode.");
        }
    }
}
