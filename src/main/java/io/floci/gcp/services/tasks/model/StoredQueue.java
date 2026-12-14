package io.floci.gcp.services.tasks.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

@RegisterForReflection

public class StoredQueue {

    private String name;
    private String state;
    private String createTime;
    private String purgeTime;
    private double maxDispatchesPerSecond;
    private int maxConcurrentDispatches;
    private int maxBurstSize;
    private int maxAttempts;

    // Fields below were added after the first release. Entries written by older versions lack them,
    // so every one is nullable and the service applies GCP's defaults when it reads them.
    // Durations are proto3 JSON strings such as "3600s" or "0.100s".
    private String maxRetryDuration;
    private String minBackoff;
    private String maxBackoff;
    private Integer maxDoublings;
    // Nested messages kept as proto3 JSON, so that presence survives a round trip.
    private String stackdriverLoggingConfigJson;
    private String httpTargetJson;
    private String appEngineRoutingOverrideJson;

    public StoredQueue() {
    }

    public StoredQueue(String name, String createTime) {
        this.name = name;
        this.state = "RUNNING";
        this.createTime = createTime;
        this.maxDispatchesPerSecond = 500.0;
        this.maxConcurrentDispatches = 1000;
        this.maxBurstSize = 500;
        this.maxAttempts = 100;
    }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getState() { return state; }
    public void setState(String state) { this.state = state; }

    public String getCreateTime() { return createTime; }
    public void setCreateTime(String createTime) { this.createTime = createTime; }

    public String getPurgeTime() { return purgeTime; }
    public void setPurgeTime(String purgeTime) { this.purgeTime = purgeTime; }

    public double getMaxDispatchesPerSecond() { return maxDispatchesPerSecond; }
    public void setMaxDispatchesPerSecond(double v) { this.maxDispatchesPerSecond = v; }

    public int getMaxConcurrentDispatches() { return maxConcurrentDispatches; }
    public void setMaxConcurrentDispatches(int v) { this.maxConcurrentDispatches = v; }

    public int getMaxBurstSize() { return maxBurstSize; }
    public void setMaxBurstSize(int v) { this.maxBurstSize = v; }

    public int getMaxAttempts() { return maxAttempts; }
    public void setMaxAttempts(int v) { this.maxAttempts = v; }

    public String getMaxRetryDuration() { return maxRetryDuration; }
    public void setMaxRetryDuration(String v) { this.maxRetryDuration = v; }

    public String getMinBackoff() { return minBackoff; }
    public void setMinBackoff(String v) { this.minBackoff = v; }

    public String getMaxBackoff() { return maxBackoff; }
    public void setMaxBackoff(String v) { this.maxBackoff = v; }

    public Integer getMaxDoublings() { return maxDoublings; }
    public void setMaxDoublings(Integer v) { this.maxDoublings = v; }

    public String getStackdriverLoggingConfigJson() { return stackdriverLoggingConfigJson; }
    public void setStackdriverLoggingConfigJson(String v) { this.stackdriverLoggingConfigJson = v; }

    public String getHttpTargetJson() { return httpTargetJson; }
    public void setHttpTargetJson(String v) { this.httpTargetJson = v; }

    public String getAppEngineRoutingOverrideJson() { return appEngineRoutingOverrideJson; }
    public void setAppEngineRoutingOverrideJson(String v) { this.appEngineRoutingOverrideJson = v; }
}
