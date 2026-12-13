package io.floci.gcp.services.bigtable;

import com.google.bigtable.admin.v2.GcRule;
import io.floci.core.lifecycle.Resettable;
import io.floci.gcp.config.EmulatorConfig;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * When a table next needs a GC sweep, so the sweep skips tables that cannot have garbage. A table is due when it
 * was never swept (also after a restart: this state lives in memory only), when its rules differ from those of
 * its last sweep, or when its {@code max_age} rules can have selected a cell. Writes enforce
 * {@code max_num_versions} themselves, so only time makes a swept table due again.
 *
 * <p>The next due time is a lower bound: a sweep computes it from the cells left, a write lowers it for the cells
 * it adds, deletes leave it alone.
 */
@ApplicationScoped
public class BigtableGcSchedule implements Resettable {

    private final ConcurrentHashMap<String, State> states = new ConcurrentHashMap<>();
    private final boolean sweeping;

    @Inject
    public BigtableGcSchedule(EmulatorConfig config) {
        this(config.services().bigtable().enabled() && config.services().bigtable().gcSweepIntervalSeconds() > 0);
    }

    /** @param sweeping whether a sweeper runs; without one, writes record nothing that nobody would clear */
    BigtableGcSchedule(boolean sweeping) {
        this.sweeping = sweeping;
    }

    BigtableGcSchedule() {
        this(true);
    }

    /** Lowers the table's next due time; {@code due} is when a written cell can first be garbage. */
    void written(String tablePrefix, long due) {
        if (!sweeping) {
            return;
        }
        State state = states.computeIfAbsent(tablePrefix, p -> new State());
        synchronized (state) {
            state.nextDue = Math.min(state.nextDue, due);
            state.writtenDue = Math.min(state.writtenDue, due);
        }
    }

    boolean isDue(String tablePrefix, Map<String, GcRule> rules, long nowMicros) {
        State state = states.get(tablePrefix);
        if (state == null) {
            return true;
        }
        synchronized (state) {
            return !rules.equals(state.sweptRules) || state.nextDue <= nowMicros;
        }
    }

    void startSweep(String tablePrefix) {
        State state = states.computeIfAbsent(tablePrefix, p -> new State());
        synchronized (state) {
            state.writtenDue = Long.MAX_VALUE;
        }
    }

    /**
     * Records a finished sweep. A write during the sweep may have added a cell the sweep did not see, so the next
     * due time is the earlier of what the sweep found and what those writes reported. Rules changed during the
     * sweep differ from {@code rules}, so the table stays due.
     */
    void finishSweep(String tablePrefix, Map<String, GcRule> rules, long nextDue) {
        State state = states.computeIfAbsent(tablePrefix, p -> new State());
        synchronized (state) {
            state.sweptRules = rules;
            state.nextDue = Math.min(nextDue, state.writtenDue);
        }
    }

    /** Forgets the tables not in {@code livePrefixes}. */
    void retain(Set<String> livePrefixes) {
        states.keySet().retainAll(livePrefixes);
    }

    @Override
    public void clear() {
        states.clear();
    }

    private static final class State {
        private Map<String, GcRule> sweptRules;
        private long nextDue = Long.MIN_VALUE;
        private long writtenDue = Long.MAX_VALUE;
    }
}
