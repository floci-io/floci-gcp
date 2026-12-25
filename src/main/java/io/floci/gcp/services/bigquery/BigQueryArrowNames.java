package io.floci.gcp.services.bigquery;

import io.floci.gcp.services.bigquery.model.TableFieldSchema;
import org.apache.arrow.flatbuf.Type;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Renames STRUCT fields in an encapsulated Arrow IPC schema message. A flatbuffers string is reached
 * through a forward offset, so each new name is appended to the metadata and the field repointed at
 * it, leaving the types as they were written.
 */
final class BigQueryArrowNames {

    private static final int CONTINUATION = -1;
    private static final int MESSAGE_HEADER = 2;
    private static final int SCHEMA_FIELDS = 1;
    private static final int FIELD_NAME = 0;
    private static final int FIELD_TYPE_TYPE = 2;
    private static final int FIELD_CHILDREN = 5;

    private BigQueryArrowNames() {
    }

    private record Rename(int slot, String name) {
    }

    /**
     * {@code message} with the STRUCT fields named as in {@code fields}, matched by position. The
     * same array comes back when every name already matches.
     */
    static byte[] rename(byte[] message, List<TableFieldSchema> fields) {
        ByteBuffer input = ByteBuffer.wrap(message).order(ByteOrder.LITTLE_ENDIAN);
        int prefix = input.getInt(0) == CONTINUATION ? 8 : 4;
        int length = input.getInt(prefix - 4);
        ByteBuffer metadata = ByteBuffer.wrap(message, prefix, length).slice().order(ByteOrder.LITTLE_ENDIAN);
        int schema = indirect(metadata, slot(metadata, indirect(metadata, 0), MESSAGE_HEADER));
        List<Rename> renames = new ArrayList<>();
        int vector = indirect(metadata, slot(metadata, schema, SCHEMA_FIELDS));
        for (int i = 0; i < Math.min(metadata.getInt(vector), fields.size()); i++) {
            collect(metadata, element(metadata, vector, i), fields.get(i), renames);
        }
        if (renames.isEmpty()) {
            return message;
        }
        return rewrite(message, prefix, length, renames);
    }

    private static void collect(ByteBuffer metadata, int field, TableFieldSchema schema, List<Rename> renames) {
        List<TableFieldSchema> children = schema.getFields();
        if (children == null || children.isEmpty()) {
            return;
        }
        int struct = field;
        int typeSlot = slot(metadata, struct, FIELD_TYPE_TYPE);
        if (typeSlot != 0 && metadata.get(typeSlot) != Type.Struct_) {
            struct = element(metadata, indirect(metadata, slot(metadata, struct, FIELD_CHILDREN)), 0);
        }
        int vector = indirect(metadata, slot(metadata, struct, FIELD_CHILDREN));
        for (int i = 0; i < Math.min(metadata.getInt(vector), children.size()); i++) {
            int child = element(metadata, vector, i);
            int nameSlot = slot(metadata, child, FIELD_NAME);
            String name = children.get(i).getName();
            if (!name.equals(string(metadata, indirect(metadata, nameSlot)))) {
                renames.add(new Rename(nameSlot, name));
            }
            collect(metadata, child, children.get(i), renames);
        }
    }

    private static byte[] rewrite(byte[] message, int prefix, int length, List<Rename> renames) {
        ByteArrayOutputStream appended = new ByteArrayOutputStream();
        int[] positions = new int[renames.size()];
        int base = align(length, 4);
        appended.writeBytes(new byte[base - length]);
        for (int i = 0; i < renames.size(); i++) {
            byte[] name = renames.get(i).name().getBytes(StandardCharsets.UTF_8);
            positions[i] = length + appended.size();
            appended.writeBytes(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(name.length).array());
            appended.writeBytes(name);
            appended.writeBytes(new byte[align(name.length + 1, 4) - name.length]);
        }
        int newLength = align(length + appended.size(), 8);
        ByteBuffer output = ByteBuffer.allocate(message.length + newLength - length).order(ByteOrder.LITTLE_ENDIAN);
        output.put(message, 0, prefix + length).put(appended.toByteArray());
        output.position(prefix + newLength);
        output.put(message, prefix + length, message.length - prefix - length);
        output.putInt(prefix - 4, newLength);
        for (int i = 0; i < renames.size(); i++) {
            int slot = renames.get(i).slot();
            output.putInt(prefix + slot, positions[i] - slot);
        }
        return output.array();
    }

    /** The position of field {@code id} in the table at {@code table}, or 0 when it is absent. */
    private static int slot(ByteBuffer metadata, int table, int id) {
        int vtable = table - metadata.getInt(table);
        int entry = 4 + 2 * id;
        if (entry >= metadata.getShort(vtable)) {
            return 0;
        }
        int offset = metadata.getShort(vtable + entry);
        return offset == 0 ? 0 : table + offset;
    }

    private static int indirect(ByteBuffer metadata, int position) {
        return position + metadata.getInt(position);
    }

    private static int element(ByteBuffer metadata, int vector, int index) {
        return indirect(metadata, vector + 4 + 4 * index);
    }

    private static String string(ByteBuffer metadata, int position) {
        byte[] bytes = new byte[metadata.getInt(position)];
        metadata.get(position + 4, bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static int align(int value, int alignment) {
        return (value + alignment - 1) / alignment * alignment;
    }
}
