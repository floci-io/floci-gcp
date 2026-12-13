package io.floci.gcp.services.bigtable;

import com.google.bigtable.admin.v2.ColumnFamily;
import com.google.bigtable.admin.v2.Type;
import com.google.bigtable.v2.Value;
import com.google.protobuf.ByteString;

import java.nio.ByteBuffer;

/**
 * The aggregate of a column family whose {@code value_type} is an Int64 {@code Sum}, {@code Min} or {@code Max}. A
 * cell of such a family holds the aggregate's state as a 64-bit big-endian integer: {@code AddToCell} and
 * {@code MergeToCell} combine their input into the cell at their timestamp, or create it.
 */
enum BigtableAggregate {
    SUM {
        @Override
        long combine(long state, long input) {
            return state + input;
        }
    },
    MIN {
        @Override
        long combine(long state, long input) {
            return Math.min(state, input);
        }
    },
    MAX {
        @Override
        long combine(long state, long input) {
            return Math.max(state, input);
        }
    };

    abstract long combine(long state, long input);

    /** The family's aggregate, or null for a family of raw values. */
    static BigtableAggregate of(ColumnFamily family) {
        if (family == null || !family.hasValueType()) {
            return null;
        }
        return switch (family.getValueType().getAggregateType().getAggregatorCase()) {
            case SUM -> SUM;
            case MIN -> MIN;
            case MAX -> MAX;
            case HLLPP_UNIQUE_COUNT, AGGREGATOR_NOT_SET -> throw new IllegalStateException(
                    "Unchecked value_type " + family.getValueType());
        };
    }

    /**
     * Checks a requested {@code value_type} and returns it as stored, with the output-only {@code state_type}: the
     * proto supports only aggregates for now, and floci only Int64 {@code Sum}, {@code Min} and {@code Max}.
     */
    static Type valueType(Type requested) {
        if (requested.getKindCase() != Type.KindCase.AGGREGATE_TYPE) {
            throw BigtableErrors.invalidArgument("Only aggregate value types are supported for column families, not "
                    + requested.getKindCase());
        }
        Type.Aggregate aggregate = requested.getAggregateType();
        switch (aggregate.getAggregatorCase()) {
            case SUM, MIN, MAX -> {
            }
            case HLLPP_UNIQUE_COUNT -> throw BigtableErrors.unimplemented(
                    "HyperLogLogPlusPlusUniqueCount aggregates are not supported");
            case AGGREGATOR_NOT_SET -> throw BigtableErrors.invalidArgument("Aggregate type sets no aggregator");
        }
        Type input = aggregate.getInputType();
        if (input.getKindCase() != Type.KindCase.INT64_TYPE
                || input.getInt64Type().getEncoding().getEncodingCase()
                        == Type.Int64.Encoding.EncodingCase.ORDERED_CODE_BYTES) {
            throw BigtableErrors.invalidArgument(aggregate.getAggregatorCase()
                    + " aggregates need an Int64 input type with big-endian bytes encoding");
        }
        // "state_type ... will always specify a full encoding", also when the input leaves it to the default.
        Type state = input.getInt64Type().hasEncoding() ? input : input.toBuilder().setInt64Type(input.getInt64Type()
                .toBuilder().setEncoding(Type.Int64.Encoding.newBuilder()
                        .setBigEndianBytes(Type.Int64.Encoding.BigEndianBytes.getDefaultInstance()))).build();
        return requested.toBuilder().setAggregateType(aggregate.toBuilder().setStateType(state)).build();
    }

    /** The state after combining {@code input} into {@code current}, a cell's value or null when it has none. */
    ByteString add(ByteString current, long input) {
        long state = current == null ? input : combine(decode(current), input);
        return ByteString.copyFrom(ByteBuffer.allocate(Long.BYTES).putLong(state).array());
    }

    /**
     * The input an {@code AddToCell} or {@code MergeToCell} carries, already checked by {@link #checkInput}: an
     * Int64 state merges like an input.
     */
    static long input(Value value) {
        return value.getKindCase() == Value.KindCase.INT_VALUE ? value.getIntValue() : decode(value.getRawValue());
    }

    /**
     * Checks the input of an {@code AddToCell} ({@code merge} false) or a {@code MergeToCell}, which may be
     * {@code NULL}: "Merging {@code NULL} is allowed, but has no effect."
     */
    static void checkInput(Value value, boolean merge) {
        boolean valid = switch (value.getKindCase()) {
            case INT_VALUE -> true;
            case RAW_VALUE -> merge && value.getRawValue().size() == Long.BYTES;
            case KIND_NOT_SET -> merge;
            default -> false;
        };
        if (!valid) {
            throw BigtableErrors.invalidArgument((merge ? "MergeToCell" : "AddToCell") + " input must be an "
                    + (merge ? "int_value or an 8-byte raw_value" : "int_value") + " for an Int64 aggregate");
        }
    }

    private static long decode(ByteString value) {
        if (value.size() != Long.BYTES) {
            throw BigtableErrors.failedPrecondition("An Int64 aggregate cell holds " + value.size()
                    + " bytes instead of 8");
        }
        return value.asReadOnlyByteBuffer().getLong();
    }
}
