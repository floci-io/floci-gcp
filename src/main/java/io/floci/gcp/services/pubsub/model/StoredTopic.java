package io.floci.gcp.services.pubsub.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public class StoredTopic {

    private String name;
    // Tells this topic from a later one with the same name. Null on a topic stored by an older release.
    private String creationId;
    private Map<String, String> labels;
    private String messageRetentionDuration;
    private Map<String, Object> messageStoragePolicy;
    private StoredSchemaSettings schemaSettings;
    private String kmsKeyName;

    public StoredTopic() {}

    public StoredTopic(String name) {
        this.name = name;
    }

    /**
     * Returns a copy for an update to change and store. A stored topic never changes, so reading it needs no lock.
     * The copy shares its maps and schema settings with this topic, so an update replaces them and never edits them.
     */
    public StoredTopic copy() {
        StoredTopic copy = new StoredTopic(name);
        copy.creationId = creationId;
        copy.labels = labels;
        copy.messageRetentionDuration = messageRetentionDuration;
        copy.messageStoragePolicy = messageStoragePolicy;
        copy.schemaSettings = schemaSettings;
        copy.kmsKeyName = kmsKeyName;
        return copy;
    }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getCreationId() { return creationId; }
    public void setCreationId(String creationId) { this.creationId = creationId; }

    public Map<String, String> getLabels() { return labels; }
    public void setLabels(Map<String, String> labels) { this.labels = labels; }

    public String getMessageRetentionDuration() { return messageRetentionDuration; }
    public void setMessageRetentionDuration(String messageRetentionDuration) {
        this.messageRetentionDuration = messageRetentionDuration;
    }

    public Map<String, Object> getMessageStoragePolicy() { return messageStoragePolicy; }
    public void setMessageStoragePolicy(Map<String, Object> messageStoragePolicy) {
        this.messageStoragePolicy = messageStoragePolicy;
    }

    public StoredSchemaSettings getSchemaSettings() { return schemaSettings; }
    public void setSchemaSettings(StoredSchemaSettings schemaSettings) { this.schemaSettings = schemaSettings; }

    public String getKmsKeyName() { return kmsKeyName; }
    public void setKmsKeyName(String kmsKeyName) { this.kmsKeyName = kmsKeyName; }
}
