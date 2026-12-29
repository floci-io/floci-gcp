package io.floci.gcp.services.pubsub;

import com.google.pubsub.v1.Encoding;
import com.google.pubsub.v1.SchemaSettings;
import com.google.pubsub.v1.Topic;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.pubsub.model.StoredSchemaSettings;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Converts the schema settings of a topic between its gRPC message, its REST JSON and plain values. */
final class TopicSchemaSettings {

    private static final String MASK = "schema_settings";
    private static final String JSON_NAME = "schemaSettings";
    private static final String SCHEMA_PATH = MASK + ".schema";
    private static final String ENCODING_PATH = MASK + ".encoding";
    private static final String FIRST_REVISION_PATH = MASK + ".first_revision_id";
    private static final String LAST_REVISION_PATH = MASK + ".last_revision_id";
    private static final Set<String> CHILD_PATHS =
            Set.of(SCHEMA_PATH, ENCODING_PATH, FIRST_REVISION_PATH, LAST_REVISION_PATH);
    private static final String PROTO_TYPE = "google.pubsub.v1.SchemaSettings";

    private TopicSchemaSettings() {}

    /**
     * Schema settings as a request sends them or a response shows them. An unset field is an empty string, and
     * the encoding is the name of its enum value.
     */
    record Values(String schema, String encoding, String firstRevisionId, String lastRevisionId) {

        private static final Values NONE = new Values("", "", "", "");
    }

    /** The parts of the settings a request names. A part it does not name stays as the topic has it. */
    record Named(boolean schema, boolean firstRevision, boolean lastRevision) {

        static final Named ALL = new Named(true, true, true);
    }

    /** Returns the settings of a gRPC topic, or null when the topic carries none. */
    static Values fromProto(Topic topic) {
        if (!topic.hasSchemaSettings()) {
            return null;
        }
        SchemaSettings settings = topic.getSchemaSettings();
        return new Values(settings.getSchema(), encoding(settings.getEncoding()), settings.getFirstRevisionId(),
                settings.getLastRevisionId());
    }

    /**
     * Returns the settings of a REST topic, or null when the topic carries none. A topic that names them in both
     * spellings gets each field from the later one that has it. {@code topicPath} is where the topic sits in the
     * request, empty for the request body itself.
     */
    static Values fromRest(Map<?, ?> topic, String topicPath) {
        if (topic == null) {
            return null;
        }
        Values read = null;
        for (Map.Entry<?, ?> entry : topic.entrySet()) {
            boolean named = JSON_NAME.equals(entry.getKey()) || MASK.equals(entry.getKey());
            if (named && entry.getValue() != null) {
                read = withFields(read == null ? Values.NONE : read, String.valueOf(entry.getKey()),
                        entry.getValue(), topicPath);
            }
        }
        return read;
    }

    private static Values withFields(Values earlier, String key, Object settings, String topicPath) {
        String path = topicPath.isEmpty() ? MASK : topicPath + "." + MASK;
        if (settings instanceof List<?>) {
            throw PubSubRestJson.notRepeating(key, topicPath);
        }
        if (!(settings instanceof Map<?, ?> fields)) {
            throw GcpException.invalidArgument("Invalid value at '" + path + "' (type.googleapis.com/" + PROTO_TYPE
                    + "), " + PubSubRestJson.literal(settings));
        }
        String schema = earlier.schema();
        String encoding = earlier.encoding();
        String firstRevisionId = earlier.firstRevisionId();
        String lastRevisionId = earlier.lastRevisionId();
        for (Map.Entry<?, ?> field : fields.entrySet()) {
            String name = String.valueOf(field.getKey());
            Object value = field.getValue();
            switch (name) {
                case "schema" -> schema = text(name, value, path, "schema", schema);
                case "encoding" -> encoding = value == null ? encoding : encoding(PubSubRestJson.enumName(
                        scalar(name, value, path, "encoding"),
                        PubSubRestJson.ENCODINGS, path + ".encoding", PubSubRestJson.ENCODING));
                case "firstRevisionId", "first_revision_id" ->
                        firstRevisionId = text(name, value, path, "first_revision_id", firstRevisionId);
                case "lastRevisionId", "last_revision_id" ->
                        lastRevisionId = text(name, value, path, "last_revision_id", lastRevisionId);
                default -> throw GcpException.invalidArgument("Invalid JSON payload received. Unknown name \""
                        + name + "\" at '" + path + "': Cannot find field.");
            }
        }
        return new Values(schema, encoding, firstRevisionId, lastRevisionId);
    }

