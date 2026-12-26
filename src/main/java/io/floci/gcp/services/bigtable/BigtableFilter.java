package io.floci.gcp.services.bigtable;

import com.google.bigtable.v2.Cell;
import com.google.bigtable.v2.Column;
import com.google.bigtable.v2.ColumnRange;
import com.google.bigtable.v2.Family;
import com.google.bigtable.v2.Row;
import com.google.bigtable.v2.RowFilter;
import com.google.bigtable.v2.TimestampRange;
import com.google.bigtable.v2.ValueRange;
import com.google.protobuf.ByteString;
import io.floci.gcp.core.common.GcpException;
import io.grpc.Status;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * A compiled {@link RowFilter}. Compiling validates the whole tree once per request, so a bad filter fails before
 * any row is read; applying it maps one row's cells to the cells a read returns.
 *
 * <p>Cells flow in wire order: family by name, qualifier by unsigned bytes, newest first. Interleave and sink
 * outputs are merged back into that order. Copies of one cell from an Interleave keep the order of its branches, and
 * copies from sinks follow the others; the proto leaves the order of copies unspecified.
 */
final class BigtableFilter {

    /** A cell as filters see it; labels come only from {@code apply_label_transformer}. */
    record FilterCell(String family, ByteString qualifier, long timestamp, ByteString value, List<String> labels) {

        FilterCell withValue(ByteString newValue) {
            return new FilterCell(family, qualifier, timestamp, newValue, labels);
        }

        FilterCell withLabel(String label) {
            return new FilterCell(family, qualifier, timestamp, value, List.of(label));
        }
    }

    static final Comparator<FilterCell> WIRE_ORDER = Comparator.comparing(FilterCell::family)
            .thenComparing(FilterCell::qualifier, ByteString.unsignedLexicographicalComparator())
            .thenComparing(Comparator.comparingLong(FilterCell::timestamp).reversed());

    private static final Pattern LABEL = Pattern.compile("[a-z0-9\\-]+");
    private static final int MAX_LABEL_LENGTH = 15;
    private static final int MAX_SERIALIZED_BYTES = 20480;
    private static final int MAX_NESTING = 20;
    /** Bigtable's limit on the data a read returns for one row. */
    static final long MAX_ROW_OUTPUT_BYTES = 256L << 20;
    /** What a cell costs beyond its family, qualifier and value, so copies of empty cells add up too. */
    private static final int CELL_OVERHEAD_BYTES = 64;
    /**
     * The most cells Interleaves and sinks hold for one row while the filter runs: as many as fit in the read limit at
     * {@link #CELL_OVERHEAD_BYTES} each. Copies of a cell share its value, so a copy costs only that overhead.
     */
    private static final long MAX_CELL_COPIES = MAX_ROW_OUTPUT_BYTES / CELL_OVERHEAD_BYTES;

    private final Node root;

    private BigtableFilter(Node root) {
        this.root = root;
    }

    /**
     * The filter, checked; the proto limits its serialized size and how deep Chains, Interleaves and Conditions
     * nest. As on Bigtable, the tree is checked depth first, a sub-filter's error names the path to it, and a
     * composite's own checks run after its sub-filters'.
     */
    static BigtableFilter compile(RowFilter filter) {
        int size = filter.getSerializedSize();
        if (size > MAX_SERIALIZED_BYTES) {
            throw BigtableErrors.invalidArgument("Row filter exceeds maximum size of " + MAX_SERIALIZED_BYTES
                    + " bytes");
        }
        return new BigtableFilter(node(filter, false, 0));
    }

    /** A sub-filter, compiled; its INVALID_ARGUMENT names where it is, like Bigtable's. */
    private static Node child(String where, RowFilter filter, boolean inCondition, int depth) {
        try {
            return node(filter, inCondition, depth);
        } catch (GcpException e) {
            if (e.getGrpcCode() != Status.Code.INVALID_ARGUMENT) {
                throw e;
            }
            throw BigtableErrors.invalidArgument(where + " : " + e.getMessage());
        }
    }

