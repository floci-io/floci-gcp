package io.floci.gcp.services.compute;

import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.JsonNodes;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import java.util.*;
import static io.floci.gcp.services.compute.ComputeService.*;

@ApplicationScoped
public class ComputeRoutingResources implements ComputeResourceHandler {
    private static final Set<String> FINGERPRINTED = Set.of("backendServices", "urlMaps", "targetHttpProxies",
            "forwardingRules");
    private static final Set<String> PROTOCOLS = Set.of("AH", "ESP", "ICMP", "L3_DEFAULT", "SCTP", "TCP", "UDP");
    private static final Set<String> REDIRECT_CODES = Set.of("MOVED_PERMANENTLY_DEFAULT", "FOUND", "SEE_OTHER",
            "TEMPORARY_REDIRECT", "PERMANENT_REDIRECT");
    public boolean handles(String kind) {
        return Set.of("networkEndpointGroups", "healthChecks", "backendServices", "urlMaps", "targetHttpProxies", "forwardingRules").contains(kind);
    }
    public void create(ComputeService.Context c, ObjectNode r) {
        validate(c, r, true);
        if (FINGERPRINTED.contains(c.collection())) { r.put("fingerprint", fingerprint()); }
        if (c.collection().equals("networkEndpointGroups")) { r.put("size", 0); c.state.endpoints.put(c.key(), new ArrayList<>()); }
    }
    private void validate(ComputeService.Context c, ObjectNode r, boolean creating) {
        if (c.collection().equals("networkEndpointGroups")) {
            c.scope("zones");
            if (!JsonNodes.text(r.path("networkEndpointType")).equals("GCE_VM_IP_PORT")) { throw GcpException.unimplemented("Only GCE_VM_IP_PORT network endpoints are implemented"); }
            ObjectNode subnet = c.reference(r, "subnetwork", "subnetworks");
            c.reference(r, "network", "networks");
            if (!r.path("network").equals(subnet.path("network"))) { throw GcpException.invalidArgument("NEG network does not own subnet"); }
            String region = c.scope().substring(6, c.scope().lastIndexOf('-'));
            if (!JsonNodes.text(subnet.path("region")).equals(c.link("regions/" + region))) { throw GcpException.invalidArgument("NEG and subnet regions differ"); }
            if (r.has("defaultPort")) { port(r.path("defaultPort")); }
            return;
        }
        c.scope("global");
        switch (c.collection()) {
            case "healthChecks" -> {
                if (!JsonNodes.text(r.path("type")).equals("HTTP")) { throw GcpException.unimplemented("Only HTTP health check configuration is supported"); }
                ObjectNode check = objectField(r, "httpHealthCheck");
                check.put("port", JsonNodes.asInt(check.path("port"), 80)); port(check.path("port"));
                check.put("requestPath", JsonNodes.text(check.path("requestPath"), "/"));
                r.put("checkIntervalSec", integer(JsonNodes.text(r.path("checkIntervalSec"), "5"), 1, 300, "checkIntervalSec"));
                r.put("timeoutSec", integer(JsonNodes.text(r.path("timeoutSec"), "5"), 1, JsonNodes.asInt(r.path("checkIntervalSec")), "timeoutSec"));
            }
            case "backendServices" -> {
                if (!JsonNodes.text(r.path("loadBalancingScheme"), "EXTERNAL_MANAGED").equals("EXTERNAL_MANAGED")
                        || !JsonNodes.text(r.path("protocol"), "HTTP").equals("HTTP")) { throw GcpException.unimplemented("Only global external managed HTTP backends are supported"); }
                r.put("loadBalancingScheme", "EXTERNAL_MANAGED").put("protocol", "HTTP");
                if (!r.path("healthChecks").isArray() || r.path("healthChecks").size() != 1) { throw GcpException.invalidArgument("Exactly one health check is required"); }
                var checks = r.withArray("healthChecks");
                for (int i = 0; i < checks.size(); i++) {
                    ObjectNode wrapper = object().put("check", JsonNodes.text(checks.get(i)));
                    c.reference(wrapper, "check", "healthChecks"); checks.set(i, wrapper.get("check"));
                }
                Set<String> groups = new HashSet<>();
                for (ObjectNode backend : objectArray(r, "backends")) {
                    ObjectNode group = c.reference(backend, "group", "networkEndpointGroups");
                    if (!groups.add(JsonNodes.text(group.path("selfLink")))) { throw GcpException.invalidArgument("Duplicate backend group"); }
                    if (!JsonNodes.text(backend.path("balancingMode"), "RATE").equals("RATE")) { throw GcpException.unimplemented("Only RATE backend balancing is supported"); }
                    backend.put("balancingMode", "RATE");
                    if (JsonNodes.asDouble(backend.path("maxRatePerEndpoint"), 1) <= 0) { throw GcpException.invalidArgument("maxRatePerEndpoint must be positive"); }
                }
                if (!Set.of("NONE", "CLIENT_IP", "GENERATED_COOKIE", "HTTP_COOKIE").contains(JsonNodes.text(r.path("sessionAffinity"), "NONE"))) { throw GcpException.unimplemented("Unsupported sessionAffinity"); }
            }
            case "urlMaps" -> {
                defaults(c, r, "resource.", "url map", ".");
                Set<String> matchers = new HashSet<>();
                int index = 0;
                for (ObjectNode matcher : objectArray(r, "pathMatchers")) {
                    String field = "resource.pathMatchers[" + index++ + "].";
                    name(required(matcher, "name"));
                    if (!matchers.add(JsonNodes.text(matcher.path("name")))) { throw GcpException.invalidArgument("Duplicate path matcher"); }
                    defaults(c, matcher, field, "path matcher", " for path matcher");
                    int number = 0;
                    for (ObjectNode rule : objectArray(matcher, "pathRules")) {
                        String ruleField = field + "pathRules[" + number++ + "].";
                        if (!redirect(rule, "urlRedirect", "service", ruleField + "urlRedirect",
                                "A redirect can only be specified for a path rule if it neither specifies a backend "
                                        + "service nor a route action")) {
                            if (!rule.hasNonNull("service")) {
                                throw ComputeFieldErrors.invalid(ruleField + "service", "",
                                        "No default backend service specified for path rule in path matcher");
                            }
                            c.reference(rule, "service", "backendServices");
                        }
                        if (rule.path("paths").isEmpty()) { throw GcpException.invalidArgument("Path rules require paths"); }
                        for (JsonNode path : rule.path("paths")) {
                            if (!JsonNodes.text(path).startsWith("/") || JsonNodes.text(path).contains("?")) { throw GcpException.invalidArgument("Invalid path rule"); }
                        }
                    }
                    if (!matcher.path("routeRules").isEmpty()) { throw GcpException.unimplemented("Advanced routeRules are not implemented; use pathRules"); }
                }
                for (ObjectNode host : objectArray(r, "hostRules")) {
                    if (!matchers.contains(JsonNodes.text(host.path("pathMatcher")))) { throw GcpException.invalidArgument("Host rule references a missing path matcher"); }
                }
            }
            case "targetHttpProxies" -> proxyUrlMap(c, r, "resource.urlMap", "resource.urlMap",
                    "target http proxy creation.");
            case "forwardingRules" -> {
                ComputeFieldErrors.choice(r, "IPProtocol", PROTOCOLS);
                if (!r.hasNonNull("IPProtocol")) { r.put("IPProtocol", "TCP"); }
                if (!JsonNodes.text(r.path("loadBalancingScheme")).equals("EXTERNAL_MANAGED") || !JsonNodes.text(r.path("IPProtocol")).equals("TCP")) { throw GcpException.unimplemented("Only EXTERNAL_MANAGED TCP forwarding rules are supported"); }
                target(c, r, "resource.target");
                int[] ports = onePort(r);
                r.put("portRange", ports[0] + "-" + ports[1]);
                if (!JsonNodes.text(r.path("networkTier"), "PREMIUM").equals("PREMIUM")) {
                    throw GcpException.invalidArgument("Global external forwarding rules require PREMIUM network tier");
                }
                r.put("networkTier", "PREMIUM");
                ObjectNode reservation = null;
                if (creating) {
                    if (r.has("IPAddress")) {
                        reservation = reservation(c, required(r, "IPAddress"));
                        r.put("IPAddress", JsonNodes.text(reservation.path("address")));
                    } else { r.put("IPAddress", ComputeNetworkResources.allocateExternal(c)); }
                }
                for (var entry : c.state.resources.entrySet()) {
                    ObjectNode other = entry.getValue();
                    if (!entry.getKey().startsWith("global/forwardingRules/")
                            || other.path("selfLink").equals(r.path("selfLink"))
                            || !other.path("IPAddress").equals(r.path("IPAddress"))) { continue; }
                    if (!other.path("loadBalancingScheme").equals(r.path("loadBalancingScheme"))
                            || !JsonNodes.text(other.path("networkTier"), "PREMIUM").equals(JsonNodes.text(r.path("networkTier")))) {
                        throw GcpException.invalidArgument("Shared forwarding address requires matching scheme and tier");
                    }
                    int[] otherPorts = portRange(other);
                    if (other.path("IPProtocol").equals(r.path("IPProtocol")) && ports[0] <= otherPorts[1] && otherPorts[0] <= ports[1]) {
                        throw GcpException.invalidArgument("Forwarding address protocol and ports are already in use");
                    }
                }
                if (reservation != null) { ComputeNetworkResources.claim(reservation, JsonNodes.text(r.path("selfLink"))); }
            }
            default -> throw GcpException.unimplemented("Unknown routing resource");
        }
    }
    public void update(ComputeService.Context c, ObjectNode r, ObjectNode body, String verb) {
        if (c.collection().equals("networkEndpointGroups")) { ComputeResourceHandler.super.update(c, r, body, verb); return; }
        if (c.collection().equals("targetHttpProxies") && !body.hasNonNull("fingerprint")) {
            throw ComputeFieldErrors.missing("resource.fingerprint");
        }
        if (r.has("fingerprint")) { checkFingerprint(r, body, "fingerprint"); }
        if (c.collection().equals("forwardingRules") && body.has("IPAddress")) {
            String requested = required(body, "IPAddress"), current = JsonNodes.text(r.path("IPAddress"));
            String normalized = requested.equals(current) ? current : JsonNodes.text(reservation(c, requested).path("address"));
            if (!normalized.equals(current)) { throw GcpException.invalidArgument("Forwarding rule IPAddress cannot be changed"); }
            body = body.deepCopy();
            body.put("IPAddress", current);
        }
        if (c.collection().equals("urlMaps") && verb.equals("PUT")) {
            r.remove(List.of("defaultService", "defaultUrlRedirect", "defaultRouteAction", "hostRules", "pathMatchers",
                    "tests", "headerAction"));
        }
        for (var e : body.properties()) {
            if (!Set.of("id", "kind", "selfLink", "creationTimestamp", "name").contains(e.getKey())) { r.set(e.getKey(), e.getValue()); }
        }
        if (c.collection().equals("urlMaps")) { ComputeFieldErrors.dropEmpty(r); }
        validate(c, r, false);
        if (r.has("fingerprint")) { r.put("fingerprint", fingerprint()); }
    }
    public void action(ComputeService.Context c, ObjectNode r, String action, ObjectNode body, Map<String,String> query) {
        if (c.collection().equals("targetHttpProxies") && action.equals("setUrlMap")) {
            proxyUrlMap(c, body, "urlMap.urlMap", "resource", "setting urlmap in target http proxy.");
            if (!body.get("urlMap").equals(r.path("urlMap"))) {
                r.set("urlMap", body.get("urlMap"));
                r.put("fingerprint", fingerprint());
            }
            return;
        }
        if (c.collection().equals("forwardingRules") && action.equals("setTarget")) {
            String request = ComputeFieldErrors.render(body);
            target(c, body, "target");
            if (!collection(body).equals(collection(r))) {
                throw ComputeFieldErrors.invalid("resource", request,
                        "New target should be of same type as old target.");
            }
            r.set("target", body.get("target"));
            onePort(r);
            return;
        }
        if (!c.collection().equals("networkEndpointGroups") || !Set.of("attachNetworkEndpoints", "detachNetworkEndpoints").contains(action)) {
            ComputeResourceHandler.super.action(c, r, action, body, query); return;
        }
        List<ObjectNode> endpoints = c.state.endpoints.get(c.key());
        if (!body.path("networkEndpoints").isArray() || body.path("networkEndpoints").isEmpty()) { throw GcpException.invalidArgument("networkEndpoints are required"); }
        for (ObjectNode endpoint : objectArray(body, "networkEndpoints")) {
            if (endpoint.has("instance") && !JsonNodes.text(endpoint.path("instance")).contains("/")) { endpoint.put("instance", c.scope() + "/instances/" + JsonNodes.text(endpoint.path("instance"))); }
            ObjectNode vm = c.reference(endpoint, "instance", "instances");
            if (!JsonNodes.text(vm.path("zone")).equals(c.link(c.scope()))) { throw GcpException.invalidArgument("Endpoint and VM zones differ"); }
            JsonNode nic = vm.path("networkInterfaces").get(0);
            if (!nic.path("network").equals(r.path("network")) || !nic.path("subnetwork").equals(r.path("subnetwork"))) { throw GcpException.invalidArgument("Endpoint is outside NEG network/subnet"); }
            if (!endpoint.has("ipAddress")) { endpoint.put("ipAddress", JsonNodes.text(nic.path("networkIP"))); }
            if (!endpoint.path("ipAddress").equals(nic.path("networkIP"))) { throw GcpException.invalidArgument("Endpoint IP does not belong to instance"); }
            if (!endpoint.has("port") && r.has("defaultPort")) { endpoint.set("port", r.get("defaultPort")); }
            port(endpoint.path("port"));
            if (action.equals("attachNetworkEndpoints")) {
                if (!endpoints.contains(endpoint)) { endpoints.add(endpoint.deepCopy()); }
            } else if (!endpoints.remove(endpoint)) { throw GcpException.notFound("Network endpoint not found"); }
        }
        r.put("size", endpoints.size());
    }
    @Override
    public String updateOperationType(ComputeService.Context c, ObjectNode body, String verb) {
        return switch (c.collection()) {
            case "targetHttpProxies" -> "compute.targetHttpProxies.patch";
            case "urlMaps" -> verb.equals("PATCH") ? "patch" : "update";
            default -> "update";
        };
    }
    @Override
    public String actionOperationType(ComputeService.Context c, String action) {
        return switch (action) {
            case "setTarget" -> "SetTarget";
            case "setUrlMap" -> "SetUrlMap";
            default -> action;
        };
    }
    /** A URL map and each of its path matchers sends what no rule matches to a service or to a redirect. */
    private static void defaults(ComputeService.Context c, ObjectNode r, String field, String owner, String absent) {
        if (redirect(r, "defaultUrlRedirect", "defaultService", field + "defaultUrlRedirect",
                "A default redirect can only be specified for a " + owner + " if it neither specifies a default "
                        + "service nor a default route action")) { return; }
        if (!r.hasNonNull("defaultService")) {
            throw ComputeFieldErrors.invalid(field + "defaultService", "",
                    "No default backend service specified" + absent);
        }
        c.reference(r, "defaultService", "backendServices");
    }
    private static boolean redirect(ObjectNode parent, String name, String service, String field, String conflict) {
        if (!parent.hasNonNull(name)) { return false; }
        ObjectNode redirect = objectField(parent, name);
        String request = ComputeFieldErrors.render(redirect);
        ComputeFieldErrors.choice(redirect, "redirectResponseCode", REDIRECT_CODES);
        if (redirect.isEmpty()) { throw ComputeFieldErrors.invalid(field, "", "No fields set for UrlRedirect"); }
        if (parent.hasNonNull(service)) {
            throw ComputeFieldErrors.invalid(field, request, conflict);
        }
        if (redirect.hasNonNull("pathRedirect") && redirect.hasNonNull("prefixRedirect")) {
            throw ComputeFieldErrors.invalid(field, request, "Only one of pathRedirect or prefixRedirect must be set");
        }
        return true;
    }
    private static void proxyUrlMap(ComputeService.Context c, ObjectNode body, String field, String absentField,
                                    String purpose) {
        if (!body.hasNonNull("urlMap")) {
            throw ComputeFieldErrors.invalid(absentField, "", "A Url Map must be specified for " + purpose);
        }
        body.put("urlMap", ComputeFieldErrors.linked(c, JsonNodes.text(body.path("urlMap")), field, "urlMaps",
                "The URL is malformed."));
    }
    private static void target(ComputeService.Context c, ObjectNode body, String field) {
        String collection = collection(body).equals("targetHttpsProxies") ? "targetHttpsProxies" : "targetHttpProxies";
        body.put("target", ComputeFieldErrors.linked(c, required(body, "target"), field, collection,
                "The URL is malformed."));
    }
    private static String collection(ObjectNode rule) {
        String[] parts = JsonNodes.text(rule.path("target")).split("/");
        return parts.length < 2 ? "" : parts[parts.length - 2];
    }
    public void delete(ComputeService.Context c, ObjectNode r) {
        if (c.collection().equals("networkEndpointGroups")) { c.state.endpoints.remove(c.key()); }
        if (c.collection().equals("forwardingRules")) {
            for (ObjectNode address : c.state.resources.values()) {
                if (JsonNodes.text(address.path("address")).equals(JsonNodes.text(r.path("IPAddress"))) && JsonNodes.text(address.path("kind")).equals("compute#address")) {
                    ComputeNetworkResources.release(address, JsonNodes.text(r.path("selfLink")));
                }
            }
        }
    }
    private static ObjectNode reservation(ComputeService.Context c, String value) {
        String key = value.contains("/") ? c.path(value) : "global/addresses/" + value;
        ObjectNode address = c.state.resources.entrySet().stream()
                .filter(e -> e.getKey().startsWith("global/addresses/") && (JsonNodes.text(e.getValue().path("address")).equals(value)
                        || e.getKey().equals(key)))
                .map(Map.Entry::getValue).findFirst().orElseThrow(() -> GcpException.invalidArgument("A global address reservation is required"));
        if (!JsonNodes.text(address.path("addressType")).equals("EXTERNAL") || !JsonNodes.text(address.path("ipVersion")).equals("IPV4")
                || !JsonNodes.text(address.path("networkTier"), "PREMIUM").equals("PREMIUM")) {
            throw GcpException.invalidArgument("A global external PREMIUM IPv4 address is required");
        }
        return address;
    }
    /** A target proxy takes one port. A rule saved before this was checked keeps its range until it changes. */
    private static int[] onePort(ObjectNode r) {
        if (!r.hasNonNull("portRange")) { throw unfitPorts(r, " with no port specified"); }
        int[] ports = portRange(r);
        if (ports[0] != ports[1]) { throw unfitPorts(r, " and PortRange " + ports[0] + "-" + ports[1]); }
        return ports;
    }
    private static int[] portRange(ObjectNode r) {
        String[] values = required(r, "portRange").split("-", -1);
        int first = integer(values[0], 1, 65535, "portRange");
        if (values.length > 2) { throw GcpException.invalidArgument("Invalid portRange"); }
        int last = values.length == 2 ? integer(values[1], first, 65535, "portRange") : first;
        return new int[]{first, last};
    }
    private static GcpException unfitPorts(ObjectNode rule, String ports) {
        String target = JsonNodes.text(rule.path("target"));
        String type = collection(rule).equals("targetHttpsProxies") ? "TARGET_HTTPS_PROXY" : "TARGET_HTTP_PROXY";
        return ComputeFieldErrors.invalid("resource.target", target.substring(target.indexOf("projects/")),
                "Invalid target type " + type + " for forwarding rule with IPProtocol TCP" + ports);
    }
    private static void port(JsonNode value) { integer(JsonNodes.text(value), 1, 65535, "port"); }
}
