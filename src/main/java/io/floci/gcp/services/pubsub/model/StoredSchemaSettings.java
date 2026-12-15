package io.floci.gcp.services.pubsub.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * The schema a topic validates its messages against. The topic keeps the identity of the schema and the place
 * of each revision it names, so it still knows what it pointed at after the schema or a revision is deleted.
 */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public class StoredSchemaSettings {

    private String schema;
    private String schemaUid;
    private String encoding;
    private String firstRevisionId;
    private Long firstRevisionOrder;
    private String lastRevisionId;
    private Long lastRevisionOrder;

    public StoredSchemaSettings() {}

    public String getSchema() { return schema; }
    public void setSchema(String schema) { this.schema = schema; }

    public String getSchemaUid() { return schemaUid; }
    public void setSchemaUid(String schemaUid) { this.schemaUid = schemaUid; }

    public String getEncoding() { return encoding; }
    public void setEncoding(String encoding) { this.encoding = encoding; }

    public String getFirstRevisionId() { return firstRevisionId; }
    public void setFirstRevisionId(String firstRevisionId) { this.firstRevisionId = firstRevisionId; }

    public Long getFirstRevisionOrder() { return firstRevisionOrder; }
    public void setFirstRevisionOrder(Long firstRevisionOrder) { this.firstRevisionOrder = firstRevisionOrder; }

    public String getLastRevisionId() { return lastRevisionId; }
    public void setLastRevisionId(String lastRevisionId) { this.lastRevisionId = lastRevisionId; }

    public Long getLastRevisionOrder() { return lastRevisionOrder; }
    public void setLastRevisionOrder(Long lastRevisionOrder) { this.lastRevisionOrder = lastRevisionOrder; }
}
