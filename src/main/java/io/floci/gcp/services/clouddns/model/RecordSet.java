package io.floci.gcp.services.clouddns.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * A stored Cloud DNS {@code ResourceRecordSet}. {@code routingPolicy} is kept as sent and never
 * evaluated.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record RecordSet(String name, String type, int ttl, List<String> rrdatas,
                        Map<String, Object> routingPolicy) {

    public static final String KIND = "dns#resourceRecordSet";

    public RecordSet {
        rrdatas = rrdatas == null ? List.of() : List.copyOf(rrdatas);
        routingPolicy = routingPolicy == null ? null
                : Collections.unmodifiableMap(new LinkedHashMap<>(routingPolicy));
    }

    /** DNS names compare case-insensitively, so one name cannot hold two sets of a type. */
    public String canonicalName() {
        return name.toLowerCase(Locale.ROOT);
    }

    /** {@code changes.create} deletes a set only when the request repeats what is stored. */
    public boolean sameDataAs(RecordSet other) {
        return canonicalName().equals(other.canonicalName())
                && type.equals(other.type)
                && ttl == other.ttl
                && new HashSet<>(rrdatas).equals(new HashSet<>(other.rrdatas))
                && Objects.equals(routingPolicy, other.routingPolicy);
    }

    public Map<String, Object> toWire() {
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("name", name);
        wire.put("type", type);
        wire.put("ttl", ttl);
        if (!rrdatas.isEmpty()) {
            wire.put("rrdatas", rrdatas);
        }
        wire.put("signatureRrdatas", List.of());
        if (routingPolicy != null) {
            wire.put("routingPolicy", routingPolicy);
        }
        wire.put("kind", KIND);
        return wire;
    }
}
