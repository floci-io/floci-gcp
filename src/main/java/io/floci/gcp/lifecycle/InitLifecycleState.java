package io.floci.gcp.lifecycle;

import io.floci.gcp.lifecycle.inithook.InitializationHook;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@ApplicationScoped
public class InitLifecycleState {

    public record ScriptRecord(String script, String state, int returnCode) {}

    public enum StartupSeedingState {
        PENDING,
        COMPLETED,
        FAILED
    }

    private volatile boolean bootCompleted = false;
    private volatile boolean startCompleted = false;
    private volatile boolean readyCompleted = false;
    private volatile boolean shutdownStarted = false;
    private volatile StartupSeedingState startupSeedingState = StartupSeedingState.PENDING;

    private final Map<InitializationHook, List<ScriptRecord>> scriptsByPhase = new EnumMap<>(InitializationHook.class);

    public void markBootCompleted() { bootCompleted = true; }
    public void markStartCompleted() { startCompleted = true; }
    public void markReadyCompleted() { readyCompleted = true; }
    public void markShutdownStarted() { shutdownStarted = true; }
    public void markStartupSeedingCompleted() { startupSeedingState = StartupSeedingState.COMPLETED; }
    public void markStartupSeedingFailed() { startupSeedingState = StartupSeedingState.FAILED; }

    public boolean isBootCompleted() { return bootCompleted; }
    public boolean isStartCompleted() { return startCompleted; }
    public boolean isReadyCompleted() { return readyCompleted; }
    public boolean isShutdownStarted() { return shutdownStarted; }
    public StartupSeedingState getStartupSeedingState() { return startupSeedingState; }
    public boolean isStartupSeedingCompleted() { return startupSeedingState == StartupSeedingState.COMPLETED; }
    public boolean isStartupSeedingFailed() { return startupSeedingState == StartupSeedingState.FAILED; }

    void setStartupSeedingState(StartupSeedingState state) {
        startupSeedingState = Objects.requireNonNull(state, "state");
    }

    public synchronized void addScript(InitializationHook hook, String scriptPath, String state, int returnCode) {
        scriptsByPhase.computeIfAbsent(hook, k -> new ArrayList<>())
                .add(new ScriptRecord(scriptPath, state, returnCode));
    }

    public synchronized List<ScriptRecord> getScripts(InitializationHook hook) {
        return List.copyOf(scriptsByPhase.getOrDefault(hook, List.of()));
    }
}
