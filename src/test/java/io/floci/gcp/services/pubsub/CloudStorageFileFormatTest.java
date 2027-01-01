package io.floci.gcp.services.pubsub;

import io.floci.gcp.services.pubsub.model.StoredMessage;
import org.apache.avro.file.DataFileReader;
import org.apache.avro.file.SeekableByteArrayInput;
import org.apache.avro.generic.GenericDatumReader;
import org.apache.avro.generic.GenericRecord;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

// The expected files are those that real Pub/Sub wrote, apart from the random sync marker.
class CloudStorageFileFormatTest {

    private static final String SYNC = "................";
    private static final String STATE = "{\"type\": \"record\", \"name\": \"State\", \"doc\": \"a state\","
            + " \"fields\": [{\"name\": \"name\", \"type\": \"string\"}]}";

    @Test
    void textHasTheDataOfEachMessageAsALine() {
        List<StoredMessage> messages = List.of(message("one", null, Map.of("a", "1")), message("two\nlines", null, null),
                message("", null, null), message("\u00ff\u0000raw", null, null));

        assertEquals("one\ntwo\nlines\n\n\u00ff\u0000raw\n", file(CloudStorageFileFormat.TEXT, messages));
    }

    @Test
    void avroWithoutMetadataHasTheData() {
        assertEquals("Obj\u0001\u0002\u0016avro.schema\u00c0\u0002{\n  \"type\": \"record\",\n"
                        + "  \"namespace\": \"com.google.pubsub\",\n  \"name\": \"PubsubMessage\",\n  \"fields\": [\n"
                        + "    {\n      \"name\": \"data\",\n      \"type\": \"bytes\"\n    }\n  ]\n}\u0000" + SYNC
                        + "\u0002\u0008\u0006one" + SYNC + "\u0002\u0014\u0012two\nlines" + SYNC
                        + "\u0002\u0002\u0000" + SYNC,
                file(CloudStorageFileFormat.AVRO, List.of(message("one", "key", Map.of("a", "1")),
                        message("two\nlines", null, null), message("", null, null))));
    }

    @Test
    void metadataComesBeforeTheDataAndHasTheOrderingKeyAmongTheAttributes() {
        StoredMessage message = message("plain", "key1", null);

        String file = file(CloudStorageFileFormat.AVRO_WITH_METADATA, List.of(message));

        assertEquals("Obj\u0001\u0002\u0016avro.schema\u00d6\u0008", file.substring(0, 19));
        assertEquals("\u0000" + SYNC + "\u0002r\u0008sub1\"24193835598056562"
                        + "\u00e0\u00f1\u0085\u00a3\u00d8\u0080\u00b2\u0006"
                        + "\u0002\u0018ordering_key\u0008key1\u0000\nplain" + SYNC,
                file.substring(file.lastIndexOf('}') + 1));
    }

    @Test
    void topicSchemaKeepsItsTextAndTheDataIsTheRecord() {
        assertEquals("Obj\u0001\u0002\u0016avro.schema\u00ca\u0001" + STATE + "\u0000" + SYNC
                        + "\u0002\n\u0008Ohio" + SYNC,
                file(CloudStorageFileFormat.ofTopicSchema(STATE, false), List.of(message("\u0008Ohio", null, null))));
    }

    @Test
    void topicSchemaWithMetadataHasTheMetadataAfterTheRecord() {
        String file = file(CloudStorageFileFormat.ofTopicSchema(STATE, true),
                List.of(message("\u0008Ohio", null, Map.of("k", "v"))));

        assertEquals("Obj\u0001\u0002\u0016avro.schema\u00f8\u0004{\"doc\":\"a state\",\"fields\":[{\"name\":\"name\","
                        + "\"type\":\"string\"},{\"name\":\"subscription_name\",\"type\":\"string\"},"
                        + "{\"name\":\"message_id\",\"type\":\"string\"},{\"name\":\"publish_time\",\"type\":"
                        + "{\"logicalType\":\"timestamp-micros\",\"type\":\"long\"}},{\"name\":\"attributes\",\"type\":"
                        + "{\"type\":\"map\",\"values\":\"string\"}}],\"name\":\"State\",\"type\":\"record\"}\u0000" + SYNC
                        + "\u0002T\u0008Ohio\u0008sub1\"24193835598056562\u00e0\u00f1\u0085\u00a3\u00d8\u0080\u00b2\u0006"
                        + "\u0002\u0002k\u0002v\u0000" + SYNC,
                file);
    }

    @Test
    void sizeIsThatOfTheWrittenFile() {
        List<StoredMessage> messages = List.of(message("a".repeat(200), "key", Map.of("k", "v")),
                message("\u0008Ohio", null, null), message("", null, Map.of("\u00e9", "\u65e5\u672c")));

        for (CloudStorageFileFormat format : List.of(CloudStorageFileFormat.TEXT, CloudStorageFileFormat.AVRO,
                CloudStorageFileFormat.AVRO_WITH_METADATA, CloudStorageFileFormat.ofTopicSchema(STATE, true))) {
            long size = format.headerSize()
                    + messages.stream().mapToLong(message -> format.sizeOf(message, "sub1")).sum();
            assertEquals(format.write(messages, "sub1").length, size, format.toString());
        }
    }

    @Test
    void avroLibraryReadsTheFiles() throws IOException {
        byte[] file = CloudStorageFileFormat.ofTopicSchema(STATE, true).write(List.of(
                message("\u0008Ohio", null, Map.of("k", "v")), message("\u0008Iowa", null, null)), "sub1");

        try (DataFileReader<GenericRecord> reader =
                new DataFileReader<>(new SeekableByteArrayInput(file), new GenericDatumReader<>())) {
            GenericRecord first = reader.next();
            assertEquals("Ohio", first.get("name").toString());
            assertEquals("sub1", first.get("subscription_name").toString());
            assertEquals("{k=v}", first.get("attributes").toString());
            assertEquals("Iowa", reader.next().get("name").toString());
            assertFalse(reader.hasNext());
        }
    }

    private static String file(CloudStorageFileFormat format, List<StoredMessage> messages) {
        byte[] file = format.write(messages, "sub1");
        if (format.schema() != null) {
            byte[] sync = Arrays.copyOfRange(file, file.length - 16, file.length);
            int headerEnd = Math.toIntExact(format.headerSize());
            assertArrayEquals(sync, Arrays.copyOfRange(file, headerEnd - 16, headerEnd));
            return latin1(file).replace(latin1(sync), SYNC);
        }
        return latin1(file);
    }

    private static String latin1(byte[] bytes) {
        return new String(bytes, StandardCharsets.ISO_8859_1);
    }

    private static StoredMessage message(String data, String orderingKey, Map<String, String> attributes) {
        StoredMessage message = new StoredMessage();
        message.setMessageId("24193835598056562");
        message.setPublishTime("2027-01-01T14:14:30.950Z");
        message.setData(data.getBytes(StandardCharsets.ISO_8859_1));
        message.setOrderingKey(orderingKey);
        message.setAttributes(attributes);
        return message;
    }
}
