package io.floci.gcp.services.pubsub.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public class StoredSchemaRevision {

    private String revisionId;
    private String definition;
    private String createTime;
    // Its place among the revisions of every schema, in the order they were made.
    private Long order;

    public StoredSchemaRevision() {}

    public StoredSchemaRevision(String revisionId, String definition, String createTime) {
        this.revisionId = revisionId;
        this.definition = definition;
        this.createTime = createTime;
    }

    public String getRevisionId() { return revisionId; }
    public void setRevisionId(String revisionId) { this.revisionId = revisionId; }

    public String getDefinition() { return definition; }
    public void setDefinition(String definition) { this.definition = definition; }

    public String getCreateTime() { return createTime; }
    public void setCreateTime(String createTime) { this.createTime = createTime; }

    public Long getOrder() { return order; }
    public void setOrder(Long order) { this.order = order; }
}
