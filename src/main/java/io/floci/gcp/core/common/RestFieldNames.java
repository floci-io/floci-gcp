package io.floci.gcp.core.common;

import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * GCP REST reads a field of a request body by its proto name as well as by its JSON name. This gives a body the
 * JSON names only, so that a controller looks for one spelling.
 */
public final class RestFieldNames {

    private static final String FIELD_MASK = "google.protobuf.FieldMask";

    private final Set<String> readAsSent;

    private RestFieldNames(Set<String> readAsSent) {
        this.readAsSent = readAsSent;
    }

    /** Returns the body with the JSON name of every field of {@code type} that it names in either spelling. */
    public static Map<String, Object> toJsonNames(Map<?, ?> body, Descriptor type) {
        return toJsonNames(body, type, Set.of());
    }

    /**
     * Like {@link #toJsonNames(Map, Descriptor)}, but leaves the fields in {@code readAsSent}, given by their full
     * proto names, with the name and the value they are sent with.
     */
    public static Map<String, Object> toJsonNames(Map<?, ?> body, Descriptor type, Set<String> readAsSent) {
        return body == null ? null : new RestFieldNames(readAsSent).named(type, List.of(body));
    }

    /**
     * Refuses a body that names, at any depth, something that is not a field of its message. GCP lists all of these
     * names. {@code path} is the field of the request that has the body, or empty for the request itself.
     */
    public static void requireKnown(Map<?, ?> body, Descriptor type, String path) {
        if (body == null) {
            return;
        }
        List<String> problems = new ArrayList<>();
        addUnknown(body, type, path, problems);
        if (!problems.isEmpty()) {
            throw GcpException.invalidArgument(String.join("\n", problems));
        }
    }

    private static void addUnknown(Map<?, ?> body, Descriptor type, String path, List<String> problems) {
        for (Map.Entry<?, ?> entry : body.entrySet()) {
            String sent = String.valueOf(entry.getKey());
            FieldDescriptor field = field(type, sent);
            if (field == null) {
                problems.add("Invalid JSON payload received. Unknown name \"" + sent + "\""
                        + (path.isEmpty() ? "" : " at '" + path + "'")
                        + (sent.isEmpty() ? ": Proto fields must have a name." : ": Cannot find field."));
                continue;
            }
            if (!isMessage(field)) {
                continue;
            }
            String fieldPath = path.isEmpty() ? field.getName() : path + "." + field.getName();
            if (entry.getValue() instanceof Map<?, ?> message) {
                addUnknown(message, field.getMessageType(), fieldPath, problems);
            } else if (field.isRepeated() && entry.getValue() instanceof List<?> items) {
                for (int i = 0; i < items.size(); i++) {
                    if (items.get(i) instanceof Map<?, ?> message) {
                        addUnknown(message, field.getMessageType(), fieldPath + "[" + i + "]", problems);
                    }
                }
            }
        }
    }

    // Later bodies are read after earlier ones, as if their fields followed in one body.
    private Map<String, Object> named(Descriptor type, List<Map<?, ?>> bodies) {
        Map<String, Object> named = new LinkedHashMap<>();
        for (Map<?, ?> body : bodies) {
            for (Map.Entry<?, ?> entry : body.entrySet()) {
                String sent = String.valueOf(entry.getKey());
                FieldDescriptor field = field(type, sent);
                if (field == null || readAsSent.contains(field.getFullName())) {
                    named.put(sent, entry.getValue());
                    continue;
                }
                String name = field.getJsonName();
                Object value = value(entry.getValue(), field);
                named.put(name, named.containsKey(name) ? both(named.get(name), value, field) : value);
            }
        }
        return named;
    }

    private static FieldDescriptor field(Descriptor type, String sent) {
        FieldDescriptor byProtoName = type.findFieldByName(sent);
        if (byProtoName != null) {
            return byProtoName;
        }
        for (FieldDescriptor field : type.getFields()) {
            if (field.getJsonName().equals(sent)) {
                return field;
            }
        }
        return null;
    }

    private Object value(Object sent, FieldDescriptor field) {
        if (!isMessage(field)) {
            return sent;
        }
        if (sent instanceof Map<?, ?> message) {
            return named(field.getMessageType(), List.of(message));
        }
        if (field.isRepeated() && sent instanceof List<?> items) {
            List<Object> values = new ArrayList<>();
            for (Object item : items) {
                values.add(item instanceof Map<?, ?> message ? named(field.getMessageType(), List.of(message)) : item);
            }
            return values;
        }
        return sent;
    }

    // A map keeps the keys it is sent with, and a type of google.protobuf has a JSON form of its own.
    private static boolean isMessage(FieldDescriptor field) {
        return field.getJavaType() == FieldDescriptor.JavaType.MESSAGE && !field.isMapField()
                && !field.getMessageType().getFile().getPackage().equals("google.protobuf");
    }

    // One field in both spellings: messages and maps are merged, lists and masks add up, the later scalar wins.
    private Object both(Object first, Object second, FieldDescriptor field) {
        if (first == null || second == null) {
            return second == null ? first : second;
        }
        if (field.isMapField()) {
            if (first instanceof Map<?, ?> earlier && second instanceof Map<?, ?> later) {
                Map<Object, Object> entries = new LinkedHashMap<>(earlier);
                entries.putAll(later);
                return entries;
            }
            return second;
        }
        if (field.isRepeated()) {
            List<Object> values = new ArrayList<>(first instanceof List<?> earlier ? earlier : List.of(first));
            values.addAll(second instanceof List<?> later ? later : List.of(second));
            return values;
        }
        if (isMessage(field) && first instanceof Map<?, ?> earlier && second instanceof Map<?, ?> later) {
            return named(field.getMessageType(), List.of(earlier, later));
        }
        if (field.getJavaType() == FieldDescriptor.JavaType.MESSAGE
                && field.getMessageType().getFullName().equals(FIELD_MASK)) {
            return first + "," + second;
        }
        return second;
    }
}