    /** The cells of a stored row, in wire order. */
    static List<FilterCell> cells(Row row) {
        List<FilterCell> cells = new ArrayList<>();
        for (Family family : row.getFamiliesList()) {
            for (Column column : family.getColumnsList()) {
                for (Cell cell : column.getCellsList()) {
                    cells.add(new FilterCell(family.getName(), column.getQualifier(), cell.getTimestampMicros(),
                            cell.getValue(), List.of()));
                }
            }
        }
        return cells;
    }

    /**
     * The bytes a read returns for these cells, as checked against {@link #MAX_ROW_OUTPUT_BYTES}: a family, qualifier
     * and value plus {@link #CELL_OVERHEAD_BYTES} for each.
     */
    static long outputBytes(List<FilterCell> cells) {
        long bytes = 0;
        for (FilterCell cell : cells) {
            bytes += CELL_OVERHEAD_BYTES + cell.family().length() + cell.qualifier().size() + cell.value().size();
        }
        return bytes;
    }

    /**
     * The cells a read returns for a row, in wire order, including what sinks send straight to the output. The read
     * checks them against the read limit.
     */
    List<FilterCell> apply(ByteString rowKey, List<FilterCell> cells) {
        Sunk sunk = new Sunk();
        List<FilterCell> out = root.apply(rowKey, cells, sunk);
        if (!sunk.cells.isEmpty()) {
            List<FilterCell> merged = new ArrayList<>(out);
            merged.addAll(sunk.cells);
            merged.sort(WIRE_ORDER);
            out = merged;
        }
        return out;
    }

    /** Whether the filter outputs any cell for a row, sinks included, as a CheckAndMutateRow predicate. */
    boolean matches(ByteString rowKey, List<FilterCell> cells) {
        Sunk sunk = new Sunk();
        return !root.apply(rowKey, cells, sunk).isEmpty() || !sunk.cells.isEmpty();
    }

    /**
     * Fails when {@code held} cells plus {@code cells} pass {@link #MAX_CELL_COPIES}. Interleaves and sinks copy
     * cells, so a small filter could otherwise multiply a row past what the heap holds. A later filter may still
     * narrow the row, so what is held on the way is not checked against the read limit.
     */
    private static void checkCopies(ByteString rowKey, long held, List<FilterCell> cells) {
        if (held + cells.size() > MAX_CELL_COPIES) {
            throw GcpException.failedPrecondition("The Interleaves and sinks of the row filter hold more than "
                    + MAX_CELL_COPIES + " cells of row '" + rowKey.toStringUtf8() + "', the most floci-gcp allows");
        }
    }

    @FunctionalInterface
    private interface Node {
        List<FilterCell> apply(ByteString rowKey, List<FilterCell> in, Sunk sunk);
    }

    /** The cells sinks send straight to the output. */
    private static final class Sunk {
        private final List<FilterCell> cells = new ArrayList<>();
    }

