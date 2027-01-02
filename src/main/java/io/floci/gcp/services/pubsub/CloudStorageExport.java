package io.floci.gcp.services.pubsub;

import com.google.protobuf.Descriptors.EnumValueDescriptor;
import com.google.protobuf.Duration;
import com.google.protobuf.util.Durations;
import com.google.pubsub.v1.CloudStorageConfig;
import com.google.pubsub.v1.CloudStorageConfig.AvroConfig;
import com.google.pubsub.v1.CloudStorageConfig.TextConfig;
import com.google.pubsub.v1.Subscription;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.ProjectNumbers;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.text.ParseException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;

/**
 * The {@code cloud_storage_config} of a subscription. The stored form is the REST JSON shape without the output-only
 * {@code state}, such as {@code {"bucket":"events","textConfig":{},"maxDuration":"300s"}}.
 *
 * <p>Fields are read and set one by one, because the native image has no reflection for Pub/Sub messages.
 */
final class CloudStorageExport {

    static final String MASK = "cloud_storage_config";
    private static final String JSON_NAME = "cloudStorageConfig";
    private static final Duration DEFAULT_DURATION = Durations.fromMinutes(5);
    private static final Duration SHORTEST_DURATION = Durations.fromMinutes(1);
    private static final Duration LONGEST_DURATION = Durations.fromMinutes(10);
    private static final long FEWEST_BYTES = 1_000;
    private static final long MOST_BYTES = 10L * 1024 * 1024 * 1024;
    private static final long FEWEST_MESSAGES = 1_000;
    private static final int LONGEST_AFFIXES = 992;
    private static final String BUCKET_URL = "gs://";
    private static final String ACME_CHALLENGE = ".well-known/acme-challenge/";
    private static final Pattern SERVICE_ACCOUNT = Pattern.compile("[^@\\s]+@[^@\\s]+");
    private static final List<String> STATES = CloudStorageConfig.State.getDescriptor().getValues().stream()
            .map(EnumValueDescriptor::getName).toList();

    private CloudStorageExport() {}

    /**
     * Reads the config of a REST subscription, or returns null when it has none. Values of another type and unknown
     * names are refused with the text of Pub/Sub. The path is that of the subscription in the request.
     */
    static CloudStorageConfig fromRest(Map<?, ?> subscription, String subscriptionPath) {
        Object raw = subscription == null ? null : subscription.get(JSON_NAME);
        if (raw == null) {
            return null;
        }
        return fromFields(RestMessage.fields(raw, JSON_NAME, subscriptionPath,
                Subscription.getDescriptor().findFieldByName(MASK)), RestMessage.path(subscriptionPath, MASK));
    }

    /** Returns the config for a stored one, or null when none is stored. */
    static CloudStorageConfig fromStored(Map<String, Object> stored) {
        return stored == null ? null : fromFields(stored, MASK);
    }

    private static CloudStorageConfig fromFields(Map<?, ?> fields, String path) {
        CloudStorageConfig.Builder config = CloudStorageConfig.newBuilder();
        for (Map.Entry<?, ?> field : fields.entrySet()) {
            String name = String.valueOf(field.getKey());
            Object value = field.getValue();
            if (value != null) {
                setField(config, name, value, path);
            } else if (CloudStorageConfig.getDescriptor().getFields().stream()
                    .noneMatch(known -> known.getJsonName().equals(name))) {
                throw RestMessage.unknownName(name, path);
            }
        }
        return config.build();
    }

    private static void setField(CloudStorageConfig.Builder config, String name, Object value, String path) {
        switch (name) {
            case "bucket" -> config.setBucket(string(value, path, name, "bucket"));
            case "filenamePrefix" -> config.setFilenamePrefix(string(value, path, name, "filename_prefix"));
            case "filenameSuffix" -> config.setFilenameSuffix(string(value, path, name, "filename_suffix"));
            case "filenameDatetimeFormat" -> config.setFilenameDatetimeFormat(
                    string(value, path, name, "filename_datetime_format"));
            case "serviceAccountEmail" -> config.setServiceAccountEmail(
                    string(value, path, name, "service_account_email"));
            case "textConfig" -> {
                requireNoFormat(config, path, name);
                formatFields(value, path, name, "text_config", List.of());
                config.setTextConfig(TextConfig.getDefaultInstance());
            }
            case "avroConfig" -> {
                requireNoFormat(config, path, name);
                Map<?, ?> avro = formatFields(value, path, name, "avro_config",
                        List.of("writeMetadata", "useTopicSchema"));
                config.setAvroConfig(AvroConfig.newBuilder()
                        .setWriteMetadata(bool(avro, path + ".avro_config", "writeMetadata", "write_metadata"))
                        .setUseTopicSchema(bool(avro, path + ".avro_config", "useTopicSchema", "use_topic_schema")));
            }
            case "maxDuration" -> {
                RestMessage.requireNoList(value, name, path);
                config.setMaxDuration(duration(RestDuration.read(value, path + ".max_duration", name)));
            }
            case "maxBytes" -> config.setMaxBytes(int64(value, path, name, "max_bytes"));
            case "maxMessages" -> config.setMaxMessages(int64(value, path, name, "max_messages"));
            // Output only, so it is checked and dropped.
            case "state" -> PubSubRestJson.enumName(value, STATES, path + ".state",
                    CloudStorageConfig.State.getDescriptor().getFullName());
            default -> throw RestMessage.unknownName(name, path);
        }
    }

