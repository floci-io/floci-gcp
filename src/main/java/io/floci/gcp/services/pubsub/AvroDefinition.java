package io.floci.gcp.services.pubsub;

import io.floci.core.json.CoreJackson;
import io.floci.gcp.core.common.GcpException;
import org.apache.avro.AvroRuntimeException;
import org.apache.avro.Schema;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.HashSet;
import java.util.Set;

/** Parses the definition of an Avro schema, and refuses one the way Pub/Sub does. */
final class AvroDefinition {

    static final String INVALID_JSON = "Tried to parse invalid JSON.";

    private static final ObjectMapper STRICT_JSON = CoreJackson.jsonMapperBuilder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    private AvroDefinition() {}

    static Schema parse(String definition) {
        if (definition == null || definition.isEmpty()) {
            throw GcpException.invalidArgument(
                    "Invalid schema definition: Avro schema did not specify a text definition: .");
        }
        JsonNode json;
        try {
            json = STRICT_JSON.readTree(definition);
        } catch (JacksonException e) {
            throw refused(INVALID_JSON);
        }
        if (json.isMissingNode() || hasNumberOutOfRange(json)) {
            throw refused(INVALID_JSON);
        }
        Schema schema;
        try {
            // Pub/Sub accepts a default that does not fit its field.
            schema = new Schema.Parser().setValidateDefaults(false).parse(definition);
        } catch (AvroRuntimeException | IllegalArgumentException e) {
            throw refused(e.getMessage());
        } catch (NullPointerException e) {
            // Avro's parser fails like this on a bare type name such as "enum", and on a field that is no object.
            throw refused("A type or a field is not described by a JSON object.");
        }
        if (hasEmptyUnion(schema, new HashSet<>())) {
            throw refused("Union cannot be empty: []");
        }
        return schema;
    }

    /** Pub/Sub refuses the whole text as invalid JSON when a number, integer or not, does not fit a double. */
    static boolean hasNumberOutOfRange(JsonNode node) {
        if (node.isIntegralNumber()) {
            return Double.isInfinite(node.bigIntegerValue().doubleValue());
        }
        if (node.isFloatingPointNumber()) {
            return Double.isInfinite(node.doubleValue());
        }
        for (JsonNode child : node) {
            if (hasNumberOutOfRange(child)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasEmptyUnion(Schema schema, Set<String> seen) {
        return switch (schema.getType()) {
            case UNION -> schema.getTypes().isEmpty()
                    || schema.getTypes().stream().anyMatch(branch -> hasEmptyUnion(branch, seen));
            case ARRAY -> hasEmptyUnion(schema.getElementType(), seen);
            case MAP -> hasEmptyUnion(schema.getValueType(), seen);
            case RECORD -> seen.add(schema.getFullName())
                    && schema.getFields().stream().anyMatch(field -> hasEmptyUnion(field.schema(), seen));
            default -> false;
        };
    }

    private static GcpException refused(String reason) {
        return GcpException.invalidArgument("AVRO schema definition is not valid: " + reason);
    }
}