    /** {@code depth} counts the Chains, Interleaves and Conditions around the filter. */
    private static Node node(RowFilter filter, boolean inCondition, int depth) {
        if (depth > MAX_NESTING) {
            throw BigtableErrors.invalidArgument("Cannot nest row filters more than " + MAX_NESTING
                    + " layers deep");
        }
        return switch (filter.getFilterCase()) {
            case CHAIN -> chain(filter.getChain().getFiltersList(), inCondition, depth);
            case INTERLEAVE -> interleave(filter.getInterleave().getFiltersList(), inCondition, depth);
            case CONDITION -> condition(filter.getCondition(), depth);
            case SINK -> {
                requireTrue(filter.getSink(), "sink");
                if (inCondition) {
                    throw BigtableErrors.invalidArgument("sink cannot be used within a Condition");
                }
                yield (key, in, sunk) -> {
                    checkCopies(key, sunk.cells.size(), in);
                    sunk.cells.addAll(in);
                    return List.of();
                };
            }
            case PASS_ALL_FILTER -> {
                requireTrue(filter.getPassAllFilter(), "pass_all_filter");
                yield (key, in, sunk) -> in;
            }
            case BLOCK_ALL_FILTER -> {
                requireTrue(filter.getBlockAllFilter(), "block_all_filter");
                yield (key, in, sunk) -> List.of();
            }
            case ROW_KEY_REGEX_FILTER -> {
                BigtableRegex regex = BigtableRegex.compile(filter.getRowKeyRegexFilter(), "row_key_regex_filter");
                yield (key, in, sunk) -> regex.matches(key) ? in : List.of();
            }
            case ROW_SAMPLE_FILTER -> {
                double probability = filter.getRowSampleFilter();
                if (!(probability > 0 && probability < 1)) {
                    throw BigtableErrors.invalidArgument("row_sample_filter must be greater than 0 and less than 1");
                }
                yield (key, in, sunk) -> ThreadLocalRandom.current().nextDouble() < probability ? in : List.of();
            }
            case FAMILY_NAME_REGEX_FILTER -> {
                String pattern = filter.getFamilyNameRegexFilter();
                if (pattern.indexOf(':') >= 0) {
                    throw BigtableErrors.invalidArgument("family_name_regex_filter must not contain ':'");
                }
                BigtableRegex regex = BigtableRegex.compile(pattern, "family_name_regex_filter");
                yield cellFilter(cell -> regex.matches(cell.family()));
            }
            case COLUMN_QUALIFIER_REGEX_FILTER -> {
                BigtableRegex regex = BigtableRegex.compile(filter.getColumnQualifierRegexFilter(),
                        "column_qualifier_regex_filter");
                yield cellFilter(cell -> regex.matches(cell.qualifier()));
            }
            case COLUMN_RANGE_FILTER -> cellFilter(columnRange(filter.getColumnRangeFilter()));
            case TIMESTAMP_RANGE_FILTER -> cellFilter(timestampRange(filter.getTimestampRangeFilter()));
            case VALUE_REGEX_FILTER -> {
                BigtableRegex regex = BigtableRegex.compile(filter.getValueRegexFilter(), "value_regex_filter");
                yield cellFilter(cell -> regex.matches(cell.value()));
            }
            case VALUE_RANGE_FILTER -> cellFilter(valueRange(filter.getValueRangeFilter()));
            case CELLS_PER_ROW_OFFSET_FILTER -> {
                int offset = positive(filter.getCellsPerRowOffsetFilter(), "cells_per_row_offset_filter");
                yield (key, in, sunk) -> offset >= in.size() ? List.of() : in.subList(offset, in.size());
            }
            case CELLS_PER_ROW_LIMIT_FILTER -> {
                int limit = positive(filter.getCellsPerRowLimitFilter(), "cells_per_row_limit_filter");
                yield (key, in, sunk) -> in.size() <= limit ? in : in.subList(0, limit);
            }
            case CELLS_PER_COLUMN_LIMIT_FILTER -> {
                int limit = positive(filter.getCellsPerColumnLimitFilter(), "cells_per_column_limit_filter");
                yield (key, in, sunk) -> cellsPerColumn(in, limit);
            }
            case STRIP_VALUE_TRANSFORMER -> {
                requireTrue(filter.getStripValueTransformer(), "strip_value_transformer");
                yield (key, in, sunk) -> in.stream().map(cell -> cell.withValue(ByteString.EMPTY)).toList();
            }
            case APPLY_LABEL_TRANSFORMER -> {
                String label = filter.getApplyLabelTransformer();
                if (label.length() > MAX_LABEL_LENGTH || !LABEL.matcher(label).matches()) {
                    throw BigtableErrors.invalidArgument("apply_label_transformer \"" + label
                            + "\" must match [a-z0-9\\-]+ and be at most " + MAX_LABEL_LENGTH + " characters");
                }
                yield (key, in, sunk) -> in.stream().map(cell -> cell.withLabel(label)).toList();
            }
            case VALUE_BITMASK_FILTER -> {
                byte[] mask = filter.getValueBitmaskFilter().getMask().toByteArray();
                yield cellFilter(cell -> matchesBitmask(cell.value(), mask));
            }
            case FILTER_NOT_SET -> {
                // A filter type newer than floci's stubs arrives as an unknown field; passing all would be wrong.
                if (!filter.getUnknownFields().asMap().isEmpty()) {
                    throw BigtableErrors.unimplemented("Unsupported row filter");
                }
                yield (key, in, sunk) -> in;
            }
        };
    }