    private static void requireNoFormat(CloudStorageConfig.Builder config, String path, String name) {
        if (config.getOutputFormatCase() != CloudStorageConfig.OutputFormatCase.OUTPUTFORMAT_NOT_SET) {
            throw GcpException.invalidArgument("Invalid value at '" + path
                    + "' (oneof), oneof field 'output_format' is already set. Cannot set '" + name + "'");
        }
    }

    private static Map<?, ?> formatFields(Object value, String path, String name, String protoName,
            List<String> known) {
        Map<?, ?> fields = RestMessage.fields(value, name, path,
                CloudStorageConfig.getDescriptor().findFieldByName(protoName));
        for (Object field : fields.keySet()) {
            if (!known.contains(String.valueOf(field))) {
                throw RestMessage.unknownName(field, path + "." + protoName);
            }
        }
        return fields;
    }

    private static boolean bool(Map<?, ?> fields, String path, String name, String protoName) {
        Object value = fields.get(name);
        BigQueryExportConfig.requireBoolean(value, path, name, protoName);
        return value != null && Boolean.parseBoolean(value.toString());
    }

    private static String string(Object value, String path, String name, String protoName) {
        requireScalar(value, path, name, protoName);
        if (value instanceof String text) {
            return text;
        }
        throw wrongType(value, path, protoName, "TYPE_STRING");
    }

    private static long int64(Object value, String path, String name, String protoName) {
        requireScalar(value, path, name, protoName);
        try {
            if (value instanceof Number || value instanceof String) {
                return new BigDecimal(value.toString()).longValueExact();
            }
        } catch (ArithmeticException | NumberFormatException ignored) {
            // Refused below, like a value that is no number at all.
        }
        throw wrongType(value, path, protoName, "TYPE_INT64");
    }

    private static void requireScalar(Object value, String path, String name, String protoName) {
        RestMessage.requireNoList(value, name, path);
        if (value instanceof Map<?, ?>) {
            throw PubSubRestJson.objectOnScalar(path, protoName);
        }
    }

    private static GcpException wrongType(Object value, String path, String protoName, String type) {
        return GcpException.invalidArgument("Invalid value at '" + path + "." + protoName + "' (" + type + "), "
                + PubSubRestJson.literal(value));
    }

    private static Duration duration(String text) {
        try {
            return Durations.parse(text);
        } catch (ParseException e) {
            throw new IllegalArgumentException("Not a duration: " + text, e);
        }
    }

    /**
     * The config as Pub/Sub keeps it: with a format and a duration when it names none, and with the bucket of a
     * {@code gs://} URL.
     */
    static CloudStorageConfig withDefaults(CloudStorageConfig config) {
        CloudStorageConfig.Builder complete = config.toBuilder();
        if (config.getBucket().startsWith(BUCKET_URL)) {
            complete.setBucket(config.getBucket().substring(BUCKET_URL.length()));
        }
        if (!config.hasAvroConfig()) {
            complete.setTextConfig(TextConfig.getDefaultInstance());
        }
        if (!config.hasMaxDuration()) {
            complete.setMaxDuration(DEFAULT_DURATION);
        }
        return complete.build();
    }

    /** Whether an update mask, in proto names, names the config or a part of it. */
    static boolean masked(List<String> protoPaths) {
        return protoPaths.stream().anyMatch(path -> path.equals(MASK) || path.startsWith(MASK + "."));
    }

    /**
     * The config an update leaves, or null when it leaves none. A mask of the whole config takes the one in the
     * request. A path below it changes that field of the config the subscription has.
     *
     * @param stored the config the subscription has, or null
     * @param sent the config in the request, or null
     */
    static CloudStorageConfig updated(List<String> protoPaths, CloudStorageConfig stored, CloudStorageConfig sent) {
        if (!masked(protoPaths)) {
            return stored;
        }
        if (protoPaths.contains(MASK)) {
            return sent == null ? null : withDefaults(sent);
        }
        CloudStorageConfig.Builder config =
                stored == null ? CloudStorageConfig.newBuilder() : stored.toBuilder();
        CloudStorageConfig from = sent == null ? CloudStorageConfig.getDefaultInstance() : sent;
        for (String path : protoPaths) {
            if (path.startsWith(MASK + ".")) {
                copyField(path.substring(MASK.length() + 1), from, config);
            }
        }
        return withDefaults(config.build());
    }

