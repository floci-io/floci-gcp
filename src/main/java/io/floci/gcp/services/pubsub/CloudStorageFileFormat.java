package io.floci.gcp.services.pubsub;

import io.floci.core.json.CoreJackson;
import io.floci.gcp.services.pubsub.model.StoredMessage;
import org.apache.avro.io.BinaryEncoder;
import org.apache.avro.io.EncoderFactory;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/**
 * The format of a file that a Cloud Storage subscription writes: the data of each message as a line of text, or an Avro
 * object container file with a block for each message. The bytes are those that Pub/Sub writes.
 *
 * @param schema the Avro schema of the file as JSON, or null for text
 * @param topicSchema whether the data of a message is a record of the schema of its topic
 * @param metadata whether each record has the metadata of its message
 */
record CloudStorageFileFormat(String schema, boolean topicSchema, boolean metadata) {

    static final CloudStorageFileFormat TEXT = new CloudStorageFileFormat(null, false, false);
    static final CloudStorageFileFormat AVRO = new CloudStorageFileFormat("""
            {
              "type": "record",
              "namespace": "com.google.pubsub",
              "name": "PubsubMessage",
              "fields": [
                {
                  "name": "data",
                  "type": "bytes"
                }
              ]
            }""", false, false);
    static final CloudStorageFileFormat AVRO_WITH_METADATA = new CloudStorageFileFormat("""
            {
              "type": "record",
              "namespace": "com.google.pubsub",
              "name": "PubsubMessageWithMetadata",
              "fields": [
                {
                  "name": "subscription_name",
                  "type": "string"
                },
                {
                  "name": "message_id",
                  "type": "string"
                },
                {
                  "name": "publish_time",
                  "type": {
                    "type": "long",
                    "logicalType": "timestamp-micros"
                  }
                },
                {
                  "name": "attributes",
                  "type": {
                    "type": "map",
                    "values": "string"
                  }
                },
                {
                  "name": "data",
                  "type": "bytes"
                }
              ]
            }""", false, true);

    private static final byte[] MAGIC = {'O', 'b', 'j', 1};
    private static final int SYNC_BYTES = 16;
    private static final String ORDERING_KEY = "ordering_key";
    private static final List<Map<String, Object>> METADATA_FIELDS = List.of(
            Map.of("name", "subscription_name", "type", "string"),
            Map.of("name", "message_id", "type", "string"),
            Map.of("name", "publish_time", "type", Map.of("type", "long", "logicalType", "timestamp-micros")),
            Map.of("name", "attributes", "type", Map.of("type", "map", "values", "string")));
    private static final ObjectMapper SORTED_JSON = CoreJackson.jsonMapperBuilder()
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).build();

    /** The format for messages of a topic schema. With metadata it must be a record without the metadata names. */
    static CloudStorageFileFormat ofTopicSchema(String definition, boolean metadata) {
        if (!metadata) {
            return new CloudStorageFileFormat(definition, true, false);
        }
        Map<String, Object> schema = SORTED_JSON.readValue(definition, new TypeReference<Map<String, Object>>() {});
        List<Object> fields = new ArrayList<>((List<?>) schema.get("fields"));
        fields.addAll(METADATA_FIELDS);
        schema.put("fields", fields);
        return new CloudStorageFileFormat(SORTED_JSON.writeValueAsString(schema), true, true);
    }

    /** The bytes of a file without messages. */
    long headerSize() {
        CountingStream counted = new CountingStream();
        writeHeader(counted, new byte[SYNC_BYTES]);
        return counted.bytes;
    }

    /** The bytes that a message adds to a file. */
    long sizeOf(StoredMessage message, String subscriptionId) {
        CountingStream counted = new CountingStream();
        if (schema == null) {
            writeLine(counted, message);
            return counted.bytes;
        }
        writeRecord(counted, message, subscriptionId);
        long record = counted.bytes;
        writeBlockStart(counted, record);
        return counted.bytes + SYNC_BYTES;
    }

    /** The file with these messages. */
    byte[] write(List<StoredMessage> messages, String subscriptionId) {
        byte[] sync = new byte[SYNC_BYTES];
        ThreadLocalRandom.current().nextBytes(sync);
        ByteArrayOutputStream file = new ByteArrayOutputStream();
        writeHeader(file, sync);
        for (StoredMessage message : messages) {
            if (schema == null) {
                writeLine(file, message);
                continue;
            }
            ByteArrayOutputStream record = new ByteArrayOutputStream();
            writeRecord(record, message, subscriptionId);
            writeBlockStart(file, record.size());
            file.writeBytes(record.toByteArray());
            file.writeBytes(sync);
        }
        return file.toByteArray();
    }

    private void writeHeader(OutputStream out, byte[] sync) {
        if (schema == null) {
            return;
        }
        encode(out, avro -> {
            avro.writeFixed(MAGIC);
            avro.writeMapStart();
            avro.setItemCount(1);
            avro.startItem();
            avro.writeString("avro.schema");
            avro.writeBytes(schema.getBytes(StandardCharsets.UTF_8));
            avro.writeMapEnd();
            avro.writeFixed(sync);
        });
    }

    private static void writeBlockStart(OutputStream out, long recordBytes) {
        encode(out, avro -> {
            avro.writeLong(1);
            avro.writeLong(recordBytes);
        });
    }

    private static void writeLine(OutputStream out, StoredMessage message) {
        try {
            out.write(data(message));
            out.write('\n');
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void writeRecord(OutputStream out, StoredMessage message, String subscriptionId) {
        encode(out, avro -> {
            if (topicSchema) {
                avro.writeFixed(data(message));
            }
            if (metadata) {
                writeMetadata(avro, message, subscriptionId);
            }
            if (!topicSchema) {
                avro.writeBytes(data(message));
            }
        });
    }

    private static void writeMetadata(BinaryEncoder avro, StoredMessage message, String subscriptionId)
            throws IOException {
        avro.writeString(subscriptionId);
        avro.writeString(message.getMessageId());
        Instant published = Instant.parse(message.getPublishTime());
        avro.writeLong(published.getEpochSecond() * 1_000_000 + published.getNano() / 1_000);
        Map<String, String> attributes =
                new HashMap<>(message.getAttributes() == null ? Map.of() : message.getAttributes());
        if (message.getOrderingKey() != null) {
            attributes.put(ORDERING_KEY, message.getOrderingKey());
        }
        avro.writeMapStart();
        avro.setItemCount(attributes.size());
        for (Map.Entry<String, String> attribute : attributes.entrySet()) {
            avro.startItem();
            avro.writeString(attribute.getKey());
            avro.writeString(attribute.getValue());
        }
        avro.writeMapEnd();
    }

    private static byte[] data(StoredMessage message) {
        return message.getData() == null ? new byte[0] : message.getData();
    }

    private static void encode(OutputStream out, Encoding encoding) {
        // A direct encoder keeps nothing back, so what follows it in the stream stays in order.
        BinaryEncoder avro = EncoderFactory.get().directBinaryEncoder(out, null);
        try {
            encoding.write(avro);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private interface Encoding {
        void write(BinaryEncoder avro) throws IOException;
    }

    private static final class CountingStream extends OutputStream {
        long bytes;

        @Override
        public void write(int value) {
            bytes++;
        }

        @Override
        public void write(byte[] data, int offset, int length) {
            bytes += length;
        }
    }
}
