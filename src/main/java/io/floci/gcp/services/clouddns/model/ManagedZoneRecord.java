package io.floci.gcp.services.clouddns.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A stored managed zone: the {@code ManagedZone} resource as returned on the wire, plus the id the
 * zone's next change gets.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class ManagedZoneRecord {

    private Map<String, Object> zone = new LinkedHashMap<>();
    private long nextChangeId;

    public ManagedZoneRecord() {}

    public ManagedZoneRecord(Map<String, Object> zone, long nextChangeId) {
        this.zone = zone;
        this.nextChangeId = nextChangeId;
    }

    public Map<String, Object> getZone() { return zone; }

    public void setZone(Map<String, Object> zone) { this.zone = zone; }

    public long getNextChangeId() { return nextChangeId; }

    public void setNextChangeId(long nextChangeId) { this.nextChangeId = nextChangeId; }
}