    private static void copyField(String field, CloudStorageConfig from, CloudStorageConfig.Builder config) {
        switch (field) {
            case "bucket" -> config.setBucket(from.getBucket());
            case "filename_prefix" -> config.setFilenamePrefix(from.getFilenamePrefix());
            case "filename_suffix" -> config.setFilenameSuffix(from.getFilenameSuffix());
            case "filename_datetime_format" -> config.setFilenameDatetimeFormat(from.getFilenameDatetimeFormat());
            case "service_account_email" -> config.setServiceAccountEmail(from.getServiceAccountEmail());
            case "max_bytes" -> config.setMaxBytes(from.getMaxBytes());
            case "max_messages" -> config.setMaxMessages(from.getMaxMessages());
            case "max_duration" -> {
                config.clearMaxDuration();
                if (from.hasMaxDuration()) {
                    config.setMaxDuration(from.getMaxDuration());
                }
            }
            case "max_duration.seconds" ->
                    config.getMaxDurationBuilder().setSeconds(from.getMaxDuration().getSeconds());
            case "max_duration.nanos" -> config.getMaxDurationBuilder().setNanos(from.getMaxDuration().getNanos());
            // A format that the request does not have is cleared. That never clears the other format.
            case "text_config" -> {
                config.clearTextConfig();
                if (from.hasTextConfig()) {
                    config.setTextConfig(from.getTextConfig());
                }
            }
            case "avro_config" -> {
                config.clearAvroConfig();
                if (from.hasAvroConfig()) {
                    config.setAvroConfig(from.getAvroConfig());
                }
            }
            case "avro_config.write_metadata" -> {
                if (from.hasAvroConfig() || config.hasAvroConfig()) {
                    config.setAvroConfig(config.getAvroConfig().toBuilder()
                            .setWriteMetadata(from.getAvroConfig().getWriteMetadata()));
                }
            }
            case "avro_config.use_topic_schema" -> {
                if (from.hasAvroConfig() || config.hasAvroConfig()) {
                    config.setAvroConfig(config.getAvroConfig().toBuilder()
                            .setUseTopicSchema(from.getAvroConfig().getUseTopicSchema()));
                }
            }
            // The state is refused before, and no other path names a field.
            default -> { }
        }
    }

    /** The ack deadline of a Cloud Storage subscription. Pub/Sub always takes the longest time of a batch. */
    static int ackDeadlineSeconds(CloudStorageConfig config) {
        return (int) config.getMaxDuration().getSeconds();
    }

    /** What Pub/Sub checks before it looks for the bucket. */
    static void requireAccountAndBucket(CloudStorageConfig config) {
        String account = config.getServiceAccountEmail();
        if (!account.isEmpty() && !SERVICE_ACCOUNT.matcher(account).matches()) {
            throw invalidField("service_account_email");
        }
        if (config.getBucket().isEmpty() || config.getBucket().contains("/")) {
            throw invalidField("bucket");
        }
    }

    private static GcpException invalidField(String field) {
        return GcpException.invalidArgument(
                "You have passed an invalid argument to the service (argument=CloudStorageConfig::" + field + ").");
    }

    /** The answer for a missing bucket that the request names for the first time. */
    static GcpException bucketClosedToCaller(String bucket) {
        return GcpException.permissionDenied("Caller does not have permission storage.objects.create on Cloud Storage"
                + " bucket " + bucket + ", or the bucket does not exist.");
    }

    /** The answer for a bucket that is gone since the subscription got it. */
    static GcpException bucketClosedToPubSub(String bucket, String project) {
        return GcpException.failedPrecondition("Cloud Pub/Sub did not have the necessary permissions configured to"
                + " access the provided bucket " + bucket + " (or the bucket may not exist). Please verify that the"
                + " service account service-" + ProjectNumbers.of(project)
                + "@gcp-sa-pubsub.iam.gserviceaccount.com was granted the Storage Legacy Bucket Reader and Storage"
                + " Object Creator roles for the provided bucket. These roles must be granted at the bucket level,"
                + " not the project level. If you must grant roles at the project level, you may instead grant the"
                + " Storage Admin role for the project containing the provided bucket.");
    }

