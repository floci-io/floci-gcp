package io.floci.gcp.services.compute;

import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.JsonNodes;
import io.floci.gcp.core.common.ProjectNumbers;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.floci.gcp.services.compute.ComputeFieldErrors.choice;
import static io.floci.gcp.services.compute.ComputeFieldErrors.dropEmpty;
import static io.floci.gcp.services.compute.ComputeFieldErrors.invalid;
import static io.floci.gcp.services.compute.ComputeFieldErrors.linked;
import static io.floci.gcp.services.compute.ComputeFieldErrors.missing;
import static io.floci.gcp.services.compute.ComputeFieldErrors.number;
import static io.floci.gcp.services.compute.ComputeFieldErrors.strings;

/** Global target HTTPS proxies. They hold configuration only: nothing terminates TLS. */
@ApplicationScoped
public class ComputeHttpsProxyResources implements ComputeResourceHandler {
    private static final Set<String> QUIC = Set.of("NONE", "ENABLE", "DISABLE");
    private static final Set<String> EARLY_DATA = Set.of("DISABLED", "PERMISSIVE", "STRICT", "UNRESTRICTED");
    private static final List<String> SETTINGS = List.of("description", "urlMap", "sslCertificates", "sslPolicy",
            "certificateMap", "quicOverride", "tlsEarlyData", "httpKeepAliveTimeoutSec", "proxyBind", "serverTlsPolicy",
            "authorizationPolicy");
    private static final String MALFORMED = "The URL is malformed.";

    @Override
    public boolean handles(String collection) {
        return collection.equals("targetHttpsProxies");
    }

    @Override
    public void create(ComputeService.Context c, ObjectNode r) {
        c.scope("global");
        settle(c, r, "TargetHttpsProxy creation");
        r.put("fingerprint", ComputeService.fingerprint());
    }

    @Override
    public void update(ComputeService.Context c, ObjectNode r, ObjectNode body, String verb) {
        if (verb.equals("PUT")) {
            throw GcpException.unimplemented("Unsupported Compute method");
        }
        if (!body.hasNonNull("fingerprint")) {
            throw missing("resource.fingerprint");
        }
        if (!body.path("fingerprint").equals(r.path("fingerprint"))) {
            throw GcpException.conditionNotMet(
                    "Fingerprint in the update or patch request is invalid. The resource may have been updated.");
        }
        ObjectNode before = r.deepCopy();
        for (String field : SETTINGS) {
            if (body.has(field)) {
                r.set(field, body.get(field));
            }
        }
        settle(c, r, "TargetHttpsProxy patch");
        refresh(r, before);
    }

    @Override
    public void action(ComputeService.Context c, ObjectNode r, String action, ObjectNode body,
                       Map<String, String> query) {
        ObjectNode before = r.deepCopy();
        switch (action) {
            case "setUrlMap" -> {
                replace(r, body, "urlMap");
                urlMap(c, r, "urlMap.urlMap", "A Url Map must be specified for setting UrlMap in TargetHttpsProxy.");
            }
            case "setSslCertificates" -> {
                replace(r, body, "sslCertificates");
                certificates(c, r, "sslCertificates", "resource", "setting SSL certificates in TargetHttpsProxy");
            }
            case "setSslPolicy" -> {
                r.remove("sslPolicy");
                if (body.hasNonNull("sslPolicy")) {
                    r.set("sslPolicy", body.get("sslPolicy"));
                    sslPolicy(c, r, "sslPolicy.sslPolicy");
                }
            }
            case "setQuicOverride" -> {
                choice(body, "quicOverride", QUIC);
                if (!body.has("quicOverride")) {
                    throw missing("quicOverride");
                }
                r.set("quicOverride", body.get("quicOverride"));
            }
            case "setCertificateMap" -> {
                if (body.hasNonNull("certificateMap")) {
                    throw noCertificateMap(c, JsonNodes.text(body.path("certificateMap")));
                }
            }
            default -> ComputeResourceHandler.super.action(c, r, action, body, query);
        }
        refresh(r, before);
    }

    @Override
    public String updateOperationType(ComputeService.Context c, ObjectNode body, String verb) {
        return "compute.targetHttpsProxies.patch";
    }

    @Override
    public String actionOperationType(ComputeService.Context c, String action) {
        return switch (action) {
            case "setUrlMap" -> "SetUrlMap";
            case "setSslCertificates" -> "compute.targetHttpsProxies.patch";
            default -> "compute.targetHttpsProxies." + action;
        };
    }