    private static Node chain(List<RowFilter> filters, boolean inCondition, int depth) {
        List<Node> nodes = new ArrayList<>();
        for (int i = 0; i < filters.size(); i++) {
            nodes.add(child("Error in chained row filter #" + i, filters.get(i), inCondition, depth + 1));
        }
        if (filters.size() < 2) {
            throw BigtableErrors.invalidArgument("Chain must contain at least two RowFilters");
        }
        if (filters.stream().filter(BigtableFilter::appliesLabel).count() > 1) {
            throw BigtableErrors.invalidArgument(
                    "A Chain may have at most one sub-filter that contains apply_label_transformer");
        }
        return (key, in, sunk) -> {
            List<FilterCell> cells = in;
            for (Node node : nodes) {
                if (cells.isEmpty()) {
                    break;
                }
                cells = node.apply(key, cells, sunk);
            }
            return cells;
        };
    }

    private static Node interleave(List<RowFilter> filters, boolean inCondition, int depth) {
        List<Node> nodes = new ArrayList<>();
        for (int i = 0; i < filters.size(); i++) {
            nodes.add(child("Error in interleaved row filter #" + i, filters.get(i), inCondition, depth + 1));
        }
        if (filters.size() < 2) {
            throw BigtableErrors.invalidArgument("Interleave must contain at least two RowFilters");
        }
        return (key, in, sunk) -> {
            List<FilterCell> out = new ArrayList<>();
            for (Node node : nodes) {
                List<FilterCell> branch = node.apply(key, in, sunk);
                checkCopies(key, out.size(), branch);
                out.addAll(branch);
            }
            out.sort(WIRE_ORDER);
            return out;
        };
    }

    /** Only the predicate's error prefix is Bigtable's, seen live; the branches' follow its pattern. */
    private static Node condition(RowFilter.Condition condition, int depth) {
        Node predicate = condition.hasPredicateFilter() ? child("Error in field 'condition filter predicate'",
                condition.getPredicateFilter(), true, depth + 1) : null;
        Node onTrue = condition.hasTrueFilter() ? child("Error in field 'condition filter true filter'",
                condition.getTrueFilter(), true, depth + 1) : null;
        Node onFalse = condition.hasFalseFilter() ? child("Error in field 'condition filter false filter'",
                condition.getFalseFilter(), true, depth + 1) : null;
        if (!condition.hasTrueFilter() && !condition.hasFalseFilter()) {
            throw BigtableErrors.invalidArgument("Condition filter must specify at least one case");
        }
        return (key, in, sunk) -> {
            boolean matched = predicate == null ? !in.isEmpty() : !predicate.apply(key, in, sunk).isEmpty();
            Node branch = matched ? onTrue : onFalse;
            return branch == null ? List.of() : branch.apply(key, in, sunk);
        };
    }

    private static boolean appliesLabel(RowFilter filter) {
        return switch (filter.getFilterCase()) {
            case APPLY_LABEL_TRANSFORMER -> true;
            case CHAIN -> filter.getChain().getFiltersList().stream().anyMatch(BigtableFilter::appliesLabel);
            case INTERLEAVE -> filter.getInterleave().getFiltersList().stream().anyMatch(BigtableFilter::appliesLabel);
            case CONDITION -> appliesLabel(filter.getCondition().getTrueFilter())
                    || appliesLabel(filter.getCondition().getFalseFilter());
            default -> false;
        };
    }

    private static Node cellFilter(Predicate<FilterCell> predicate) {
        return (key, in, sunk) -> in.stream().filter(predicate).toList();
    }

