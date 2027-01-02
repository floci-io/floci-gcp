package io.floci.gcp.services.compute;

import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.JsonNodes;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import static io.floci.gcp.services.compute.ComputeFieldErrors.choice;
import static io.floci.gcp.services.compute.ComputeFieldErrors.dropEmpty;
import static io.floci.gcp.services.compute.ComputeFieldErrors.invalid;
import static io.floci.gcp.services.compute.ComputeFieldErrors.missing;
import static io.floci.gcp.services.compute.ComputeFieldErrors.render;
import static io.floci.gcp.services.compute.ComputeFieldErrors.strings;

/** SSL policies: the TLS versions and cipher suites a target HTTPS proxy offers. */
@ApplicationScoped
public class ComputeSslPolicyResources implements ComputeResourceHandler {
    private static final List<String> RESTRICTED = List.of(
            "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256", "TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384",
            "TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256", "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256",
            "TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384", "TLS_ECDHE_RSA_WITH_CHACHA20_POLY1305_SHA256");
    private static final List<String> MODERN = List.of(
            "TLS_ECDHE_ECDSA_WITH_AES_128_CBC_SHA", "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256",
            "TLS_ECDHE_ECDSA_WITH_AES_256_CBC_SHA", "TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384",
            "TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256", "TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA",
            "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256", "TLS_ECDHE_RSA_WITH_AES_256_CBC_SHA",
            "TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384", "TLS_ECDHE_RSA_WITH_CHACHA20_POLY1305_SHA256");
    private static final List<String> ALL = List.of(
            "TLS_ECDHE_ECDSA_WITH_AES_128_CBC_SHA", "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256",
            "TLS_ECDHE_ECDSA_WITH_AES_256_CBC_SHA", "TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384",
            "TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256", "TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA",
            "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256", "TLS_ECDHE_RSA_WITH_AES_256_CBC_SHA",
            "TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384", "TLS_ECDHE_RSA_WITH_CHACHA20_POLY1305_SHA256",
            "TLS_RSA_WITH_3DES_EDE_CBC_SHA", "TLS_RSA_WITH_AES_128_CBC_SHA", "TLS_RSA_WITH_AES_128_GCM_SHA256",
            "TLS_RSA_WITH_AES_256_CBC_SHA", "TLS_RSA_WITH_AES_256_GCM_SHA384");
    private static final List<String> FIPS = RESTRICTED.stream().filter(suite -> !suite.contains("CHACHA20")).toList();
    private static final Map<String, List<String>> PROFILES = Map.of("COMPATIBLE", ALL, "MODERN", MODERN,
            "RESTRICTED", RESTRICTED, "FIPS_202205", FIPS, "CUSTOM", List.of());
    private static final Set<String> VERSIONS = Set.of("TLS_1_0", "TLS_1_1", "TLS_1_2", "TLS_1_3");
    private static final Set<String> KEY_EXCHANGES = Set.of("DEFAULT", "DEFERRED", "ENABLED");

    /** {@code sslPolicies.listAvailableFeatures}. */
    static ObjectNode availableFeatures() {
        ObjectNode response = ComputeService.object();
        ALL.forEach(response.putArray("features")::add);
        return response;
    }

    @Override
    public boolean handles(String collection) {
        return collection.equals("sslPolicies");
    }