    /** What Pub/Sub checks between the two answers for a missing bucket, in its order. The config has its defaults. */
    static void requireValidFiles(CloudStorageConfig config) {
        if (!config.getFilenameDatetimeFormat().isEmpty()) {
            FilenameDatetimeFormat.requireValid(config.getFilenameDatetimeFormat());
        }
        requireAffix("prefix", config.getFilenamePrefix());
        requireAffix("suffix", config.getFilenameSuffix());
        int affixes = utf8Length(config.getFilenamePrefix()) + utf8Length(config.getFilenameSuffix());
        if (affixes > LONGEST_AFFIXES) {
            throw GcpException.invalidArgument("The sum of the lengths of the Cloud Storage subscription's filename"
                    + " prefix and suffix is " + affixes + " characters, but the maximum allowed is "
                    + LONGEST_AFFIXES + ".");
        }
        requireDuration(config.getMaxDuration());
        long bytes = config.getMaxBytes();
        if (bytes != 0 && (bytes < FEWEST_BYTES || bytes > MOST_BYTES)) {
            throw GcpException.invalidArgument("The value for Cloud Storage file batching bytes is out of bounds."
                    + " You passed " + bytes + " in the request, but the value must be between " + FEWEST_BYTES
                    + " and " + MOST_BYTES + ".");
        }
        long messages = config.getMaxMessages();
        if (messages != 0 && messages < FEWEST_MESSAGES) {
            throw GcpException.invalidArgument("The value for Cloud Storage file batching messages is too small."
                    + " You passed " + messages + " in the request, but the minimum value is " + FEWEST_MESSAGES
                    + ".");
        }
    }

    private static void requireDuration(Duration duration) {
        if (!Durations.isValid(duration)) {
            throw invalidField("max_duration");
        }
        if (Durations.compare(duration, SHORTEST_DURATION) < 0 || Durations.compare(duration, LONGEST_DURATION) > 0) {
            throw GcpException.invalidArgument("The value for Cloud Storage file batching duration is out of bounds."
                    + " You passed " + DurationText.format(duration) + " in the request, but the value must be"
                    + " between 1m and 10m.");
        }
    }

    private static int utf8Length(String text) {
        return text.getBytes(StandardCharsets.UTF_8).length;
    }

    private static void requireAffix(String kind, String value) {
        String problem = null;
        if (value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
            problem = "Disallowed unicode characters present.";
        } else if (kind.equals("prefix") && value.startsWith(ACME_CHALLENGE)) {
            problem = "ACME HTTP challenges are not supported.";
        } else if (kind.equals("suffix") && value.endsWith("/")) {
            problem = "Ends with invalid character '/'.";
        }
        if (problem != null) {
            throw GcpException.invalidArgument("Invalid Cloud Storage filename " + kind + " given (value=" + value
                    + "): " + problem + " Refer to https://cloud.google.com/storage/docs/objects#naming for more"
                    + " information.");
        }
    }

    /** The object name of a file whose first message was published at the time. */
    static String objectName(CloudStorageConfig config, Instant firstPublished) {
        return config.getFilenamePrefix()
                + FilenameDatetimeFormat.format(config.getFilenameDatetimeFormat(), firstPublished)
                + String.format("_%06x", ThreadLocalRandom.current().nextInt(1 << 24)) + config.getFilenameSuffix();
    }

    /** The stored form of a config that has its defaults. REST serves the same with the state added. */
    static Map<String, Object> toStored(CloudStorageConfig config) {
        Map<String, Object> stored = new LinkedHashMap<>();
        putSet(stored, "bucket", config.getBucket());
        putSet(stored, "filenamePrefix", config.getFilenamePrefix());
        putSet(stored, "filenameSuffix", config.getFilenameSuffix());
        putSet(stored, "filenameDatetimeFormat", config.getFilenameDatetimeFormat());
        if (config.hasAvroConfig()) {
            Map<String, Object> avro = new LinkedHashMap<>();
            if (config.getAvroConfig().getWriteMetadata()) {
                avro.put("writeMetadata", true);
            }
            if (config.getAvroConfig().getUseTopicSchema()) {
                avro.put("useTopicSchema", true);
            }
            stored.put("avroConfig", avro);
        } else {
            stored.put("textConfig", Map.of());
        }
        stored.put("maxDuration", Durations.toString(config.getMaxDuration()));
        putSet(stored, "maxBytes", config.getMaxBytes() == 0 ? "" : Long.toString(config.getMaxBytes()));
        putSet(stored, "maxMessages", config.getMaxMessages() == 0 ? "" : Long.toString(config.getMaxMessages()));
        putSet(stored, "serviceAccountEmail", config.getServiceAccountEmail());
        return stored;
    }

    private static void putSet(Map<String, Object> stored, String name, String value) {
        if (!value.isEmpty()) {
            stored.put(name, value);
        }
    }
}
