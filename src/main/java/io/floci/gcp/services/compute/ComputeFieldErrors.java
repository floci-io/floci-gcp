package io.floci.gcp.services.compute;

import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Field checks that answer with Compute Engine's own messages and {@code errors[].reason} values. */
final class ComputeFieldErrors {
    static final String NAME_REGEX = "(?:[a-z](?:[-a-z0-9]{0,61}[a-z0-9])?)";
    private static final int RENDERED_LENGTH = 100;

    private ComputeFieldErrors() {}

    static GcpException invalid(String field, String value, String problem) {
        return GcpException.invalidArgument("Invalid value for field '" + field + "': '" + value + "'. " + problem).withReason("invalid");
    }

    static GcpException missing(String field) {
        return GcpException.invalidArgument("Required field '" + field + "' not specified").withReason("required");
    }

    static GcpException notFound(ComputeService.Context c, String path) {
        return GcpException.notFound("The resource '" + relative(c, path) + "' was not found").withReason("notFound");
    }

    static String relative(ComputeService.Context c, String path) {
        return "projects/" + c.project() + "/" + path;
    }

    /** The link of the global resource {@code value} names, which must exist. */
    static String linked(ComputeService.Context c, String value, String field, String collection, String malformed) {
        String path = c.path(value);
        if (!path.matches("global/" + collection + "/[^/]+")) {
            boolean otherKind = path.matches("global/[^/]+/[^/]+");
            throw invalid(field, value, otherKind
                    ? "Unexpected resource collection '" + path.split("/")[1] + "'." : malformed);
        }
        if (!c.state.resources.containsKey(path)) {
            throw notFound(c, path);
        }
        return c.link(path);
    }

    static void name(String field, String value) {
        if (!value.matches(NAME_REGEX)) {
            throw invalid(field, value, "Must be a match of regex '" + NAME_REGEX + "'");
        }
    }

    /** Checks an optional whole number and stores it as one. */
    static void number(ObjectNode body, String field, String path, long min, long max) {
        JsonNode value = body.path(field);
        if (value.isMissingNode()) {
            return;
        }
        String text = JsonNodes.text(value);
        long number;
        try {
            number = Long.parseLong(text);
        } catch (NumberFormatException e) {
            throw invalid(path, text, "Must be an integer");
        }
        if (number < min) {
            throw invalid(path, text, "Must be greater than or equal to " + min);
        }
        if (number > max) {
            throw invalid(path, text, "Must be less than or equal to " + max);
        }
        body.put(field, number);
    }

    /** Compute Engine ignores an enum value it does not know, so the field takes its default. */
    static void choice(ObjectNode body, String field, Set<String> allowed) {
        if (body.has(field) && !allowed.contains(JsonNodes.text(body.path(field)))) {
            body.remove(field);
        }
    }

    static void choices(ObjectNode body, String field, Set<String> allowed) {
        List<String> known = new ArrayList<>();
        for (JsonNode value : body.path(field)) {
            if (allowed.contains(JsonNodes.text(value))) {
                known.add(JsonNodes.text(value));
            }
        }
        body.remove(field);
        if (!known.isEmpty()) {
            known.forEach(body.putArray(field)::add);
        }
    }

    /** Compute Engine reads a single value where a list of strings belongs as a list of one, and ignores an object. */
    static void strings(ObjectNode body, String field) {
        JsonNode value = body.path(field);
        if (value.isObject()) {
            body.remove(field);
        } else if (value.isValueNode() && !value.isNull()) {
            body.putArray(field).add(value);
        }
    }

    /** Compute Engine does not return a field that is null or an empty list. */
    static void dropEmpty(ObjectNode body) {
        body.removeIf(value -> value.isNull() || value.isArray() && value.isEmpty());
    }

    /** An object as Compute Engine quotes it in a message, cut off when long. */
    static String render(ObjectNode body) {
        List<String> fields = new ArrayList<>();
        for (Map.Entry<String, JsonNode> entry : body.properties()) {
            fields.add("  \"" + entry.getKey() + "\": " + entry.getValue());
        }
        String text = "{" + String.join(",", fields) + "}";
        return text.length() > RENDERED_LENGTH ? text.substring(0, RENDERED_LENGTH) + "..." : text;
    }

    /** An IPv4 or IPv6 range without host bits, or a single address. */
    static boolean isRange(String value) {
        try {
            if (!value.contains(":")) {
                if (value.contains("/")) {
                    ComputeNetworkResources.cidr(value);
                } else {
                    ComputeNetworkResources.ipv4(value);
                }
                return true;
            }
            String[] parts = value.split("/", -1);
            if (parts.length > 2 || !parts[0].matches("[0-9a-fA-F:.]+")) {
                return false;
            }
            byte[] address = InetAddress.getByName(parts[0]).getAddress();
            int prefix = parts.length == 1 ? 128 : ComputeService.integer(parts[1], 0, 128, "CIDR prefix");
            for (int bit = prefix; bit < address.length * 8; bit++) {
                if ((address[bit / 8] >> (7 - bit % 8) & 1) == 1) {
                    return false;
                }
            }
            return true;
        } catch (GcpException | UnknownHostException e) {
            return false;
        }
    }
}
