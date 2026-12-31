package io.floci.gcp.services.bigtable;

import com.google.bigtable.admin.v2.AuthorizedView;
import com.google.bigtable.v2.Mutation;
import com.google.bigtable.v2.ReadModifyWriteRule;
import com.google.protobuf.ByteString;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.bigtable.BigtableFilter.FilterCell;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Set;
import java.util.TreeSet;

/**
 * The data of a table an authorized view lets through: the rows starting with one of its row prefixes, and in
 * those rows the cells of its families' qualifiers and qualifier prefixes. Reads see only that data; a mutation
 * that touches anything else fails with PERMISSION_DENIED, as do DeleteFromRow and a DeleteFromFamily on a family
 * the view does not include whole (https://docs.cloud.google.com/bigtable/docs/delete-data#delete-authorized-view).
 */
final class BigtableAuthorizedView {

    private final String name;
    private final List<ByteString> rowPrefixes;
    /** The row prefixes in order; they never overlap, so only the greatest one not above a key can be its prefix. */
    private final NavigableSet<ByteString> orderedRowPrefixes =
            new TreeSet<>(ByteString.unsignedLexicographicalComparator());
    private final Map<String, Family> families = new HashMap<>();

    /** A family's qualifiers as a set, since every cell a read returns is looked up in it. */
    private record Family(Set<ByteString> qualifiers, List<ByteString> qualifierPrefixes) {
    }

    private BigtableAuthorizedView(String name, AuthorizedView.SubsetView subset) {
        this.name = name;
        this.rowPrefixes = subset.getRowPrefixesList();
        orderedRowPrefixes.addAll(rowPrefixes);
        subset.getFamilySubsetsMap().forEach((family, columns) -> families.put(family,
                new Family(Set.copyOf(columns.getQualifiersList()), columns.getQualifierPrefixesList())));
    }

    static BigtableAuthorizedView of(AuthorizedView view) {
        return new BigtableAuthorizedView(view.getName(), view.getSubsetView());
    }

    String name() {
        return name;
    }

    /** The view's rows as merged intervals of hex row keys; empty when the view has no row prefix. */
    List<BigtableRowSet.Interval> intervals() {
        List<BigtableRowSet.Interval> intervals = new ArrayList<>();
        for (ByteString prefix : rowPrefixes) {
            if (prefix.isEmpty()) {
                return List.of(BigtableRowSet.Interval.ALL);
            }
            ByteString end = prefixEnd(prefix);
            intervals.add(new BigtableRowSet.Interval(BigtableRowStore.hex(prefix), true,
                    end == null ? null : BigtableRowStore.hex(end), false));
        }
        return BigtableRowSet.merge(intervals);
    }

    boolean containsRow(ByteString rowKey) {
        ByteString floor = orderedRowPrefixes.floor(rowKey);
        return floor != null && rowKey.startsWith(floor);
    }

    boolean containsColumn(String family, ByteString qualifier) {
        Family subset = families.get(family);
        return subset != null && (subset.qualifiers().contains(qualifier)
                || subset.qualifierPrefixes().stream().anyMatch(qualifier::startsWith));
    }

    /** Whether the view includes every qualifier of the family, which it does with the empty qualifier prefix. */
    boolean containsFamily(String family) {
        Family subset = families.get(family);
        return subset != null && subset.qualifierPrefixes().contains(ByteString.EMPTY);
    }

    /** The cells of a row in the view that the view includes. */
    List<FilterCell> visible(List<FilterCell> cells) {
        List<FilterCell> visible = new ArrayList<>(cells.size());
        for (FilterCell cell : cells) {
            if (containsColumn(cell.family(), cell.qualifier())) {
                visible.add(cell);
            }
        }
        return visible;
    }

    void checkRow(ByteString rowKey) {
        if (!containsRow(rowKey)) {
            throw denied();
        }
    }

    void checkMutation(Mutation mutation) {
        switch (mutation.getMutationCase()) {
            case SET_CELL -> checkColumn(mutation.getSetCell().getFamilyName(),
                    mutation.getSetCell().getColumnQualifier());
            case DELETE_FROM_COLUMN -> checkColumn(mutation.getDeleteFromColumn().getFamilyName(),
                    mutation.getDeleteFromColumn().getColumnQualifier());
            case DELETE_FROM_FAMILY -> {
                String family = mutation.getDeleteFromFamily().getFamilyName();
                if (!containsFamily(family)) {
                    throw denied();
                }
            }
            case DELETE_FROM_ROW -> throw BigtableErrors.permissionDenied(
                    "DeleteFromRow is not supported through authorized view \"" + name + "\"");
            case ADD_TO_CELL -> checkColumn(mutation.getAddToCell().getFamilyName(),
                    mutation.getAddToCell().getColumnQualifier().getRawValue());
            case MERGE_TO_CELL -> checkColumn(mutation.getMergeToCell().getFamilyName(),
                    mutation.getMergeToCell().getColumnQualifier().getRawValue());
            case MUTATION_NOT_SET -> {
            }
        }
    }

    void checkRule(ReadModifyWriteRule rule) {
        checkColumn(rule.getFamilyName(), rule.getColumnQualifier());
    }

    private void checkColumn(String family, ByteString qualifier) {
        if (!containsColumn(family, qualifier)) {
            throw denied();
        }
    }

    /** Bigtable's answer to a mutation outside the view, live-checked for a column outside it. */
    private GcpException denied() {
        return BigtableErrors.permissionDenied("Cannot mutate from " + name
                + " because the mutation contains cells outside the Authorized View.");
    }

    /** The first key after every key starting with {@code prefix}, or null when there is none (all 0xff bytes). */
    static ByteString prefixEnd(ByteString prefix) {
        byte[] bytes = prefix.toByteArray();
        for (int i = bytes.length - 1; i >= 0; i--) {
            if (bytes[i] != (byte) 0xff) {
                byte[] end = new byte[i + 1];
                System.arraycopy(bytes, 0, end, 0, i + 1);
                end[i]++;
                return ByteString.copyFrom(end);
            }
        }
        return null;
    }
}
