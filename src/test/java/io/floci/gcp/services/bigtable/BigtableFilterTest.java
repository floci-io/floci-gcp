package io.floci.gcp.services.bigtable;

import com.google.bigtable.v2.ColumnRange;
import com.google.bigtable.v2.RowFilter;
import com.google.bigtable.v2.TimestampRange;
import com.google.bigtable.v2.ValueBitmask;
import com.google.bigtable.v2.ValueRange;
import com.google.protobuf.ByteString;
import com.google.protobuf.UnknownFieldSet;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.bigtable.BigtableFilter.FilterCell;
import io.grpc.Status;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class BigtableFilterTest {

    private static final ByteString KEY = bytes("row-1");

    /** a:x@3, a:x@2, a:y@1, b:x@5, in wire order. */
    private static final List<FilterCell> ROW = List.of(
            cell("a", "x", 3, "v3"), cell("a", "x", 2, "v2"), cell("a", "y", 1, "w"), cell("b", "x", 5, "ÿ"));

    @Test
    void emptyAndPassAllFiltersPassEveryCellAndBlockAllNone() {
        assertEquals(ROW, apply(RowFilter.getDefaultInstance()));
        assertEquals(ROW, apply(RowFilter.newBuilder().setPassAllFilter(true).build()));
        assertEquals(List.of(), apply(RowFilter.newBuilder().setBlockAllFilter(true).build()));
        assertInvalid(RowFilter.newBuilder().setPassAllFilter(false).build());
    }

    @Test
    void regexFiltersMatchTheWholeValueByteForByte() {
        assertEquals(ROW, apply(RowFilter.newBuilder().setRowKeyRegexFilter(bytes("row-\\d")).build()));
        assertEquals(List.of(), apply(RowFilter.newBuilder().setRowKeyRegexFilter(bytes("row")).build()));
        assertEquals(timestamps(5), timestamps(apply(RowFilter.newBuilder().setFamilyNameRegexFilter("b").build())));
        assertEquals(timestamps(1), timestamps(apply(RowFilter.newBuilder()
                .setColumnQualifierRegexFilter(bytes("y")).build())));
        assertEquals(timestamps(3, 2), timestamps(apply(RowFilter.newBuilder()
                .setValueRegexFilter(bytes("v.")).build())));
        // A byte from 0x80 up, as RegexUtil.literalRegex leaves it, matches itself.
        assertEquals(timestamps(5), timestamps(apply(RowFilter.newBuilder()
                .setValueRegexFilter(bytes("ÿ")).build())));
        assertEquals(timestamps(1, 5), timestamps(apply(RowFilter.newBuilder()
                .setValueRegexFilter(bytes("\\C")).build())));
        assertInvalid(RowFilter.newBuilder().setValueRegexFilter(bytes("(")).build());
        assertInvalid(RowFilter.newBuilder().setFamilyNameRegexFilter("a:b").build());
    }

    @Test
    void regexesTooDeepForRe2jAreInvalidArguments() throws Exception {
        onSmallStack(() -> {
            assertInvalid(RowFilter.newBuilder().setRowKeyRegexFilter(bytes("(".repeat(6000) + "a"
                    + ")".repeat(6000))).build());
            BigtableFilter repetitions = BigtableFilter.compile(RowFilter.newBuilder()
                    .setValueRegexFilter(bytes("x*".repeat(10_000))).build());
            List<FilterCell> cells = List.of(new FilterCell("a", bytes("q"), 1, bytes("x".repeat(100)), List.of()));

            assertEquals(Status.Code.INVALID_ARGUMENT, assertThrows(GcpException.class,
                    () -> repetitions.apply(KEY, cells)).getGrpcCode());
        });
    }

    /**
     * Whether RE2J's recursion overflows depends on the stack size and on whether the JIT has compiled RE2J, whose
     * frames are then much smaller. On 128 KiB these patterns overflow either way; on 256 KiB a warm RE2J compiles
     * 3000 nested groups.
     */
    private static void onSmallStack(Runnable body) throws Exception {
        FutureTask<Void> task = new FutureTask<>(body, null);
        new Thread(null, task, "small-stack", 128 * 1024).start();
        try {
            task.get(30, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Error error) {
                throw error;
            }
            throw e;
        }
    }

    @Test
    void anyByteEscapeMatchesNewlinesButDotDoesNot() {
        BigtableRegex dot = BigtableRegex.compile(bytes("a.b"), "test");
        BigtableRegex anyByte = BigtableRegex.compile(bytes("a\\Cb"), "test");

        assertFalse(dot.matches(bytes("a\nb")));
        assertTrue(anyByte.matches(bytes("a\nb")));
        assertTrue(anyByte.matches(ByteString.copyFrom(new byte[] {'a', (byte) 0x80, 'b'})));
        assertEquals("[\\C](?s:.)\\\\C", BigtableRegex.translateAnyByte("[\\C]\\C\\\\C"));
        assertEquals("[]\\C](?s:.)", BigtableRegex.translateAnyByte("[]\\C]\\C"));
        assertEquals("\\Qa\\Cb\\E(?s:.)", BigtableRegex.translateAnyByte("\\Qa\\Cb\\E\\C"));
        assertEquals("[[:alpha:]\\C](?s:.)", BigtableRegex.translateAnyByte("[[:alpha:]\\C]\\C"));
        assertTrue(BigtableRegex.compile(bytes("\\Q\\C\\E"), "test").matches(bytes("\\C")));
        assertTrue(BigtableRegex.compile(bytes("x.*z"), "test").matches(bytes("wxyz").substring(1)));
    }

    @Test
    void rangeFilters() {
        assertEquals(timestamps(3, 2), timestamps(apply(RowFilter.newBuilder().setColumnRangeFilter(ColumnRange
                .newBuilder().setFamilyName("a").setStartQualifierClosed(bytes("x")).setEndQualifierOpen(bytes("y")))
                .build())));
        assertEquals(timestamps(1), timestamps(apply(RowFilter.newBuilder().setColumnRangeFilter(ColumnRange
                .newBuilder().setFamilyName("a").setStartQualifierOpen(bytes("x"))).build())));
        assertEquals(timestamps(3, 2), timestamps(apply(RowFilter.newBuilder().setTimestampRangeFilter(
                TimestampRange.newBuilder().setStartTimestampMicros(2).setEndTimestampMicros(5)).build())));
        assertEquals(timestamps(3, 5), timestamps(apply(RowFilter.newBuilder().setTimestampRangeFilter(
                TimestampRange.newBuilder().setStartTimestampMicros(3)).build())));
        assertEquals("Error in field 'timestamp_range_filter' : Inverted or empty timestamp range [5, 5)",
                invalidMessage(RowFilter.newBuilder().setTimestampRangeFilter(TimestampRange.newBuilder()
                        .setStartTimestampMicros(5).setEndTimestampMicros(5)).build()));
        assertEquals(timestamps(3, 2), timestamps(apply(RowFilter.newBuilder().setValueRangeFilter(ValueRange
                .newBuilder().setStartValueClosed(bytes("v")).setEndValueClosed(bytes("v3"))).build())));
    }

    @Test
    void cellLimitsCountInWireOrder() {
        assertEquals(timestamps(1, 5), timestamps(apply(RowFilter.newBuilder().setCellsPerRowOffsetFilter(2).build())));
        assertEquals(timestamps(3, 2), timestamps(apply(RowFilter.newBuilder().setCellsPerRowLimitFilter(2).build())));
        assertEquals(timestamps(3, 1, 5), timestamps(apply(RowFilter.newBuilder()
                .setCellsPerColumnLimitFilter(1).build())));
        assertEquals(List.of(), apply(RowFilter.newBuilder().setCellsPerRowOffsetFilter(10).build()));
    }

    @Test
    void cellCountsBelowOneAreInvalidAsOnBigtable() {
        for (int count : new int[] {0, -1}) {
            assertEquals("Error in field 'cells_per_row_offset_filter' : argument must be > 0",
                    invalidMessage(RowFilter.newBuilder().setCellsPerRowOffsetFilter(count).build()));
            assertEquals("Error in field 'cells_per_row_limit_filter' : argument must be > 0",
                    invalidMessage(RowFilter.newBuilder().setCellsPerRowLimitFilter(count).build()));
            assertEquals("Error in field 'cells_per_column_limit_filter' : argument must be > 0",
                    invalidMessage(RowFilter.newBuilder().setCellsPerColumnLimitFilter(count).build()));
        }
        assertEquals("Error in chained row filter #1 : Error in field 'cells_per_row_limit_filter' : argument must be"
                + " > 0", invalidMessage(chain(RowFilter.newBuilder().setPassAllFilter(true).build(),
                        RowFilter.newBuilder().setCellsPerRowLimitFilter(0).build())));
    }

    @Test
    void transformersStripValuesAndApplyLabels() {
        List<FilterCell> stripped = apply(RowFilter.newBuilder().setStripValueTransformer(true).build());
        List<FilterCell> labelled = apply(RowFilter.newBuilder().setApplyLabelTransformer("my-label").build());

        assertTrue(stripped.stream().allMatch(cell -> cell.value().isEmpty()));
        assertTrue(labelled.stream().allMatch(cell -> cell.labels().equals(List.of("my-label"))));
        assertInvalid(RowFilter.newBuilder().setApplyLabelTransformer("Upper").build());
        assertInvalid(RowFilter.newBuilder().setApplyLabelTransformer("x".repeat(16)).build());
    }

    @Test
    void valueBitmaskNeedsEveryMaskBitAndTheSameLength() {
        List<FilterCell> cells = List.of(cell("a", "x", 3, "\u000f"), cell("a", "x", 2, "\u0001"),
                cell("a", "x", 1, "\u000f\u000f"));

        List<FilterCell> out = BigtableFilter.compile(RowFilter.newBuilder().setValueBitmaskFilter(ValueBitmask
                .newBuilder().setMask(bytes("\u0003"))).build()).apply(KEY, cells);

        assertEquals(timestamps(3), timestamps(out));
    }

    @Test
    void chainNarrowsInterleaveCombinesAndConditionBranches() {
        RowFilter familyA = RowFilter.newBuilder().setFamilyNameRegexFilter("a").build();
        RowFilter qualifierX = RowFilter.newBuilder().setColumnQualifierRegexFilter(bytes("x")).build();

        assertEquals(timestamps(3, 2), timestamps(apply(chain(familyA, qualifierX))));
        assertEquals(timestamps(3, 3, 2, 2, 1, 5), timestamps(apply(interleave(familyA, qualifierX))));
        assertEquals(timestamps(5), timestamps(apply(RowFilter.newBuilder().setCondition(RowFilter.Condition
                .newBuilder().setPredicateFilter(familyA)
                .setTrueFilter(RowFilter.newBuilder().setFamilyNameRegexFilter("b"))).build())));
        assertEquals(List.of(), apply(RowFilter.newBuilder().setCondition(RowFilter.Condition.newBuilder()
                .setPredicateFilter(RowFilter.newBuilder().setFamilyNameRegexFilter("zz"))
                .setTrueFilter(familyA)).build()));
        assertEquals("Chain must contain at least two RowFilters", invalidMessage(chain(familyA)));
        assertEquals("Interleave must contain at least two RowFilters", invalidMessage(interleave()));
        assertEquals("Condition filter must specify at least one case", invalidMessage(RowFilter.newBuilder()
                .setCondition(RowFilter.Condition.newBuilder().setPredicateFilter(familyA)).build()));
    }

    @Test
    void sinkSendsCellsPastTheRestOfTheChain() {
        List<FilterCell> row = List.of(cell("A", "A", 1, "w"), cell("A", "B", 2, "x"), cell("B", "B", 4, "z"));
        RowFilter filter = chain(
                RowFilter.newBuilder().setFamilyNameRegexFilter("A").build(),
                interleave(RowFilter.newBuilder().setPassAllFilter(true).build(),
                        chain(RowFilter.newBuilder().setApplyLabelTransformer("foo").build(),
                                RowFilter.newBuilder().setSink(true).build())),
                RowFilter.newBuilder().setColumnQualifierRegexFilter(bytes("B")).build());

        List<FilterCell> out = BigtableFilter.compile(filter).apply(KEY, row);

        assertEquals(List.of(cell("A", "A", 1, "w").withLabel("foo"), cell("A", "B", 2, "x"),
                cell("A", "B", 2, "x").withLabel("foo")), out);
    }

    @Test
    void invalidFilterTreesAreRejected() {
        RowFilter label = RowFilter.newBuilder().setApplyLabelTransformer("l").build();
        RowFilter sink = RowFilter.newBuilder().setSink(true).build();

        assertInvalid(chain(label, label));
        assertInvalid(chain(interleave(label, RowFilter.newBuilder().setPassAllFilter(true).build()), label));
        assertDoesNotThrow(() -> BigtableFilter.compile(interleave(label, label)));
        assertInvalid(RowFilter.newBuilder().setCondition(RowFilter.Condition.newBuilder()
                .setTrueFilter(sink)).build());
        assertInvalid(RowFilter.newBuilder().setCondition(RowFilter.Condition.newBuilder()
                .setFalseFilter(chain(RowFilter.newBuilder().setPassAllFilter(true).build(), sink))).build());
        assertInvalid(RowFilter.newBuilder().setCondition(RowFilter.Condition.newBuilder()
                .setPredicateFilter(interleave(label, sink))).build());
        assertInvalid(RowFilter.newBuilder().setRowSampleFilter(0).build());
        assertInvalid(RowFilter.newBuilder().setRowSampleFilter(1).build());
        assertDoesNotThrow(() -> BigtableFilter.compile(RowFilter.newBuilder().setRowSampleFilter(0.5).build()));
    }

    @Test
    void filtersOverTheProtosSizeAndNestingLimitsAreRejected() {
        RowFilter pass = RowFilter.newBuilder().setPassAllFilter(true).build();
        RowFilter nineteen = pass;
        for (int depth = 0; depth < 19; depth++) {
            nineteen = chain(nineteen, pass);
        }
        RowFilter nested = chain(nineteen, pass);
        RowFilter conditionOverNineteen = RowFilter.newBuilder().setCondition(RowFilter.Condition.newBuilder()
                .setPredicateFilter(nineteen).setTrueFilter(pass)).build();
        RowFilter.Chain.Builder wide = RowFilter.Chain.newBuilder();
        while (wide.build().getSerializedSize() <= 20480) {
            wide.addFilters(RowFilter.newBuilder().setColumnQualifierRegexFilter(ByteString.copyFromUtf8("q.*")));
        }

        assertDoesNotThrow(() -> BigtableFilter.compile(nested));
        assertDoesNotThrow(() -> BigtableFilter.compile(conditionOverNineteen));
        String tooDeep = "Cannot nest row filters more than 20 layers deep";
        assertEquals("Error in interleaved row filter #0 : " + "Error in chained row filter #0 : ".repeat(20)
                + tooDeep, invalidMessage(interleave(nested, pass)));
        assertEquals("Error in field 'condition filter predicate' : " + "Error in chained row filter #0 : ".repeat(20)
                + tooDeep, invalidMessage(RowFilter.newBuilder().setCondition(RowFilter.Condition.newBuilder()
                        .setPredicateFilter(nested).setTrueFilter(pass)).build()));
        RowFilter single = pass;
        for (int depth = 0; depth < 20; depth++) {
            single = chain(single);
        }
        assertEquals("Error in chained row filter #0 : ".repeat(19) + "Chain must contain at least two RowFilters",
                invalidMessage(single));
        assertEquals("Row filter exceeds maximum size of 20480 bytes",
                invalidMessage(RowFilter.newBuilder().setChain(wide).build()));
    }

    @Test
    void unknownFilterTypesAreUnimplemented() {
        RowFilter future = RowFilter.newBuilder().setUnknownFields(UnknownFieldSet.newBuilder()
                .addField(99, UnknownFieldSet.Field.newBuilder().addVarint(1).build()).build()).build();

        GcpException e = assertThrows(GcpException.class, () -> BigtableFilter.compile(future));

        assertEquals(Status.Code.UNIMPLEMENTED, e.getGrpcCode());
    }

    @Test
    void theReadLimitCountsEveryCopyAFilterReturns() {
        RowFilter passAll = RowFilter.newBuilder().setPassAllFilter(true).build();
        RowFilter doubling = interleave(passAll, passAll);
        RowFilter.Chain.Builder twentyDoublings = RowFilter.Chain.newBuilder();
        for (int i = 0; i < 20; i++) {
            twentyDoublings.addFilters(doubling);
        }
        RowFilter sink = RowFilter.newBuilder().setSink(true).build();
        RowFilter sinkingCopies = interleave(chain(doubling, doubling, sink), chain(doubling, doubling, sink));
        List<FilterCell> big = List.of(cell("a", "x", 1, "v".repeat(50 << 20)));

        long copiesOfRow = BigtableFilter.outputBytes(apply(RowFilter.newBuilder().setChain(twentyDoublings).build()));
        long sunkCopies = BigtableFilter.outputBytes(BigtableFilter.compile(sinkingCopies).apply(KEY, big));

        assertEquals(BigtableFilter.outputBytes(ROW) << 20, copiesOfRow);
        assertTrue(copiesOfRow > BigtableFilter.MAX_ROW_OUTPUT_BYTES);
        assertEquals(8 * BigtableFilter.outputBytes(big), sunkCopies);
        assertTrue(sunkCopies > BigtableFilter.MAX_ROW_OUTPUT_BYTES);
    }

    @Test
    void theCopyBoundFailsWithFlociGcpsOwnMessage() {
        RowFilter passAll = RowFilter.newBuilder().setPassAllFilter(true).build();
        RowFilter doubling = interleave(passAll, passAll);
        // Twenty-one doublings of the four cells of ROW would hold twice the 4194304 copies a filter may hold.
        RowFilter.Chain.Builder twentyOneDoublings = RowFilter.Chain.newBuilder();
        for (int i = 0; i < 21; i++) {
            twentyOneDoublings.addFilters(doubling);
        }

        GcpException tooManyCopies = assertThrows(GcpException.class,
                () -> apply(RowFilter.newBuilder().setChain(twentyOneDoublings).build()));

        assertEquals(Status.Code.FAILED_PRECONDITION, tooManyCopies.getGrpcCode());
        assertEquals("The Interleaves and sinks of the row filter hold more than 4194304 cells of row 'row-1', the most"
                + " floci-gcp allows", tooManyCopies.getMessage());
    }

    @Test
    void theReadLimitSeparatesTheRowsALiveBigtableReadAndRefused() {
        // A live Bigtable read values of 256 MiB - 1 KiB in three cells, and refused 256 MiB in four.
        ByteString ninetyMiB = ByteString.copyFrom(new byte[90 << 20]);
        List<FilterCell> read = List.of(new FilterCell("a", bytes("f0"), 1, ninetyMiB, List.of()),
                new FilterCell("a", bytes("f1"), 1, ninetyMiB, List.of()),
                new FilterCell("a", bytes("f2"), 1, ninetyMiB.substring(0, (76 << 20) - 1024), List.of()));
        List<FilterCell> refused = new ArrayList<>(read);
        refused.add(new FilterCell("a", bytes("f3"), 1, ninetyMiB.substring(0, 1024), List.of()));

        assertEquals(64 + 1 + 2 + 2, BigtableFilter.outputBytes(List.of(cell("a", "f0", 1, "vv"))));
        assertTrue(BigtableFilter.outputBytes(read) <= BigtableFilter.MAX_ROW_OUTPUT_BYTES);
        assertTrue(BigtableFilter.outputBytes(refused) > BigtableFilter.MAX_ROW_OUTPUT_BYTES);
    }

    @Test
    void theReadLimitCountsTheCellsAFilterReturnsNotThoseItCopiesOnTheWay() {
        RowFilter passAll = RowFilter.newBuilder().setPassAllFilter(true).build();
        RowFilter doubling = interleave(passAll, passAll);
        List<FilterCell> twoHundredMiB = mebibyteCells(200);
        List<FilterCell> overTheLimit = mebibyteCells(257);

        List<FilterCell> firstCopy = BigtableFilter.compile(chain(doubling,
                RowFilter.newBuilder().setCellsPerRowLimitFilter(1).build())).apply(KEY, twoHundredMiB);
        List<FilterCell> strippedCopies = BigtableFilter.compile(chain(doubling,
                RowFilter.newBuilder().setStripValueTransformer(true).build())).apply(KEY, twoHundredMiB);

        assertTrue(BigtableFilter.outputBytes(BigtableFilter.compile(passAll).apply(KEY, overTheLimit))
                > BigtableFilter.MAX_ROW_OUTPUT_BYTES);
        assertTrue(BigtableFilter.compile(passAll).matches(KEY, overTheLimit));
        assertEquals(BigtableFilter.outputBytes(twoHundredMiB.subList(0, 1)), BigtableFilter.outputBytes(firstCopy));
        assertEquals(400 * (64 + 1 + 1), BigtableFilter.outputBytes(strippedCopies));
    }

    @Test
    void interleavesAndSinksFailOnceTheyHoldTooManyCopiesWhateverTheFilterReturns() {
        RowFilter passAll = RowFilter.newBuilder().setPassAllFilter(true).build();
        RowFilter doubling = interleave(passAll, passAll);
        // Twenty doublings of the four cells of ROW hold 4194304 copies, as many as a filter may hold.
        RowFilter.Chain.Builder twentyDoublings = RowFilter.Chain.newBuilder();
        for (int i = 0; i < 20; i++) {
            twentyDoublings.addFilters(doubling);
        }
        RowFilter atTheBound = RowFilter.newBuilder().setChain(twentyDoublings).build();
        RowFilter sink = RowFilter.newBuilder().setSink(true).build();
        BigtableFilter doublingPastTheBound = BigtableFilter.compile(chain(atTheBound, doubling,
                RowFilter.newBuilder().setCellsPerRowLimitFilter(1).build()));
        BigtableFilter sinkingPastTheBound = BigtableFilter.compile(
                interleave(chain(atTheBound, sink), chain(atTheBound, sink)));

        assertTrue(BigtableFilter.compile(atTheBound).matches(KEY, ROW));
        assertEquals(Status.Code.FAILED_PRECONDITION, assertThrows(GcpException.class,
                () -> doublingPastTheBound.apply(KEY, ROW)).getGrpcCode());
        assertEquals(Status.Code.FAILED_PRECONDITION, assertThrows(GcpException.class,
                () -> doublingPastTheBound.matches(KEY, ROW)).getGrpcCode());
        assertEquals(Status.Code.FAILED_PRECONDITION, assertThrows(GcpException.class,
                () -> sinkingPastTheBound.matches(KEY, ROW)).getGrpcCode());
    }

    private static List<FilterCell> apply(RowFilter filter) {
        return BigtableFilter.compile(filter).apply(KEY, ROW);
    }

    private static RowFilter chain(RowFilter... filters) {
        return RowFilter.newBuilder().setChain(RowFilter.Chain.newBuilder().addAllFilters(List.of(filters))).build();
    }

    private static RowFilter interleave(RowFilter... filters) {
        return RowFilter.newBuilder().setInterleave(RowFilter.Interleave.newBuilder()
                .addAllFilters(List.of(filters))).build();
    }

    /** {@code count} cells of one column, in wire order, sharing one 1 MiB value. */
    private static List<FilterCell> mebibyteCells(int count) {
        ByteString value = ByteString.copyFrom(new byte[1 << 20]);
        return IntStream.range(0, count)
                .mapToObj(i -> new FilterCell("a", bytes("q"), count - i, value, List.of())).toList();
    }

    private static FilterCell cell(String family, String qualifier, long timestamp, String value) {
        return new FilterCell(family, bytes(qualifier), timestamp, bytes(value), List.of());
    }

    private static ByteString bytes(String s) {
        return ByteString.copyFrom(s, StandardCharsets.ISO_8859_1);
    }

    private static List<Long> timestamps(long... timestamps) {
        return Arrays.stream(timestamps).boxed().toList();
    }

    private static List<Long> timestamps(List<FilterCell> cells) {
        return cells.stream().map(FilterCell::timestamp).toList();
    }

    private static void assertInvalid(RowFilter filter) {
        invalidMessage(filter);
    }

    private static String invalidMessage(RowFilter filter) {
        GcpException e = assertThrows(GcpException.class, () -> BigtableFilter.compile(filter));
        assertEquals(Status.Code.INVALID_ARGUMENT, e.getGrpcCode());
        return e.getMessage();
    }
}
