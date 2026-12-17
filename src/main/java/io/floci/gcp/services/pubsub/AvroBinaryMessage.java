package io.floci.gcp.services.pubsub;

import io.floci.gcp.core.common.GcpException;
import org.apache.avro.Schema;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

/** Checks a message in the Avro binary encoding against a schema, with the texts Pub/Sub refuses one with. */
final class AvroBinaryMessage {

    private static final int FLOAT_BYTES = 4;
    private static final int DOUBLE_BYTES = 8;
    private static final int MOST_INT_BYTES = 5;
    private static final int MOST_LONG_BYTES = 10;
    // What Pub/Sub reports as needed when the data ends inside a number.
    private static final int INT_BYTES_NEEDED = 5;
    private static final int LONG_BYTES_NEEDED = 9;
    // A schema that calls itself can nest without end, and records can hold many values that take no bytes.
    private static final int MOST_DEPTH = 1_000;
    private static final long VALUES_FOR_NO_DATA = 1_000_000;
    private static final long VALUES_PER_BYTE = 100;

    private final byte[] data;
    private final long mostValues;
    private int position;
    private long values;

    private AvroBinaryMessage(byte[] data) {
        this.data = data;
        this.mostValues = VALUES_FOR_NO_DATA + VALUES_PER_BYTE * data.length;
    }

    static void validate(Schema schema, byte[] data) {
        AvroBinaryMessage message = new AvroBinaryMessage(data);
        message.read(schema, 0);
        if (message.position < data.length) {
            throw AvroMessages.refused("Too much data to parse for schema.");
        }
    }

    private void read(Schema schema, int depth) {
        if (depth > MOST_DEPTH) {
            throw AvroMessages.refused("The message nests deeper than " + MOST_DEPTH + " levels");
        }
        if (++values > mostValues) {
            throw AvroMessages.refused("The message has more than " + mostValues + " values");
        }
        switch (schema.getType()) {
            case NULL -> { }
            case BOOLEAN -> {
                require(1, "bool");
                int value = data[position++] & 0xFF;
                if (value != 0 && value != 1) {
                    throw AvroMessages.refused("Invalid boolean value: " + value);
                }
            }
            case INT -> readInt();
            case LONG -> readLong();
            case FLOAT -> readFloating(FLOAT_BYTES, "float");
            case DOUBLE -> readFloating(DOUBLE_BYTES, "double");
            case BYTES -> skip(readLength(), "bytes");
            case STRING -> readString();
            case FIXED -> skip(schema.getFixedSize(), "fixed");
            case ENUM -> {
                int index = readInt();
                if (index < 0) {
                    throw AvroMessages.refused("Invalid length: " + index);
                }
                if (index >= schema.getEnumSymbols().size() && schema.getEnumDefault() == null) {
                    throw AvroMessages.refused("Invalid enum index without default value for "
                            + schema.getName() + ": " + index);
                }
            }
            case ARRAY -> readBlocks(() -> {
                int start = position;
                read(schema.getElementType(), depth + 1);
                if (position == start) {
                    throw AvroMessages.refused("Parsing array entry failed to consume any data.");
                }
            });
            case MAP -> readBlocks(() -> {
                readString();
                read(schema.getValueType(), depth + 1);
            });
            case RECORD -> {
                for (Schema.Field field : schema.getFields()) {
                    read(field.schema(), depth + 1);
                }
            }
            case UNION -> {
                List<Schema> branches = schema.getTypes();
                long index = readLong();
                if (index < 0 || index >= branches.size()) {
                    throw AvroMessages.refused("Got invalid index for union of size " + branches.size() + ": " + index);
                }
                read(branches.get((int) index), depth + 1);
            }
        }
    }

    private void readBlocks(Runnable item) {
        long count = readLong();
        while (count != 0) {
            if (count < 0) {
                if (count == Long.MIN_VALUE) {
                    throw AvroMessages.refused("Minimum long is not a valid block size.");
                }
                // A negative count is followed by the size of the block in bytes, which Pub/Sub does not check.
                count = -count;
                readLong();
            }
            for (long read = 0; read < count; read++) {
                item.run();
            }
            count = readLong();
        }
    }

    private void readString() {
        int length = readLength();
        try {
            StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(data, position, length));
        } catch (CharacterCodingException e) {
            throw AvroMessages.refused("Invalid UTF-8 data in string field: "
                    + Base64.getEncoder().encodeToString(Arrays.copyOfRange(data, position, position + length)));
        }
        position += length;
    }

    private int readLength() {
        long length = readLong();
        if (length < 0) {
            throw AvroMessages.refused("Invalid length: " + length);
        }
        if (length > data.length - position) {
            throw ranOut("bytes", length);
        }
        return (int) length;
    }

    private int readInt() {
        long value = readVarint(MOST_INT_BYTES, "int", INT_BYTES_NEEDED);
        if (value >>> Integer.SIZE != 0) {
            position = data.length;
            throw ranOut("int", INT_BYTES_NEEDED);
        }
        return (int) ((value >>> 1) ^ -(value & 1));
    }

    private long readLong() {
        long value = readVarint(MOST_LONG_BYTES, "long", LONG_BYTES_NEEDED);
        return (value >>> 1) ^ -(value & 1);
    }

    private long readVarint(int mostBytes, String kind, int needed) {
        long value = 0;
        for (int read = 0; read < mostBytes; read++) {
            if (position >= data.length) {
                throw ranOut(kind, needed);
            }
            byte next = data[position++];
            value |= (long) (next & 0x7F) << (7 * read);
            if (next >= 0) {
                return value;
            }
        }
        position = data.length;
        throw ranOut(kind, needed);
    }

    private void skip(int length, String kind) {
        require(length, kind);
        position += length;
    }

    /** Pub/Sub reports no bytes as available when a float or a double is cut short. */
    private void readFloating(int length, String kind) {
        if (length > data.length - position) {
            position = data.length;
            throw ranOut(kind, length);
        }
        position += length;
    }

    private void require(int length, String kind) {
        if (length > data.length - position) {
            throw ranOut(kind, length);
        }
    }

    private GcpException ranOut(String kind, long needed) {
        return AvroMessages.refused("Ran out of data while parsing " + kind + ", needed bytes: " + needed
                + ", available bytes: " + (data.length - position));
    }
}
