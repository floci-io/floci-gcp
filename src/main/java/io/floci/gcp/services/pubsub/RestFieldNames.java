package io.floci.gcp.services.pubsub;

import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pub/Sub REST reads a field of a request body by its proto name as well as by its JSON name. This gives a
 * body the JSON names only, so that the controller looks for one spelling.
 */
final class RestFieldNames {

    // TopicMessageStoragePolicy and SubscriptionExpiration read both spellings themselves, because their error
    // texts print the name as sent.
    private static final Set<String> READ_AS_SENT = Set.of(
            "google.pubsub.v1.Topic.message_storage_policy", "google.pubsub.v1.Subscription.expiration_policy");
    private static final String FIELD_MASK = "google.protobuf.FieldMask";

    private RestFieldNames() {}

    /** Returns the body with the JSON name of every field of {@code type} that it names in either spelling. */
    static Map<String, Object> toJsonNames(Map<?, ?> body, Descriptor type) {
        return body == null ? null : named(type, List.of(body));
    }

    // Later bodies are read after earlier ones, as if their fields followed in one body.
    private static Map<String, Object> named(Descriptor type, List<Map<?, ?>> bodies) {
        Map<String, Object> named = new LinkedHashMap<>();
        for (Map<?, ?> body : bodies) {
            for (Map.Entry<?, ?> entry : body.entrySet()) {
                String sent = String.valueOf(entry.getKey());
                FieldDescriptor field = field(type, sent);
                if (field == null || READ_AS_SENT.contains(field.getFullName())) {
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

    private static Object value(Object sent, FieldDescriptor field) {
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
    private static Object both(Object first, Object second, FieldDescriptor field) {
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