    @Override
    public void create(ComputeService.Context c, ObjectNode r) {
        c.scope("global");
        clean(r);
        settle(r, r);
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
            throw GcpException.conditionNotMet("Invalid fingerprint.");
        }
        if (body.hasNonNull("name") && !body.path("name").equals(r.path("name"))) {
            throw invalid("resource", render(body),
                    "The following field(s) specified in the request cannot be modified: [name]");
        }
        ObjectNode before = r.deepCopy();
        List<String> named = Stream.of("profile", "minTlsVersion").filter(body::has).toList();
        choice(body, "profile", PROFILES.keySet());
        choice(body, "minTlsVersion", VERSIONS);
        choice(body, "postQuantumKeyExchange", KEY_EXCHANGES);
        for (String field : List.of("description", "customFeatures", "postQuantumKeyExchange")) {
            if (body.has(field)) {
                r.set(field, body.get(field));
            }
        }
        // A profile or version the request names but Compute Engine does not know counts as cleared.
        for (String field : named) {
            r.remove(field);
            if (body.has(field)) {
                r.set(field, body.get(field));
            }
        }
        clean(r);
        settle(r, body);
        if (!r.equals(before)) {
            r.put("fingerprint", ComputeService.fingerprint());
        }
    }

    @Override
    public String updateOperationType(ComputeService.Context c, ObjectNode body, String verb) {
        return "compute.sslPolicies.patch";
    }

    private static void clean(ObjectNode r) {
        r.remove(List.of("enabledFeatures", "warnings"));
        strings(r, "customFeatures");
        dropEmpty(r);
        choice(r, "profile", PROFILES.keySet());
        choice(r, "minTlsVersion", VERSIONS);
        choice(r, "postQuantumKeyExchange", KEY_EXCHANGES);
    }

    /** Checks the whole policy. A message about the version quotes the one in the request, if any. */
    private static void settle(ObjectNode r, ObjectNode request) {
        if (!r.has("profile")) {
            throw invalid("resource.profile", "PROFILE_UNSPECIFIED", "The given SslPolicy profile is unsupported.");
        }
        if (!r.has("minTlsVersion")) {
            throw invalid("resource.minTlsVersion", "TLS_VERSION_UNSPECIFIED",
                    "SslPolicy minimum TLS version needs to be specified.");
        }
        String profile = JsonNodes.text(r.path("profile"));
        String version = JsonNodes.text(r.path("minTlsVersion"));
        boolean tls13 = version.equals("TLS_1_3");
        if (tls13 && !profile.equals("RESTRICTED") || profile.equals("FIPS_202205") && !version.equals("TLS_1_2")) {
            throw invalid("resource.minTlsVersion",
                    JsonNodes.text(request.path("minTlsVersion"), "TLS_VERSION_UNSPECIFIED"),
                    "The minimum TLS version is incompatible with the profile.");
        }
        List<String> enabled = PROFILES.get(profile);
        if (profile.equals("CUSTOM")) {
            enabled = customFeatures(r);
        } else if (r.has("customFeatures")) {
            throw invalid("resource.customFeatures", "",
                    "Custom features cannot be specified when the SslPolicy profile is not 'CUSTOM'");
        }
        // The profile's suites are those of TLS 1.2 and earlier, so a policy for TLS 1.3 alone shows none.
        if (!tls13 && !enabled.isEmpty()) {
            ArrayNode features = r.putArray("enabledFeatures");
            enabled.forEach(features::add);
        }
    }

    /** The suites of a CUSTOM policy, in order. An unknown one only fails the operation. */
    private static List<String> customFeatures(ObjectNode r) {
        TreeSet<String> custom = new TreeSet<>();
        for (JsonNode feature : r.path("customFeatures")) {
            if (!custom.add(JsonNodes.text(feature))) {
                throw invalid("resource.customFeatures", "",
                        "Duplicate custom features specified: " + JsonNodes.text(feature));
            }
        }
        if (custom.isEmpty()) {
            throw invalid("resource.customFeatures", "",
                    "At least one custom feature must be specified when the SslPolicy profile is 'CUSTOM'");
        }
        List<String> unknown = custom.stream().filter(feature -> !ALL.contains(feature)).toList();
        if (!unknown.isEmpty()) {
            throw new ComputeOperationFailure("UNSUPPORTED_OPERATION",
                    "The following invalid custom features were specified: [" + String.join(", ", unknown) + "]");
        }
        custom.forEach(r.putArray("customFeatures")::add);
        return List.copyOf(custom);
    }
}
