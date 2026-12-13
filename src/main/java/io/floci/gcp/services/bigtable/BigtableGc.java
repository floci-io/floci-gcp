package io.floci.gcp.services.bigtable;

import com.google.bigtable.admin.v2.ColumnFamily;
import com.google.bigtable.admin.v2.GcRule;
import com.google.bigtable.admin.v2.Table;
import com.google.bigtable.v2.Cell;
import com.google.bigtable.v2.Column;
import com.google.bigtable.v2.Family;
import com.google.bigtable.v2.Row;
import com.google.protobuf.util.Durations;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Column-family garbage collection rules. A rule looks at one column's cells, newest first, and selects the
 * garbage: {@code max_num_versions} all but the newest N, {@code max_age} those older than now minus the age, a
 * union what any sub-rule selects, an intersection what every sub-rule selects. An intersection or union without
 * sub-rules and an unset rule select nothing.
 */
final class BigtableGc {

    /** A table's rules with their {@link #ages}, computed once for all the rows a request or sweep touches. */
    record Policy(Map<String, GcRule> rules, Map<String, long[]> ages) {

        static Policy of(Table schema) {
            Map<String, GcRule> rules = BigtableGc.rules(schema);
            return new Policy(rules, BigtableGc.ages(rules));
        }
    }

    private BigtableGc() {
    }

    /** The table's families that have a rule, by name. */
    static Map<String, GcRule> rules(Table schema) {
        Map<String, GcRule> rules = new HashMap<>();
        for (Map.Entry<String, ColumnFamily> family : schema.getColumnFamiliesMap().entrySet()) {
            GcRule rule = family.getValue().getGcRule();
            if (rule.getRuleCase() != GcRule.RuleCase.RULE_NOT_SET) {
                rules.put(family.getKey(), rule);
            }
        }
        return rules;
    }

    /** Which of a column's cells the rule selects; {@code timestamps} are newest first. */
    static boolean[] garbage(GcRule rule, long[] timestamps, long nowMicros) {
        boolean[] garbage = new boolean[timestamps.length];
        switch (rule.getRuleCase()) {
            case MAX_NUM_VERSIONS -> {
                for (int i = rule.getMaxNumVersions(); i < timestamps.length; i++) {
                    garbage[i] = true;
                }
            }
            case MAX_AGE -> {
                long cutoff = nowMicros - Durations.toMicros(rule.getMaxAge());
                for (int i = 0; i < timestamps.length; i++) {
                    garbage[i] = timestamps[i] < cutoff;
                }
            }
            case UNION -> {
                for (GcRule sub : rule.getUnion().getRulesList()) {
                    boolean[] selected = garbage(sub, timestamps, nowMicros);
                    for (int i = 0; i < garbage.length; i++) {
                        garbage[i] |= selected[i];
                    }
                }
            }
            case INTERSECTION -> {
                List<GcRule> subs = rule.getIntersection().getRulesList();
                if (!subs.isEmpty()) {
                    Arrays.fill(garbage, true);
                }
                for (GcRule sub : subs) {
                    boolean[] selected = garbage(sub, timestamps, nowMicros);
                    for (int i = 0; i < garbage.length; i++) {
                        garbage[i] &= selected[i];
                    }
                }
            }
            case RULE_NOT_SET -> {
            }
        }
        return garbage;
    }

    /**
     * For each family whose rule has a {@code max_age}, every distinct age in it in microseconds, ascending. Only
     * crossing one of these thresholds can make a cell garbage without a write or a rule change. Families without
     * one only lose cells to {@code max_num_versions}, which writes enforce.
     */
    static Map<String, long[]> ages(Map<String, GcRule> rules) {
        Map<String, long[]> ages = new HashMap<>();
        rules.forEach((family, rule) -> {
            TreeSet<Long> found = new TreeSet<>();
            collectAges(rule, found);
            if (!found.isEmpty()) {
                ages.put(family, found.stream().mapToLong(Long::longValue).toArray());
            }
        });
        return ages;
    }

    /**
     * When a cell of the row can next become garbage by age, or {@link Long#MAX_VALUE}. A cell already past every
     * age of its family's rule is skipped: what keeps it, such as {@code max_num_versions} inside an intersection,
     * only changes with a write, which applies the rules itself, or a rule change, which makes the table due.
     */
    static long nextDue(Row row, Map<String, long[]> ages, long nowMicros) {
        long due = Long.MAX_VALUE;
        for (Family family : row.getFamiliesList()) {
            long[] familyAges = ages.get(family.getName());
            if (familyAges == null) {
                continue;
            }
            for (Column column : family.getColumnsList()) {
                for (Cell cell : column.getCellsList()) {
                    due = Math.min(due, dueAfter(cell.getTimestampMicros(), familyAges, nowMicros));
                }
            }
        }
        return due;
    }

    /**
     * The first time after {@code nowMicros} at which a cell with this timestamp crosses one of {@code ages}, or
     * {@link Long#MAX_VALUE} when it has crossed them all.
     */
    static long dueAfter(long timestampMicros, long[] ages, long nowMicros) {
        for (long age : ages) {
            long due = dueAt(timestampMicros, age);
            // At the threshold itself the cell is not garbage yet, so a sweep then must not skip past it.
            if (due >= nowMicros) {
                return due;
            }
        }
        return Long.MAX_VALUE;
    }

    /** When a cell with this timestamp crosses an age; saturates instead of overflowing. */
    static long dueAt(long timestampMicros, long ageMicros) {
        return timestampMicros > Long.MAX_VALUE - ageMicros ? Long.MAX_VALUE : timestampMicros + ageMicros;
    }

    private static void collectAges(GcRule rule, Set<Long> ages) {
        switch (rule.getRuleCase()) {
            case MAX_AGE -> ages.add(Durations.toMicros(rule.getMaxAge()));
            case UNION -> rule.getUnion().getRulesList().forEach(sub -> collectAges(sub, ages));
            case INTERSECTION -> rule.getIntersection().getRulesList().forEach(sub -> collectAges(sub, ages));
            case MAX_NUM_VERSIONS, RULE_NOT_SET -> {
            }
        }
    }

    /** Whether the rules select any cell of a stored row, without decoding it into a {@link BigtableRow}. */
    static boolean hasGarbage(Row row, Map<String, GcRule> rules, long nowMicros) {
        for (Family family : row.getFamiliesList()) {
            GcRule rule = rules.get(family.getName());
            if (rule == null) {
                continue;
            }
            for (Column column : family.getColumnsList()) {
                long[] timestamps = column.getCellsList().stream().mapToLong(Cell::getTimestampMicros).toArray();
                for (boolean selected : garbage(rule, timestamps, nowMicros)) {
                    if (selected) {
                        return true;
                    }
                }
            }
        }
        return false;
    }
}