    static SchemaSettings toProto(Values shown) {
        return SchemaSettings.newBuilder()
                .setSchema(shown.schema())
                .setEncoding(Encoding.valueOf(shown.encoding()))
                .setFirstRevisionId(shown.firstRevisionId())
                .setLastRevisionId(shown.lastRevisionId())
                .build();
    }

    static Map<String, Object> toRest(Values shown) {
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("schema", shown.schema());
        settings.put("encoding", shown.encoding());
        if (!shown.firstRevisionId().isEmpty()) {
            settings.put("firstRevisionId", shown.firstRevisionId());
        }
        if (!shown.lastRevisionId().isEmpty()) {
            settings.put("lastRevisionId", shown.lastRevisionId());
        }
        return settings;
    }

    static boolean masked(List<String> protoMaskPaths) {
        return protoMaskPaths.contains(MASK) || protoMaskPaths.stream().anyMatch(CHILD_PATHS::contains);
    }

    /** Returns which parts of the settings the mask makes a request name. */
    static Named named(List<String> protoMaskPaths) {
        return protoMaskPaths.contains(MASK) ? Named.ALL : new Named(protoMaskPaths.contains(SCHEMA_PATH),
                protoMaskPaths.contains(FIRST_REVISION_PATH), protoMaskPaths.contains(LAST_REVISION_PATH));
    }

    /**
     * Returns the settings an update asks a topic to have, or null when it clears them. The mask of the whole
     * settings replaces them. A mask of single fields changes those and keeps what the topic stores for the others.
     */
    static Values merged(StoredSchemaSettings current, Values requested, List<String> protoMaskPaths) {
        if (protoMaskPaths.contains(MASK)) {
            return requested;
        }
        Values kept = current == null ? Values.NONE : new Values(current.getSchema(), current.getEncoding(),
                current.getFirstRevisionId() == null ? "" : current.getFirstRevisionId(),
                current.getLastRevisionId() == null ? "" : current.getLastRevisionId());
        Values sent = requested == null ? Values.NONE : requested;
        return new Values(
                protoMaskPaths.contains(SCHEMA_PATH) ? sent.schema() : kept.schema(),
                protoMaskPaths.contains(ENCODING_PATH) ? sent.encoding() : kept.encoding(),
                protoMaskPaths.contains(FIRST_REVISION_PATH) ? sent.firstRevisionId() : kept.firstRevisionId(),
                protoMaskPaths.contains(LAST_REVISION_PATH) ? sent.lastRevisionId() : kept.lastRevisionId());
    }

    private static String encoding(Encoding encoding) {
        return encoding == Encoding.JSON || encoding == Encoding.BINARY ? encoding.name() : "";
    }

    private static String encoding(String name) {
        return name.equals(PubSubRestJson.ENCODINGS.getFirst()) ? "" : name;
    }

    private static String text(String name, Object value, String settingsPath, String protoField, String earlier) {
        Object scalar = scalar(name, value, settingsPath, protoField);
        if (scalar == null) {
            return earlier;
        }
        if (scalar instanceof String text) {
            return text;
        }
        throw GcpException.invalidArgument("Invalid value at '" + settingsPath + "." + protoField
                + "' (TYPE_STRING), " + PubSubRestJson.literal(scalar));
    }

    // {@code name} is the key as the request spelled it, which is what Pub/Sub quotes for a list.
    private static Object scalar(String name, Object value, String settingsPath, String protoField) {
        if (value instanceof List<?>) {
            throw PubSubRestJson.notRepeating(name, settingsPath);
        }
        if (value instanceof Map<?, ?>) {
            throw PubSubRestJson.objectOnScalar(settingsPath, protoField);
        }
        return value;
    }
}
