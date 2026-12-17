package io.floci.gcp.lifecycle.startup;

import com.google.protobuf.util.Durations;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.GcpResourceNames;
import io.floci.gcp.services.pubsub.PubSubService;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.Tag;
import org.yaml.snakeyaml.reader.UnicodeReader;

import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

record StartupResources(List<Bucket> buckets, List<Topic> topics) {

    record Bucket(String project, String name, Map<String, String> labels, String location, String storageClass) {}

    record Topic(String project, String name, Map<String, String> labels, List<Subscription> subscriptions) {}

    record Subscription(String name, int ackDeadlineSeconds, String messageRetentionDuration,
                        Map<String, String> labels) {}

    static StartupResources read(Path path, String defaultProject) {
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        try (InputStream input = Files.newInputStream(path);
             Reader reader = new UnicodeReader(input)) {
            StartupYamlConstructor constructor = new StartupYamlConstructor(options);
            Node root = new Yaml(constructor).compose(reader);
            if (isEmptyDocument(root)) {
                return new StartupResources(List.of(), List.of());
            }
            return parse(constructor.construct(root), defaultProject);
        } catch (NoSuchFileException ignored) {
            // The startup file is optional, including when its path was overridden.
            return new StartupResources(List.of(), List.of());
        } catch (IOException | RuntimeException e) {
            throw new IllegalStateException("Cannot read startup file " + path + ": " + e.getMessage(), e);
        }
    }

    private static boolean isEmptyDocument(Node root) {
        if (root == null) {
            return true;
        }
        return root instanceof ScalarNode scalar
                && Tag.NULL.equals(scalar.getTag())
                && scalar.getValue().isEmpty()
                && scalar.getScalarStyle() == DumperOptions.ScalarStyle.PLAIN
                && scalar.getAnchor() == null
                && scalar.getStartMark() != null
                && scalar.getEndMark() != null
                && scalar.getStartMark().getIndex() == scalar.getEndMark().getIndex();
    }

    private static final class StartupYamlConstructor extends SafeConstructor {

        StartupYamlConstructor(LoaderOptions options) {
            super(options);
        }

        Object construct(Node node) {
            return constructDocument(node);
        }
    }

    private static StartupResources parse(Object root, String defaultProject) {
        Map<String, Object> config = fields(root, "startup", "gcs", "pubsubtopics");
        List<Bucket> buckets = new ArrayList<>();
        List<Topic> topics = new ArrayList<>();
        Set<String> bucketNames = new HashSet<>();
        Set<String> pubsubNames = new HashSet<>();
        for (Object item : list(config, "gcs")) {
            String context = "gcs[" + buckets.size() + "]";
            Map<String, Object> bucket = fields(item, context, "project", "name", "labels", "location", "storageclass");
            String name = text(bucket.get("name"), context + ".name").replaceFirst("^gc?s://", "");
            unique(bucketNames, name);
            buckets.add(new Bucket(project(bucket, defaultProject, context), name, labels(bucket, context),
                    optionalText(bucket, "location", context), optionalText(bucket, "storageclass", context)));
        }
        for (Object item : list(config, "pubsubtopics")) {
            String context = "pubsubTopics[" + topics.size() + "]";
            Map<String, Object> topic = fields(item, context, "project", "name", "labels", "subscriptions");
            String project = project(topic, defaultProject, context);
            String name = resourceName(topic, project, context, true);
            unique(pubsubNames, name);
            List<Subscription> subscriptions = new ArrayList<>();
            for (Object entry : list(topic, "subscriptions")) {
                String subContext = name + ".subscriptions[" + subscriptions.size() + "]";
                Map<String, Object> sub = fields(entry, subContext, "project", "name", "labels",
                        "ackdeadline", "retentiondeadline");
                if (!project.equals(project(sub, project, subContext))) {
                    throw new IllegalArgumentException(subContext + " must use the topic's project " + project);
                }
                String subName = resourceName(sub, project, subContext, false);
                unique(pubsubNames, subName);
                int ack = sub.containsKey("ackdeadline")
                        ? ackDeadline(sub.get("ackdeadline"), subName + ".ackDeadline") : 0;
                String retention = sub.containsKey("retentiondeadline")
                        ? Durations.toString(Durations.fromSeconds(seconds(sub.get("retentiondeadline"),
                                subName + ".retentionDeadline"))) : null;
                subscriptions.add(new Subscription(subName, ack, retention, labels(sub, subName)));
            }
            topics.add(new Topic(project, name, labels(topic, name), List.copyOf(subscriptions)));
        }
        return new StartupResources(List.copyOf(buckets), List.copyOf(topics));
    }

