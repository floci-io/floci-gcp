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
        if (family == null || family.getValueType().getKindCase() != Type.KindCase.AGGREGATE_TYPE) {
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
     * Checks a requested {@code value_type} and returns it as stored, with the output-only {@code state_type}:
     * floci supports only Int64 {@code Sum}, {@code Min} and {@code Max} aggregates.
     */
    static Type valueType(Type requested) {
        switch (requested.getKindCase()) {
            case AGGREGATE_TYPE -> {
            }
            case KIND_NOT_SET -> throw BigtableErrors.invalidArgument("value_type sets no type");
            // Bigtable supports String families, floci-gcp does not.
            case STRING_TYPE -> throw BigtableErrors.unimplemented(
                    "Column families with a value_type of STRING_TYPE are not supported, only Int64 aggregates");
            default -> throw BigtableErrors.unimplemented(
                    "Error in field 'value_type' : Only Aggregate type and String type are supported");
        }
        Type.Aggregate aggregate = requested.getAggregateType();
        String name = switch (aggregate.getAggregatorCase()) {
            case SUM -> "Sum";
            case MIN -> "Min";
            case MAX -> "Max";
            case HLLPP_UNIQUE_COUNT -> "HLL";
            case AGGREGATOR_NOT_SET -> throw BigtableErrors.invalidArgument("Aggregate type sets no aggregator");
        };
        Type input = aggregate.getInputType();
        if (input.getKindCase() != Type.KindCase.INT64_TYPE) {
            throw BigtableErrors.invalidArgument(
                    "Error in field 'value_type' : `Aggregate." + name + "` only supports `input_type=Int64`");
        }
        if (aggregate.getAggregatorCase() == Type.Aggregate.AggregatorCase.HLLPP_UNIQUE_COUNT) {
            throw BigtableErrors.unimplemented("HyperLogLogPlusPlusUniqueCount aggregates are not supported");
        }
        if (input.getInt64Type().getEncoding().getEncodingCase()
                != Type.Int64.Encoding.EncodingCase.BIG_ENDIAN_BYTES) {
            throw BigtableErrors.invalidArgument("Error in field 'value_type' : Error in field 'input_type' : "
                    + "Error in field 'encoding' : INT64 aggregate type must use big endian bytes encoding");
        }
        return requested.toBuilder().setAggregateType(aggregate.toBuilder().setStateType(input)).build();
    }

    /** The state after combining {@code input} into {@code current}, a cell's value or null when it has none. */
    ByteString add(ByteString current, long input) {
        long state = current == null ? input : combine(decode(current), input);
        return ByteString.copyFrom(ByteBuffer.allocate(Long.BYTES).putLong(state).array());
    }

    /**
     * The input an {@code AddToCell} or {@code MergeToCell} carries, already checked by {@link #checkInput}: an
     * Int64 state merges like an input. An {@code AddToCell} without a value adds 0, as on Bigtable.
     */
    static long input(Value value) {
        return switch (value.getKindCase()) {
            case BYTES_VALUE -> decode(value.getBytesValue());
            default -> value.getIntValue();
        };
    }

    /**
     * Whether a {@code MergeToCell} input is {@code NULL}: "Merging {@code NULL} is allowed, but has no effect."
     * Bigtable treats an empty {@code bytes_value} so too.
     */
    static boolean isNullState(Value value) {
        return value.getKindCase() == Value.KindCase.KIND_NOT_SET
                || value.getKindCase() == Value.KindCase.BYTES_VALUE && value.getBytesValue().isEmpty();
    }

    /** Whether a checked, non-{@code NULL} {@code MergeToCell} input is not an Int64 state. */
    static boolean isMalformedState(Value value) {
        return !isNullState(value) && value.getBytesValue().size() != Long.BYTES;
    }

    /**
     * Checks the input of an {@code AddToCell} ({@code merge} false), an {@code int_value} of an optional Int64
     * {@code type}, or of a {@code MergeToCell}, a {@code bytes_value} of an optional Bytes {@code type}. Either
     * may have no value.
     */
    static void checkInput(Value value, boolean merge) {
        Value.KindCase expected = merge ? Value.KindCase.BYTES_VALUE : Value.KindCase.INT_VALUE;
        if (value.getKindCase() != Value.KindCase.KIND_NOT_SET && value.getKindCase() != expected) {
            throw BigtableErrors.invalidArgument("Error in field 'input' : must use `"
                    + (merge ? "bytes_value" : "int_value") + "`");
        }
        if (value.hasType() && !(merge ? value.getType().hasBytesType() : value.getType().hasInt64Type())) {
            throw BigtableErrors.invalidArgument("Error in field 'input' : only the `"
                    + (merge ? "Bytes" : "Int64") + "` type is supported");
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