    private static List<FilterCell> cellsPerColumn(List<FilterCell> in, int limit) {
        List<FilterCell> out = new ArrayList<>();
        FilterCell column = null;
        int count = 0;
        for (FilterCell cell : in) {
            if (column == null || !column.family().equals(cell.family()) || !column.qualifier().equals(cell.qualifier())) {
                column = cell;
                count = 0;
            }
            if (count++ < limit) {
                out.add(cell);
            }
        }
        return out;
    }

    private static Predicate<FilterCell> columnRange(ColumnRange range) {
        Comparator<ByteString> order = ByteString.unsignedLexicographicalComparator();
        String family = range.getFamilyName();
        return cell -> {
            if (!cell.family().equals(family)) {
                return false;
            }
            ByteString qualifier = cell.qualifier();
            boolean afterStart = switch (range.getStartQualifierCase()) {
                case START_QUALIFIER_CLOSED -> order.compare(qualifier, range.getStartQualifierClosed()) >= 0;
                case START_QUALIFIER_OPEN -> order.compare(qualifier, range.getStartQualifierOpen()) > 0;
                case STARTQUALIFIER_NOT_SET -> true;
            };
            boolean beforeEnd = switch (range.getEndQualifierCase()) {
                case END_QUALIFIER_CLOSED -> order.compare(qualifier, range.getEndQualifierClosed()) <= 0;
                case END_QUALIFIER_OPEN -> order.compare(qualifier, range.getEndQualifierOpen()) < 0;
                case ENDQUALIFIER_NOT_SET -> true;
            };
            return afterStart && beforeEnd;
        };
    }

    private static Predicate<FilterCell> timestampRange(TimestampRange range) {
        long start = range.getStartTimestampMicros();
        long end = range.getEndTimestampMicros();
        if (start < 0 || end < 0) {
            throw BigtableErrors.invalidArgument("timestamp_range_filter bounds must not be negative");
        }
        if (end != 0 && start >= end) {
            throw BigtableErrors.invalidArgument("Error in field 'timestamp_range_filter' : Inverted or empty"
                    + " timestamp range [" + start + ", " + end + ")");
        }
        return cell -> cell.timestamp() >= start && (end == 0 || cell.timestamp() < end);
    }

    private static Predicate<FilterCell> valueRange(ValueRange range) {
        Comparator<ByteString> order = ByteString.unsignedLexicographicalComparator();
        return cell -> {
            ByteString value = cell.value();
            boolean afterStart = switch (range.getStartValueCase()) {
                case START_VALUE_CLOSED -> order.compare(value, range.getStartValueClosed()) >= 0;
                case START_VALUE_OPEN -> order.compare(value, range.getStartValueOpen()) > 0;
                case STARTVALUE_NOT_SET -> true;
            };
            boolean beforeEnd = switch (range.getEndValueCase()) {
                case END_VALUE_CLOSED -> order.compare(value, range.getEndValueClosed()) <= 0;
                case END_VALUE_OPEN -> order.compare(value, range.getEndValueOpen()) < 0;
                case ENDVALUE_NOT_SET -> true;
            };
            return afterStart && beforeEnd;
        };
    }

    /** {@code (value & mask) == mask}; a value whose length differs from the mask's never matches. */
    private static boolean matchesBitmask(ByteString value, byte[] mask) {
        if (value.size() != mask.length) {
            return false;
        }
        for (int i = 0; i < mask.length; i++) {
            if ((value.byteAt(i) & mask[i]) != mask[i]) {
                return false;
            }
        }
        return true;
    }

    private static void requireTrue(boolean value, String field) {
        if (!value) {
            throw BigtableErrors.invalidArgument(field + " must be true");
        }
    }

    /** Bigtable refuses a cell count below 1, 0 included. */
    private static int positive(int value, String field) {
        if (value < 1) {
            throw BigtableErrors.invalidArgument("Error in field '" + field + "' : argument must be > 0");
        }
        return value;
    }
}
