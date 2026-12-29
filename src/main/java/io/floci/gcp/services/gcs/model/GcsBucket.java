package io.floci.gcp.services.gcs.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.floci.gcp.core.common.ProjectNumbers;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(value = "locationType", allowGetters = true)
public class GcsBucket {

    private String kind = "storage#bucket";
    private String id;
    private String selfLink;
    private String name;
    private String projectNumber;
    private String generation;
    private String metageneration = "1";
    private String location;
    private Map<String, Object> customPlacementConfig;
    private String storageClass;
    private String timeCreated;
    private String updated;
    private String etag;
    private String projectId;
    private Map<String, String> labels;
    private Map<String, Object> versioning;
    private Map<String, Object> lifecycle;
    private List<Map<String, Object>> cors;
    private Map<String, Object> retentionPolicy;
    // Presence of a policy with a non-zero retentionDurationSeconds turns on soft delete:
    // a deleted object is retained and can be restored until it is hard-deleted.
    private Map<String, Object> softDeletePolicy;
    private Map<String, Object> iamConfiguration;
    private Boolean defaultEventBasedHold;
    // Set only on a soft-deleted bucket.
    private String softDeleteTime;
    private String hardDeleteTime;

    public String getKind() { return kind; }
    public void setKind(String kind) { this.kind = kind; }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }

    public String getSelfLink() { return selfLink; }
    public void setSelfLink(String selfLink) { this.selfLink = selfLink; }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getProjectNumber() {
        return projectId != null ? ProjectNumbers.of(projectId) : projectNumber;
    }
    public void setProjectNumber(String projectNumber) { this.projectNumber = projectNumber; }

    public String getGeneration() { return generation; }
    public void setGeneration(String generation) { this.generation = generation; }

    public String getMetageneration() { return metageneration; }
    public void setMetageneration(String metageneration) { this.metageneration = metageneration; }

    public String getLocation() { return location; }
    public void setLocation(String location) { this.location = location; }

    public String getLocationType() {
        return GcsLocationTypes.of(location, getDataLocations());
    }

    public Map<String, Object> getCustomPlacementConfig() { return customPlacementConfig; }
    public void setCustomPlacementConfig(Map<String, Object> customPlacementConfig) {
        this.customPlacementConfig = customPlacementConfig;
    }

    @JsonIgnore
    public List<String> getDataLocations() {
        if (customPlacementConfig == null || !(customPlacementConfig.get("dataLocations") instanceof List<?> values)) {
            return List.of();
        }
        return values.stream().map(String::valueOf).toList();
    }

    public String getStorageClass() { return storageClass; }
    public void setStorageClass(String storageClass) { this.storageClass = storageClass; }

    public String getTimeCreated() { return timeCreated; }
    public void setTimeCreated(String timeCreated) { this.timeCreated = timeCreated; }

    public String getUpdated() { return updated; }
    public void setUpdated(String updated) { this.updated = updated; }

    public String getEtag() { return etag; }
    public void setEtag(String etag) { this.etag = etag; }

    public String getProjectId() { return projectId; }
    public void setProjectId(String projectId) { this.projectId = projectId; }

    public Map<String, String> getLabels() { return labels; }
    public void setLabels(Map<String, String> labels) { this.labels = labels; }

    public Map<String, Object> getVersioning() { return versioning; }
    public void setVersioning(Map<String, Object> versioning) { this.versioning = versioning; }

    public Map<String, Object> getLifecycle() { return lifecycle; }
    public void setLifecycle(Map<String, Object> lifecycle) { this.lifecycle = lifecycle; }

    public List<Map<String, Object>> getCors() { return cors; }
    public void setCors(List<Map<String, Object>> cors) { this.cors = cors; }

    public Map<String, Object> getRetentionPolicy() { return retentionPolicy; }
    public void setRetentionPolicy(Map<String, Object> retentionPolicy) { this.retentionPolicy = retentionPolicy; }

    public Map<String, Object> getSoftDeletePolicy() { return softDeletePolicy; }
    public void setSoftDeletePolicy(Map<String, Object> softDeletePolicy) { this.softDeletePolicy = softDeletePolicy; }

    public Map<String, Object> getIamConfiguration() {
        if (iamConfiguration == null) {
            return null;
        }
        Map<String, Object> response = new LinkedHashMap<>(iamConfiguration);
        if (iamConfiguration.containsKey("uniformBucketLevelAccess")) {
            response.put("bucketPolicyOnly", iamConfiguration.get("uniformBucketLevelAccess"));
        }
        return response;
    }

    @JsonIgnore
    public Map<String, Object> getCanonicalIamConfiguration() {
        return iamConfiguration;
    }

    /** Whether {@code iamConfiguration.uniformBucketLevelAccess.enabled} is true on this bucket. */
    @JsonIgnore
    public boolean isUniformBucketLevelAccessEnabled() {
        return uniformBucketLevelAccessEnabled(iamConfiguration);
    }

    /** Whether an {@code iamConfiguration} resource, stored or requested, enables uniform bucket-level access. */
    public static boolean uniformBucketLevelAccessEnabled(Object iamConfiguration) {
        if (!(iamConfiguration instanceof Map<?, ?> iamConfigurationMap)) {
            return false;
        }
        Object uniformBucketLevelAccess = iamConfigurationMap.get("uniformBucketLevelAccess");
        if (!(uniformBucketLevelAccess instanceof Map<?, ?> uniformBucketLevelAccessMap)) {
            return false;
        }
        return Boolean.TRUE.equals(uniformBucketLevelAccessMap.get("enabled"));
    }

    public void setIamConfiguration(Map<String, Object> iamConfiguration) {
        if (iamConfiguration == null) {
            this.iamConfiguration = null;
            return;
        }
        Map<String, Object> canonical = new LinkedHashMap<>(iamConfiguration);
        boolean hasBucketPolicyOnly = canonical.containsKey("bucketPolicyOnly");
        Object bucketPolicyOnly = canonical.remove("bucketPolicyOnly");
        if (!canonical.containsKey("uniformBucketLevelAccess") && hasBucketPolicyOnly) {
            canonical.put("uniformBucketLevelAccess", bucketPolicyOnly);
        }
        this.iamConfiguration = canonical;
    }

    public String getSoftDeleteTime() { return softDeleteTime; }
    public void setSoftDeleteTime(String softDeleteTime) { this.softDeleteTime = softDeleteTime; }

    public String getHardDeleteTime() { return hardDeleteTime; }
    public void setHardDeleteTime(String hardDeleteTime) { this.hardDeleteTime = hardDeleteTime; }

    public Boolean getDefaultEventBasedHold() { return defaultEventBasedHold; }
    public void setDefaultEventBasedHold(Boolean defaultEventBasedHold) { this.defaultEventBasedHold = defaultEventBasedHold; }
}
