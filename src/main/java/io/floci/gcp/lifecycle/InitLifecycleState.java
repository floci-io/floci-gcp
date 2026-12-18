package io.floci.gcp.lifecycle;

import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Alternative;

import java.util.Objects;

/** Adds GCP startup-seeding readiness to the shared hook state, with one CDI bean for both types. */
@Alternative
@Priority(1)
@ApplicationScoped
public class InitLifecycleState extends io.floci.core.lifecycle.InitLifecycleState {

    public enum StartupSeedingState {
        PENDING,
        COMPLETED,
        FAILED
    }

    private volatile StartupSeedingState startupSeedingState = StartupSeedingState.PENDING;

    public void markStartupSeedingCompleted() {
        startupSeedingState = StartupSeedingState.COMPLETED;
    }

    public void markStartupSeedingFailed() {
        startupSeedingState = StartupSeedingState.FAILED;
    }

    public StartupSeedingState getStartupSeedingState() {
        return startupSeedingState;
    }

    public boolean isStartupSeedingCompleted() {
        return startupSeedingState == StartupSeedingState.COMPLETED;
    }

    public boolean isStartupSeedingFailed() {
        return startupSeedingState == StartupSeedingState.FAILED;
    }

    void setStartupSeedingState(StartupSeedingState state) {
        startupSeedingState = Objects.requireNonNull(state, "state");
    }
}
