package io.floci.gcp.services.pubsub;

import org.apache.avro.Schema;

import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Tells why Pub/Sub refuses to commit an Avro schema after another. Each of the two must be able to read what the
 * other wrote, so a type that only widens one way, such as int to long, does not pass. Aliases do not count.
 */
final class AvroCompatibility {

    private static final String TYPES_DIFFER = "Types do not match.";
    private static final String NO_UNION_BRANCH = "No compatible type in union for type";

    // The pairs of named types being compared, so a type that contains itself is not compared without end.
    private final Set<String> comparing = new HashSet<>();
    // The pairs found to fit, so a type that many fields use is compared once. A pair may rest on another one
    // around it that is still being compared. If that one does not fit, the two schemas do not fit either.
    private final Set<String> fitting = new HashSet<>();

    private AvroCompatibility() {}

    /** Returns the reason the two do not fit, in Pub/Sub's words, or empty when they do. */
    static Optional<String> conflict(Schema previous, Schema next) {
        return Optional.ofNullable(new AvroCompatibility().reason(previous, next));
    }

    private String reason(Schema previous, Schema next) {
        if (kind(previous) != kind(next)) {
            return TYPES_DIFFER;
        }
        return switch (previous.getType()) {
            case RECORD -> named(previous, next, () -> fields(previous, next));
            case ENUM -> named(previous, next, () -> symbols(previous, next));
            case FIXED -> named(previous, next, () -> previous.getFixedSize() == next.getFixedSize() ? null
                    : "Fixed sizes do not agree: " + next.getFixedSize() + " vs. " + previous.getFixedSize());
            case ARRAY -> reason(previous.getElementType(), next.getElementType());
            case MAP -> reason(previous.getValueType(), next.getValueType());
            case UNION -> branches(previous.getTypes(), next.getTypes());
            default -> null;
        };
    }

    /** A string and bytes read each other, so they count as one kind. */
    private static Schema.Type kind(Schema schema) {
        return schema.getType() == Schema.Type.BYTES ? Schema.Type.STRING : schema.getType();
    }

    private String named(Schema previous, Schema next, Supplier<String> rest) {
        if (!previous.getFullName().equals(next.getFullName())) {
            return "Type name " + dotted(previous) + " does not match or has no alias for " + dotted(next);
        }
        String pair = previous.getFullName();
        if (fitting.contains(pair) || !comparing.add(pair)) {
            return null;
        }
        try {
            String reason = rest.get();
            if (reason == null) {
                fitting.add(pair);
            }
            return reason;
        } finally {
            comparing.remove(pair);
        }
    }

    private String fields(Schema previous, Schema next) {
        for (Schema.Field field : next.getFields()) {
            Schema.Field other = previous.getField(field.name());
            if (other == null) {
                if (!field.hasDefaultValue()) {
                    return missing(field);
                }
                continue;
            }
            String reason = reason(other.schema(), field.schema());
            if (reason != null) {
                return "Field " + field.name() + " has type mismatch: " + reason;
            }
        }
        for (Schema.Field field : previous.getFields()) {
            if (next.getField(field.name()) == null && !field.hasDefaultValue()) {
                return missing(field);
            }
        }
        return null;
    }

    private static String missing(Schema.Field field) {
        return "Presence of non-optional field " + field.name() + " is inconsistent.";
    }

    private static String symbols(Schema previous, Schema next) {
        for (String symbol : next.getEnumSymbols()) {
            if (!previous.hasEnumSymbol(symbol)) {
                return "Symbol " + symbol + " missing";
            }
        }
        for (String symbol : previous.getEnumSymbols()) {
            if (!next.hasEnumSymbol(symbol)) {
                return "Symbol " + symbol + " missing";
            }
        }
        return null;
    }

    /** Every branch needs a branch it fits on the other side, in any position. */
    private String branches(List<Schema> previous, List<Schema> next) {
        Set<Integer> matched = new HashSet<>();
        for (Schema branch : next) {
            boolean fits = false;
            for (int position = 0; position < previous.size(); position++) {
                if (reason(previous.get(position), branch) == null) {
                    matched.add(position);
                    fits = true;
                }
            }
            if (!fits) {
                return NO_UNION_BRANCH;
            }
        }
        return matched.size() == previous.size() ? null : NO_UNION_BRANCH;
    }

    /** The name the way Pub/Sub prints it, with a dot before a name that has no namespace. */
    private static String dotted(Schema schema) {
        String namespace = schema.getNamespace();
        return (namespace == null ? "" : namespace) + "." + schema.getName();
    }
}
