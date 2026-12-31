package io.floci.gcp.services.pubsub;

import io.floci.gcp.core.common.GcpException;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** A {@code repeated string} field of a REST body. */
final class JsonStringList {

    private final String field;
    private final List<String> strings = new ArrayList<>();
    private final List<String> errors = new ArrayList<>();
    private int refusedScalars;

    private JsonStringList(String field) {
        this.field = field;
    }

    /**
     * The strings of {@code field}, empty when it has none. One string reads as a list of one, a nested list as its
     * items, and a null item is skipped. What is no string is refused with the text of Pub/Sub's JSON parser.
     */
    static List<String> read(Object raw, String field) {
        return switch (raw) {
            case null -> List.of();
            case String one -> List.of(one);
            case List<?> list -> new JsonStringList(field).readItems(list);
            case Map<?, ?> ignored -> throw GcpException.invalidArgument(
                    "Invalid value (" + field + "), Starting an object on a scalar field");
            default -> throw GcpException.invalidArgument(
                    "Invalid value at '" + field + "' (TYPE_STRING), " + JsonStringMap.jsonText(raw));
        };
    }

    private List<String> readItems(List<?> list) {
        list.forEach(this::add);
        if (!errors.isEmpty()) {
            throw GcpException.invalidArgument(String.join("\n", errors));
        }
        return List.copyOf(strings);
    }

    // Pub/Sub numbers the refused scalars and not the items. An object gets the number of the last one, if any.
    private void add(Object item) {
        switch (item) {
            case null -> { }
            case String text -> strings.add(text);
            case List<?> nested -> nested.forEach(this::add);
            case Map<?, ?> ignored -> errors.add("Invalid value at '" + field
                    + (refusedScalars == 0 ? "" : "[" + (refusedScalars - 1) + "]") + "' (" + field
                    + "), Starting an object on a scalar field");
            default -> {
                errors.add("Invalid value at '" + field + "[" + refusedScalars + "]' (TYPE_STRING), "
                        + JsonStringMap.jsonText(item));
                refusedScalars++;
            }
        }
    }
}
