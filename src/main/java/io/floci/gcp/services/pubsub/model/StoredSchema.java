package io.floci.gcp.services.pubsub.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.List;

@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public class StoredSchema {

    private String name;
    private String type;
    // Oldest first.
    private List<StoredSchemaRevision> revisions = new ArrayList<>();

    public StoredSchema() {}

    public StoredSchema(String name, String type) {
        this.name = name;
        this.type = type;
    }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getType() { return type; }
    public void setType(String type) { this.type = type; }

    public List<StoredSchemaRevision> getRevisions() { return revisions; }
    public void setRevisions(List<StoredSchemaRevision> revisions) { this.revisions = revisions; }
}
