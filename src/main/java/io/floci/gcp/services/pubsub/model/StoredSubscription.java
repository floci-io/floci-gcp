package io.floci.gcp.services.pubsub.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;
import java.util.UUID;

@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public class StoredSubscription {

    private String name;
    private String creationId;
    private String topic;
    // The creationId of the topic this subscription was created on.
    private String topicCreationId;
    private int ackDeadlineSeconds = 10;
    private Map<String, String> labels;
    private String filter;
    // null means no push config, an empty endpoint means an explicit pull configuration.
    private String pushEndpoint;
    private String pushOidcServiceAccountEmail;
    private String pushOidcAudience;
    private String pushEndpointVersion;
    private Map<String, Object> pushWrapper;
    private boolean retainAckedMessages;
    private String messageRetentionDuration;
    private Map<String, Object> bigQueryConfig;
    private Map<String, Object> cloudStorageConfig;
    private Map<String, Object> expirationPolicy;
    private Map<String, Object> retryPolicy;
    private String deadLetterTopic;
    private int maxDeliveryAttempts;
    private boolean enableMessageOrdering;
    private boolean enableExactlyOnceDelivery;
    private boolean detached;

    public StoredSubscription() {
        this.creationId = UUID.randomUUID().toString();
    }

    public StoredSubscription(String name, String topic, int ackDeadlineSeconds) {
        this();
        this.name = name;
        this.topic = topic;
        this.ackDeadlineSeconds = ackDeadlineSeconds;
    }

    /**
     * Returns a copy for an update to change and store. A stored subscription never changes, so reading it needs no
     * lock. The copy shares its maps with this subscription, so an update replaces them and never edits them.
     */
    public StoredSubscription copy() {
        StoredSubscription copy = new StoredSubscription();
        copy.name = name;
        copy.creationId = creationId;
        copy.topic = topic;
        copy.topicCreationId = topicCreationId;
        copy.ackDeadlineSeconds = ackDeadlineSeconds;
        copy.labels = labels;
        copy.filter = filter;
        copy.pushEndpoint = pushEndpoint;
        copy.pushOidcServiceAccountEmail = pushOidcServiceAccountEmail;
        copy.pushOidcAudience = pushOidcAudience;
        copy.pushEndpointVersion = pushEndpointVersion;
        copy.pushWrapper = pushWrapper;
        copy.retainAckedMessages = retainAckedMessages;
        copy.messageRetentionDuration = messageRetentionDuration;
        copy.bigQueryConfig = bigQueryConfig;
        copy.cloudStorageConfig = cloudStorageConfig;
        copy.expirationPolicy = expirationPolicy;
        copy.retryPolicy = retryPolicy;
        copy.deadLetterTopic = deadLetterTopic;
        copy.maxDeliveryAttempts = maxDeliveryAttempts;
        copy.enableMessageOrdering = enableMessageOrdering;
        copy.enableExactlyOnceDelivery = enableExactlyOnceDelivery;
        copy.detached = detached;
        return copy;
    }

    public String getCreationId() { return creationId; }

    public void setCreationId(String creationId) { this.creationId = creationId; }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getTopic() { return topic; }
    public void setTopic(String topic) { this.topic = topic; }

    public String getTopicCreationId() { return topicCreationId; }
    public void setTopicCreationId(String topicCreationId) { this.topicCreationId = topicCreationId; }

    public int getAckDeadlineSeconds() { return ackDeadlineSeconds; }
    public void setAckDeadlineSeconds(int ackDeadlineSeconds) { this.ackDeadlineSeconds = ackDeadlineSeconds; }

    public Map<String, String> getLabels() { return labels; }
    public void setLabels(Map<String, String> labels) { this.labels = labels; }

    public String getFilter() { return filter; }
    public void setFilter(String filter) { this.filter = filter; }

    public String getPushEndpoint() { return pushEndpoint; }
    public boolean hasPushEndpoint() { return pushEndpoint != null && !pushEndpoint.isEmpty(); }
    public void setPushEndpoint(String pushEndpoint) { this.pushEndpoint = pushEndpoint; }

    public String getPushOidcServiceAccountEmail() { return pushOidcServiceAccountEmail; }
    public void setPushOidcServiceAccountEmail(String email) { this.pushOidcServiceAccountEmail = email; }

    public String getPushOidcAudience() { return pushOidcAudience; }
    public void setPushOidcAudience(String audience) { this.pushOidcAudience = audience; }

    public String getPushEndpointVersion() { return pushEndpointVersion; }
    public void setPushEndpointVersion(String version) { this.pushEndpointVersion = version; }

    public Map<String, Object> getPushWrapper() { return pushWrapper; }
    public void setPushWrapper(Map<String, Object> pushWrapper) { this.pushWrapper = pushWrapper; }

    public boolean isRetainAckedMessages() { return retainAckedMessages; }
    public void setRetainAckedMessages(boolean retainAckedMessages) { this.retainAckedMessages = retainAckedMessages; }

    public String getMessageRetentionDuration() { return messageRetentionDuration; }
    public void setMessageRetentionDuration(String d) { this.messageRetentionDuration = d; }

    public Map<String, Object> getBigQueryConfig() { return bigQueryConfig; }
    public void setBigQueryConfig(Map<String, Object> bigQueryConfig) { this.bigQueryConfig = bigQueryConfig; }

    public Map<String, Object> getCloudStorageConfig() { return cloudStorageConfig; }
    public void setCloudStorageConfig(Map<String, Object> cloudStorageConfig) {
        this.cloudStorageConfig = cloudStorageConfig;
    }

    public Map<String, Object> getExpirationPolicy() { return expirationPolicy; }
    public void setExpirationPolicy(Map<String, Object> expirationPolicy) { this.expirationPolicy = expirationPolicy; }

    public Map<String, Object> getRetryPolicy() { return retryPolicy; }
    public void setRetryPolicy(Map<String, Object> retryPolicy) { this.retryPolicy = retryPolicy; }

    public String getDeadLetterTopic() { return deadLetterTopic; }
    public void setDeadLetterTopic(String deadLetterTopic) { this.deadLetterTopic = deadLetterTopic; }

    public int getMaxDeliveryAttempts() { return maxDeliveryAttempts; }
    public void setMaxDeliveryAttempts(int maxDeliveryAttempts) { this.maxDeliveryAttempts = maxDeliveryAttempts; }

    public boolean isEnableMessageOrdering() { return enableMessageOrdering; }
    public void setEnableMessageOrdering(boolean enableMessageOrdering) {
        this.enableMessageOrdering = enableMessageOrdering;
    }

    public boolean isEnableExactlyOnceDelivery() { return enableExactlyOnceDelivery; }
    public void setEnableExactlyOnceDelivery(boolean enableExactlyOnceDelivery) {
        this.enableExactlyOnceDelivery = enableExactlyOnceDelivery;
    }

    public boolean isDetached() { return detached; }
    public void setDetached(boolean detached) { this.detached = detached; }
}
