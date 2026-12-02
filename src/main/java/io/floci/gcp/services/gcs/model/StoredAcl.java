package io.floci.gcp.services.gcs.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;
import java.util.Map;

@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public class StoredAcl {

    private String kind;
    private String id;
    private String selfLink;
    private String bucket;
    private String object;
    private String generation;
    private String entity;
    private String entityId;
    private String role;
    private String email;
    private Map<String, String> projectTeam;
    private String etag;
    private List<StoredAcl> entries;

    public StoredAcl() {}

    public String getKind() { return kind; }
    public void setKind(String kind) { this.kind = kind; }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }

    public String getSelfLink() { return selfLink; }
    public void setSelfLink(String selfLink) { this.selfLink = selfLink; }

    public String getBucket() { return bucket; }
    public void setBucket(String bucket) { this.bucket = bucket; }

    public String getObject() { return object; }
    public void setObject(String object) { this.object = object; }

    public String getGeneration() { return generation; }
    public void setGeneration(String generation) { this.generation = generation; }

    public String getEntity() { return entity; }
    public void setEntity(String entity) { this.entity = entity; }

    public String getEntityId() { return entityId; }
    public void setEntityId(String entityId) { this.entityId = entityId; }

    public String getRole() { return role; }
    public void setRole(String role) { this.role = role; }

    public String getEmail() { return email; }
    public void setEmail(String email) { this.email = email; }

    public Map<String, String> getProjectTeam() { return projectTeam; }
    public void setProjectTeam(Map<String, String> projectTeam) { this.projectTeam = projectTeam; }

    public String getEtag() { return etag; }
    public void setEtag(String etag) { this.etag = etag; }

    /** A generation's whole object ACL, stored as one record; null on a single access control. */
    public List<StoredAcl> getEntries() { return entries; }
    public void setEntries(List<StoredAcl> entries) { this.entries = entries; }
}