    private static void replace(ObjectNode r, ObjectNode body, String field) {
        r.remove(field);
        if (body.hasNonNull(field)) {
            r.set(field, body.get(field));
        }
    }

    /** Compute Engine keeps the fingerprint of a proxy that a request leaves as it was. */
    private static void refresh(ObjectNode r, ObjectNode before) {
        if (!r.equals(before)) {
            r.put("fingerprint", ComputeService.fingerprint());
        }
    }

    private static void settle(ComputeService.Context c, ObjectNode r, String purpose) {
        dropEmpty(r);
        choice(r, "quicOverride", QUIC);
        choice(r, "tlsEarlyData", EARLY_DATA);
        if (!r.has("tlsEarlyData")) {
            r.put("tlsEarlyData", "DISABLED");
        }
        number(r, "httpKeepAliveTimeoutSec", "resource.httpKeepAliveTimeoutSec", 5, 1200);
        for (String field : List.of("serverTlsPolicy", "authorizationPolicy")) {
            if (!JsonNodes.text(r.path(field)).isEmpty()) {
                throw GcpException.unimplemented("Target HTTPS proxy field " + field + " is not implemented");
            }
        }
        if (r.has("proxyBind")) {
            throw invalid("resource.proxyBind", JsonNodes.text(r.path("proxyBind")),
                    "ProxyBind is only available when the load balancing scheme is INTERNAL_SELF_MANAGED.");
        }
        urlMap(c, r, "resource.urlMap", "A UrlMap must be specified for " + purpose + ".");
        if (r.has("sslPolicy")) {
            sslPolicy(c, r, "resource.sslPolicy");
        }
        if (r.has("sslCertificates") || !r.has("certificateMap")) {
            certificates(c, r, "resource.sslCertificates", "resource.sslCertificates", purpose);
        }
        if (r.has("certificateMap")) {
            throw noCertificateMap(c, JsonNodes.text(r.path("certificateMap")));
        }
    }

    private static void urlMap(ComputeService.Context c, ObjectNode r, String field, String absent) {
        if (!r.hasNonNull("urlMap")) {
            throw invalid("resource.urlMap", "", absent);
        }
        r.put("urlMap", linked(c, JsonNodes.text(r.path("urlMap")), field, "urlMaps", MALFORMED));
    }

    private static void sslPolicy(ComputeService.Context c, ObjectNode r, String field) {
        String value = JsonNodes.text(r.path("sslPolicy"));
        r.put("sslPolicy", linked(c, value, field, "sslPolicies",
                value.isEmpty() ? "The URL must have at least 1 character(s)" : MALFORMED));
    }

    private static void certificates(ComputeService.Context c, ObjectNode r, String field, String listField,
                                     String purpose) {
        strings(r, "sslCertificates");
        JsonNode given = r.path("sslCertificates");
        if (given.isEmpty()) {
            throw GcpException.conditionNotMet(
                    "Certificate Map or at least 1 SSL certificate must be specified for " + purpose + ".");
        }
        Set<String> links = new LinkedHashSet<>();
        for (int i = 0; i < given.size(); i++) {
            String value = JsonNodes.text(given.get(i));
            if (value.contains("certificatemanager.googleapis.com/")) {
                throw GcpException.unimplemented("Certificate Manager certificates are not implemented");
            }
            links.add(linked(c, value, field + "[" + i + "]", "sslCertificates",
                    "Must be a valid SslCertificate URL or a valid Certificate Manager certificate URL within the same "
                            + "scope and project."));
        }
        if (links.size() < given.size()) {
            throw invalid(listField, "", "No duplicate SSL certificates can be specified for " + purpose + ".");
        }
        ArrayNode stored = r.putArray("sslCertificates");
        links.forEach(stored::add);
    }

    /** Certificate Manager is not implemented, so the operation fails as it does for a map that does not exist. */
    private static ComputeOperationFailure noCertificateMap(ComputeService.Context c, String map) {
        String name = map.replace("projects/" + c.project() + "/", "projects/" + ProjectNumbers.of(c.project()) + "/");
        return new ComputeOperationFailure("EXTERNAL_RESOURCE_NOT_FOUND",
                "The resource '" + name + "' of type 'CertificateMap' was not found.");
    }
}
