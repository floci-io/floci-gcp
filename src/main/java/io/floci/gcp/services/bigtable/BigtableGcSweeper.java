package io.floci.gcp.services.bigtable;

import com.google.bigtable.admin.v2.GcRule;
import com.google.bigtable.v2.Row;
import io.floci.core.storage.StorageFactory;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.services.bigtable.model.StoredTable;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.function.Consumer;

/**
 * Applies the column families' GC rules to rows nobody writes. Writes already apply them to the row they change;
 * the sweep catches cells that age past {@code max_age} and rules added or tightened after the cells were written.
 * Like Bigtable's own GC it runs in the background, so a read may still return a cell a rule selects. Tables that
 * cannot have garbage are skipped (see {@link BigtableGcSchedule}).
 *
 * <p>Each row is collected under the table's read lock and the row's monitor, like a row mutation (see
 * {@link BigtableLocks}).
 */
@ApplicationScoped
public class BigtableGcSweeper {

    private static final Logger LOG = Logger.getLogger(BigtableGcSweeper.class);

    private final BigtableTableService tables;
    private final BigtableRowStore rows;
    private final BigtableLocks locks;
    private final BigtableGcSchedule schedule;
    private final long sweepIntervalSeconds;
    private final boolean enabled;
    private final ScheduledExecutorService executor;

    private final StorageFactory storageFactory;

    /** Runs before each row is collected, outside the locks; tests interleave competing operations with it. */
    volatile Consumer<String> beforeCollect = key -> { };

    @Inject
    public BigtableGcSweeper(BigtableTableService tables, BigtableRowStore rows, BigtableLocks locks,
            BigtableGcSchedule schedule, StorageFactory storageFactory, EmulatorConfig config) {
        this(tables, rows, locks, schedule, storageFactory, config.services().bigtable().gcSweepIntervalSeconds(),
                config.services().bigtable().enabled());
    }

    BigtableGcSweeper(BigtableTableService tables, BigtableRowStore rows, BigtableLocks locks,
            BigtableGcSchedule schedule, StorageFactory storageFactory, long sweepIntervalSeconds,
            boolean serviceEnabled) {
        this.tables = tables;
        this.rows = rows;
        this.locks = locks;
        this.schedule = schedule;
        this.storageFactory = storageFactory;
        this.sweepIntervalSeconds = sweepIntervalSeconds;
        this.enabled = serviceEnabled && sweepIntervalSeconds > 0;
        this.executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "bigtable-gc-sweeper");
            t.setDaemon(true);
            return t;
        });
    }

    void onStart(@Observes StartupEvent ignored) {
        if (!enabled) {
            LOG.debug("Bigtable GC sweeper disabled by configuration");
            return;
        }
        // Loaded rows may have garbage and no known due time: sweep every table once right after each load.
        storageFactory.afterLoad(() -> {
            schedule.clear();
            executor.execute(this::sweepSafely);
        });
        executor.scheduleWithFixedDelay(this::sweepSafely, sweepIntervalSeconds, sweepIntervalSeconds,
                TimeUnit.SECONDS);
        LOG.infof("Bigtable GC sweeper started (sweep every %ds)", sweepIntervalSeconds);
    }

    void onStop(@Observes ShutdownEvent ignored) {
        executor.shutdownNow();
    }

    void sweepSafely() {
        try {
            int collected = sweep(ChronoUnit.MICROS.between(Instant.EPOCH, Instant.now()));
            if (collected > 0) {
                LOG.debugf("Bigtable GC sweep collected cells of %d rows", collected);
            }
        } catch (RuntimeException | Error e) {
            // Anything escaping a scheduled task cancels every later sweep.
            LOG.errorf(e, "Bigtable GC sweep failed");
        }
    }

    /**
     * Collects the garbage of every table that {@link BigtableGcSchedule} says is due; answers how many rows
     * changed.
     */
    int sweep(long nowMicros) {
        int changed = 0;
        Set<String> live = new HashSet<>();
        for (StoredTable snapshot : tables.tables()) {
            String prefix = BigtableRowStore.prefix(snapshot);
            BigtableGc.Policy gc = BigtableGc.Policy.of(BigtableTableService.schemaOf(snapshot));
            Map<String, GcRule> rules = gc.rules();
            if (rules.isEmpty()) {
                continue;
            }
            live.add(prefix);
            if (!schedule.isDue(prefix, rules, nowMicros)) {
                continue;
            }
            schedule.startSweep(prefix);
            long nextDue = Long.MAX_VALUE;
            for (String key : rows.rows(snapshot).keySet()) {
                beforeCollect.accept(key);
                Swept swept = collect(snapshot, gc, key, nowMicros);
                if (swept.changed()) {
                    changed++;
                }
                nextDue = Math.min(nextDue, swept.nextDue());
            }
            schedule.finishSweep(prefix, rules, nextDue);
        }
        schedule.retain(live);
        return changed;
    }

    /** @param snapshotGc the policy of {@code snapshot}'s schema, used while the table keeps that schema */
    private Swept collect(StoredTable snapshot, BigtableGc.Policy snapshotGc, String key, long nowMicros) {
        Lock lock = locks.table(snapshot.name()).readLock();
        lock.lock();
        try {
            StoredTable table = tables.findTable(snapshot.name());
            if (table == null || !table.incarnation().equals(snapshot.incarnation())) {
                return Swept.NOTHING;
            }
            BigtableGc.Policy gc = table.table() == snapshot.table()
                    ? snapshotGc : BigtableGc.Policy.of(BigtableTableService.schemaOf(table));
            synchronized (locks.row(key)) {
                byte[] stored = rows.get(table, key);
                if (stored == null) {
                    return Swept.NOTHING;
                }
                // The common case, nothing to collect, costs a parse but no decode and no write.
                Row parsed = BigtableRow.parse(stored);
                if (!BigtableGc.hasGarbage(parsed, gc.rules(), nowMicros)) {
                    return new Swept(false, BigtableGc.nextDue(parsed, gc.ages(), nowMicros));
                }
                BigtableRow row = BigtableRow.decode(stored);
                row.collectGarbage(gc.rules(), nowMicros);
                byte[] encoded = row.encode();
                rows.write(table, key, encoded);
                return new Swept(true, encoded == null
                        ? Long.MAX_VALUE : BigtableGc.nextDue(BigtableRow.parse(encoded), gc.ages(), nowMicros));
            }
        } finally {
            lock.unlock();
        }
    }

    private record Swept(boolean changed, long nextDue) {
        static final Swept NOTHING = new Swept(false, Long.MAX_VALUE);
    }
}
