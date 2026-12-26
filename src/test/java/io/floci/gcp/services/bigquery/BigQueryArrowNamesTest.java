package io.floci.gcp.services.bigquery;

import com.google.flatbuffers.FlatBufferBuilder;
import io.floci.gcp.services.bigquery.model.TableFieldSchema;
import org.apache.arrow.flatbuf.Field;
import org.apache.arrow.flatbuf.Message;
import org.apache.arrow.flatbuf.MessageHeader;
import org.apache.arrow.flatbuf.MetadataVersion;
import org.apache.arrow.flatbuf.Schema;
import org.apache.arrow.flatbuf.Struct_;
import org.apache.arrow.flatbuf.Type;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

class BigQueryArrowNamesTest {

    @Test
    void renamesStructFieldsByPosition() {
        byte[] renamed = BigQueryArrowNames.rename(schemaMessage(), List.of(
                column("s", column("a"), column("_field_2")),
                column("r", column("_field_10000"))));

        Schema schema = schema(renamed);
        assertEquals("s", schema.fields(0).name());
        assertEquals("a", schema.fields(0).children(0).name());
        assertEquals("_field_2", schema.fields(0).children(1).name());
        assertEquals("_field_10000", schema.fields(1).children(0).children(0).name());
    }

    @Test
    void matchingNamesLeaveTheMessageAsItIs() {
        byte[] message = schemaMessage();

        assertSame(message, BigQueryArrowNames.rename(message, List.of(
                column("s", column("a"), column("_field_5")),
                column("r", column("_field_")))));
    }

    private static TableFieldSchema column(String name, TableFieldSchema... children) {
        TableFieldSchema column = new TableFieldSchema();
        column.setName(name);
        if (children.length > 0) {
            column.setFields(List.of(children));
        }
        return column;
    }

    private static Schema schema(byte[] message) {
        ByteBuffer buffer = ByteBuffer.wrap(message).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer metadata = ByteBuffer.wrap(message, 8, buffer.getInt(4)).slice().order(ByteOrder.LITTLE_ENDIAN);
        return (Schema) Message.getRootAsMessage(metadata).header(new Schema());
    }

    /** {@code s STRUCT<a, _field_5>} and {@code r ARRAY<STRUCT<_field_>>}. */
    private static byte[] schemaMessage() {
        FlatBufferBuilder builder = new FlatBufferBuilder();
        int struct = field(builder, "s", Type.Struct_,
                field(builder, "a", Type.Int), field(builder, "_field_5", Type.Int));
        int repeated = field(builder, "r", Type.List,
                field(builder, "item", Type.Struct_, field(builder, "_field_", Type.Int)));
        int fields = Schema.createFieldsVector(builder, new int[] {struct, repeated});
        Schema.startSchema(builder);
        Schema.addFields(builder, fields);
        int schema = Schema.endSchema(builder);
        builder.finish(Message.createMessage(builder, MetadataVersion.V5, MessageHeader.Schema, schema, 0, 0));
        byte[] metadata = builder.sizedByteArray();
        int length = (metadata.length + 7) / 8 * 8;
        ByteBuffer message = ByteBuffer.allocate(8 + length).order(ByteOrder.LITTLE_ENDIAN);
        message.putInt(-1).putInt(length).put(metadata);
        return message.array();
    }

    private static int field(FlatBufferBuilder builder, String name, byte type, int... children) {
        int nameOffset = builder.createString(name);
        int childrenOffset = Field.createChildrenVector(builder, children);
        Struct_.startStruct_(builder);
        int typeOffset = Struct_.endStruct_(builder);
        Field.startField(builder);
        Field.addName(builder, nameOffset);
        Field.addTypeType(builder, type);
        Field.addType(builder, typeOffset);
        Field.addChildren(builder, childrenOffset);
        return Field.endField(builder);
    }
}