    private static String project(Map<String, Object> entry, String fallback, String context) {
        String project = text(entry.getOrDefault("project", fallback), context + ".project");
        if (project.equals("-") || project.equals("_") || project.contains("/")
                || project.chars().anyMatch(Character::isWhitespace)) {
            throw new IllegalArgumentException(context + " has invalid project " + project);
        }
        return project;
    }

    private static String resourceName(Map<String, Object> entry, String project, String context, boolean topic) {
        String name = text(entry.get("name"), context + ".name");
        String id = GcpResourceNames.lastSegment(name);
        String full = topic ? GcpResourceNames.topic(project, id) : GcpResourceNames.subscription(project, id);
        if (id.isBlank() || id.chars().anyMatch(Character::isWhitespace) || (!name.equals(id) && !name.equals(full))) {
            throw new IllegalArgumentException(context + " has invalid name " + name + " for project " + project);
        }
        return full;
    }

    private static void unique(Set<String> names, String name) {
        if (!names.add(name)) {
            throw new IllegalArgumentException("Duplicate resource " + name);
        }
    }

    private static int ackDeadline(Object value, String context) {
        long ackSeconds = seconds(value, context);
        try {
            return PubSubService.validateSubscriptionAckDeadlineSeconds(ackSeconds);
        } catch (GcpException e) {
            throw new IllegalArgumentException(context + ": " + e.getMessage(), e);
        }
    }

    private static long seconds(Object value, String context) {
        String raw = value.toString();
        try {
            if (raw.matches("[0-9]+")) {
                raw += "s";
            }
            Duration duration = Duration.parse(raw.matches("[0-9]+[smh]") ? "PT" + raw : raw);
            if (duration.isPositive() && duration.getNano() == 0) {
                return duration.getSeconds();
            }
        } catch (DateTimeParseException | ArithmeticException e) {
            throw new IllegalArgumentException(context + " has invalid duration " + value, e);
        }
        throw new IllegalArgumentException(context + " must be a positive whole number of seconds");
    }

    private static Map<String, String> labels(Map<String, Object> entry, String context) {
        Object value = entry.getOrDefault("labels", Map.of());
        Map<String, String> labels = new HashMap<>();
        if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> label : map.entrySet()) {
                String key = text(label.getKey(), context + ".labels");
                if (!(label.getValue() instanceof String content)) {
                    throw new IllegalArgumentException(context + " label " + key + " must be a string");
                }
                labels.put(key, content);
            }
        } else if (value instanceof List<?> list) {
            for (Object item : list) {
                String[] pair = text(item, context + ".labels").split(":", 2);
                if (pair.length != 2 || pair[0].isBlank()) {
                    throw new IllegalArgumentException(context + " expected a 'key: value' label");
                }
                if (labels.putIfAbsent(pair[0].strip(), pair[1].strip()) != null) {
                    throw new IllegalArgumentException(context + " has duplicate label " + pair[0]);
                }
            }
        } else {
            throw new IllegalArgumentException(context + ".labels must be a map or list");
        }
        return Map.copyOf(labels);
    }

    private static Map<String, Object> fields(Object value, String context, String... allowed) {
        if (!(value instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException(context + " must be a mapping");
        }
        Map<String, Object> fields = new HashMap<>();
        for (Map.Entry<?, ?> field : map.entrySet()) {
            String key = text(field.getKey(), context).toLowerCase(Locale.ROOT).replace("-", "").replace("_", "");
            key = switch (key) {
                case "ackdeadlineseconds" -> "ackdeadline";
                case "messageretentionduration" -> "retentiondeadline";
                default -> key;
            };
            if (!List.of(allowed).contains(key)) {
                throw new IllegalArgumentException(context + " has unknown key " + field.getKey());
            }
            if (field.getValue() == null || fields.putIfAbsent(key, field.getValue()) != null) {
                throw new IllegalArgumentException(context + " has null or duplicate field " + field.getKey());
            }
        }
        return fields;
    }

    private static List<?> list(Map<String, Object> entry, String key) {
        if (entry.getOrDefault(key, List.of()) instanceof List<?> items) {
            return items;
        }
        throw new IllegalArgumentException(key + " must be a list");
    }

    private static String optionalText(Map<String, Object> entry, String key, String context) {
        return entry.containsKey(key) ? text(entry.get(key), context + "." + key) : null;
    }

    private static String text(Object value, String context) {
        if (value instanceof String string && !string.isBlank()) {
            return string;
        }
        throw new IllegalArgumentException(context + " must be a non-empty string");
    }
}
