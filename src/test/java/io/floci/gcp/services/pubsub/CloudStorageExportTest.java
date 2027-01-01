package io.floci.gcp.services.pubsub;

import com.google.protobuf.Duration;
import com.google.pubsub.v1.CloudStorageConfig;
import io.floci.core.json.CoreJackson;
import io.floci.gcp.core.common.GcpException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

// The answers are those of real Pub/Sub, except for the invalid gRPC duration, which was not tried there.
class CloudStorageExportTest {

    private static final ObjectMapper JSON = CoreJackson.jsonMapper();

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "{}                                    | {'textConfig':{},'maxDuration':'300s'}",
            "{'textConfig':null,'avroConfig':{}}   | {'avroConfig':{},'maxDuration':'300s'}",
            "{'maxDuration':'90.5s','maxBytes':0}  | {'textConfig':{},'maxDuration':'90.500s'}",
            "{'maxBytes':1000.0,'maxMessages':'2'} | {'textConfig':{},'maxDuration':'300s','maxBytes':'1000','maxMessages':'2'}",
            "{'state':'NOT_FOUND','maxBytes':null} | {'textConfig':{},'maxDuration':'300s'}",
            "{'avroConfig':{'writeMetadata':true,'useTopicSchema':'true'}}"
                    + " | {'avroConfig':{'writeMetadata':true,'useTopicSchema':true},'maxDuration':'300s'}",
            "{'bucket':'b','filenamePrefix':'p','filenameSuffix':'s','filenameDatetimeFormat':'f','serviceAccountEmail':'a@b'}"
                    + " | {'bucket':'b','filenamePrefix':'p','filenameSuffix':'s','filenameDatetimeFormat':'f',"
                    + "'textConfig':{},'maxDuration':'300s','serviceAccountEmail':'a@b'}"})
    void restConfigIsStoredWithItsDefaults(String sent, String stored) {
        CloudStorageConfig config = CloudStorageExport.withDefaults(fromRest(sent));

        assertEquals(json(stored), CloudStorageExport.toStored(config));
        assertEquals(config, CloudStorageExport.fromStored(json(stored)));
    }

    @Test
    void subscriptionWithoutAConfigReadsAsNull() {
        assertNull(CloudStorageExport.fromRest(json("{'cloudStorageConfig':null}"), ""));
        assertNull(CloudStorageExport.fromStored(null));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "5                       | Invalid value at 'cloud_storage_config' (type.googleapis.com/google.pubsub.v1.CloudStorageConfig), 5",
            "[]                      | Invalid JSON payload received. Unknown name \"cloudStorageConfig\": Proto field is not repeating, cannot start list.",
            "{'a':1}                 | Invalid JSON payload received. Unknown name \"a\" at 'cloud_storage_config': Cannot find field.",
            "{'a':null}              | Invalid JSON payload received. Unknown name \"a\" at 'cloud_storage_config': Cannot find field.",
            "{'bucket':5}            | Invalid value at 'cloud_storage_config.bucket' (TYPE_STRING), 5",
            "{'bucket':[]}           | Invalid JSON payload received. Unknown name \"bucket\" at 'cloud_storage_config': Proto field is not repeating, cannot start list.",
            "{'maxBytes':'abc'}      | Invalid value at 'cloud_storage_config.max_bytes' (TYPE_INT64), \"abc\"",
            "{'maxBytes':true}       | Invalid value at 'cloud_storage_config.max_bytes' (TYPE_INT64), true",
            "{'maxBytes':1.5}        | Invalid value at 'cloud_storage_config.max_bytes' (TYPE_INT64), 1.5",
            "{'maxBytes':{}}         | Invalid value at 'cloud_storage_config' (max_bytes), Starting an object on a scalar field",
            "{'maxMessages':'x'}     | Invalid value at 'cloud_storage_config.max_messages' (TYPE_INT64), \"x\"",
            "{'maxDuration':5}       | Invalid value at 'cloud_storage_config.max_duration' (type.googleapis.com/google.protobuf.Duration), Field 'maxDuration', Invalid data type for duration, value is 5",
            "{'textConfig':5}        | Invalid value at 'cloud_storage_config.text_config' (type.googleapis.com/google.pubsub.v1.CloudStorageConfig.TextConfig), 5",
            "{'textConfig':{'a':1}}  | Invalid JSON payload received. Unknown name \"a\" at 'cloud_storage_config.text_config': Cannot find field.",
            "{'avroConfig':{'a':1}}  | Invalid JSON payload received. Unknown name \"a\" at 'cloud_storage_config.avro_config': Cannot find field.",
            "{'avroConfig':{'writeMetadata':'x'}} | Invalid value at 'cloud_storage_config.avro_config.write_metadata' (TYPE_BOOL), \"x\"",
            "{'avroConfig':{},'textConfig':{}}    | Invalid value at 'cloud_storage_config' (oneof), oneof field 'output_format' is already set. Cannot set 'textConfig'",
            "{'state':'BOGUS'}       | Invalid value at 'cloud_storage_config.state' (type.googleapis.com/google.pubsub.v1.CloudStorageConfig.State), \"BOGUS\""})
    void restValueOfAnotherTypeIsRefused(String sent, String message) {
        assertEquals(message, refusal(() -> fromRest(sent)));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "{'maxDuration':'30s'}          | The value for Cloud Storage file batching duration is out of bounds. You passed 30s in the request, but the value must be between 1m and 10m.",
            "{'maxDuration':'59.9s'}        | The value for Cloud Storage file batching duration is out of bounds. You passed 59.9s in the request, but the value must be between 1m and 10m.",
            "{'maxDuration':'0s'}           | The value for Cloud Storage file batching duration is out of bounds. You passed 0 in the request, but the value must be between 1m and 10m.",
            "{'maxDuration':'601s'}         | The value for Cloud Storage file batching duration is out of bounds. You passed 10m1s in the request, but the value must be between 1m and 10m.",
            "{'maxBytes':999}               | The value for Cloud Storage file batching bytes is out of bounds. You passed 999 in the request, but the value must be between 1000 and 10737418240.",
            "{'maxBytes':-1}                | The value for Cloud Storage file batching bytes is out of bounds. You passed -1 in the request, but the value must be between 1000 and 10737418240.",
            "{'maxBytes':'10737418241'}     | The value for Cloud Storage file batching bytes is out of bounds. You passed 10737418241 in the request, but the value must be between 1000 and 10737418240.",
            "{'maxMessages':999}            | The value for Cloud Storage file batching messages is too small. You passed 999 in the request, but the minimum value is 1000.",
            "{'maxMessages':-1}             | The value for Cloud Storage file batching messages is too small. You passed -1 in the request, but the minimum value is 1000.",
            "{'filenameSuffix':'/'}         | Invalid Cloud Storage filename suffix given (value=/): Ends with invalid character '/'. Refer to https://cloud.google.com/storage/docs/objects#naming for more information.",
            "{'filenamePrefix':'.well-known/acme-challenge/'} | Invalid Cloud Storage filename prefix given (value=.well-known/acme-challenge/): ACME HTTP challenges are not supported. Refer to https://cloud.google.com/storage/docs/objects#naming for more information.",
            // The first problem in the order of Pub/Sub wins.
            "{'maxMessages':1,'maxBytes':1} | The value for Cloud Storage file batching bytes is out of bounds. You passed 1 in the request, but the value must be between 1000 and 10737418240.",
            "{'maxBytes':1,'maxDuration':'30s'} | The value for Cloud Storage file batching duration is out of bounds. You passed 30s in the request, but the value must be between 1m and 10m.",
            "{'maxDuration':'30s','filenameSuffix':'/'} | Invalid Cloud Storage filename suffix given (value=/): Ends with invalid character '/'. Refer to https://cloud.google.com/storage/docs/objects#naming for more information.",
            "{'filenameSuffix':'/','filenameDatetimeFormat':'bogus'} | Invalid Cloud Storage filename datetime format given (value=bogus): Required year matcher not present."})
    void configOutsideTheLimitsIsRefused(String sent, String message) {
        CloudStorageConfig config = CloudStorageExport.withDefaults(fromRest(sent));

        assertEquals(message, refusal(() -> CloudStorageExport.requireValidFiles(config)));
    }

    @Test
    void filenameAffixesTakeNoLineBreakAndTogether992Bytes() {
        for (String lineBreak : List.of("a\nb", "a\rb")) {
            CloudStorageConfig prefix = files(lineBreak, "");
            CloudStorageConfig suffix = files("", lineBreak);
            assertEquals("Invalid Cloud Storage filename prefix given (value=" + lineBreak + "): Disallowed unicode"
                    + " characters present. Refer to https://cloud.google.com/storage/docs/objects#naming for more"
                    + " information.", refusal(() -> CloudStorageExport.requireValidFiles(prefix)));
            assertEquals("Invalid Cloud Storage filename suffix given (value=" + lineBreak + "): Disallowed unicode"
                    + " characters present. Refer to https://cloud.google.com/storage/docs/objects#naming for more"
                    + " information.", refusal(() -> CloudStorageExport.requireValidFiles(suffix)));
        }
        assertDoesNotThrow(() -> CloudStorageExport.requireValidFiles(files("x".repeat(900), "y".repeat(92))));
        assertEquals("The sum of the lengths of the Cloud Storage subscription's filename prefix and suffix is 993"
                + " characters, but the maximum allowed is 992.", refusal(() ->
                CloudStorageExport.requireValidFiles(files("x".repeat(900), "y".repeat(93)))));
        assertEquals("The sum of the lengths of the Cloud Storage subscription's filename prefix and suffix is 1000"
                + " characters, but the maximum allowed is 992.", refusal(() ->
                CloudStorageExport.requireValidFiles(files("é".repeat(500), ""))));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "{'maxDuration':'60s'}", "{'maxDuration':'600s'}", "{'maxBytes':1000}", "{'maxBytes':'10737418240'}",
            "{'maxMessages':1000}", "{'filenamePrefix':'/a/b-','filenameSuffix':'.'}"})
    void configAtTheLimitsIsAccepted(String sent) {
        assertDoesNotThrow(() -> CloudStorageExport.requireValidFiles(
                CloudStorageExport.withDefaults(fromRest(sent))));
    }

    @Test
    void grpcDurationThatIsNoDurationIsRefused() {
        CloudStorageConfig config = CloudStorageExport.withDefaults(CloudStorageConfig.newBuilder()
                .setMaxDuration(Duration.newBuilder().setSeconds(60).setNanos(-1)).build());

        assertEquals("You have passed an invalid argument to the service"
                + " (argument=CloudStorageConfig::max_duration).",
                refusal(() -> CloudStorageExport.requireValidFiles(config)));
    }

    @Test
    void accountIsCheckedBeforeTheBucket() {
        assertEquals("You have passed an invalid argument to the service"
                + " (argument=CloudStorageConfig::service_account_email).", refusal(() ->
                CloudStorageExport.requireAccountAndBucket(fromRest("{'serviceAccountEmail':'bad'}"))));
        assertEquals("You have passed an invalid argument to the service (argument=CloudStorageConfig::bucket).",
                refusal(() -> CloudStorageExport.requireAccountAndBucket(fromRest("{'serviceAccountEmail':'a@b.c'}"))));
        assertDoesNotThrow(() -> CloudStorageExport.requireAccountAndBucket(fromRest("{'bucket':'b'}")));
    }

    @Test
    void bucketUrlIsReadAsItsBucketAndAPathIsRefused() {
        for (String url : List.of("gs://events", "events")) {
            CloudStorageConfig config = CloudStorageConfig.newBuilder().setBucket(url).build();
            assertEquals("events", CloudStorageExport.withDefaults(config).getBucket());
        }
        for (String path : List.of("gs://", "gs:///", "gs://events/", "GS://events", "events/", "events/dir",
                "gs://events/dir", "//events", "gs://gs://events", "projects/_/buckets/events")) {
            CloudStorageConfig config = CloudStorageExport.withDefaults(
                    CloudStorageConfig.newBuilder().setBucket(path).build());
            assertEquals("You have passed an invalid argument to the service (argument=CloudStorageConfig::bucket).",
                    refusal(() -> CloudStorageExport.requireAccountAndBucket(config)), path);
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            // stored | mask below cloud_storage_config | sent | left
            "{'maxBytes':5000}   | max_bytes             | {}                     | {}",
            "{'maxBytes':5000}   | max_messages          | {'maxMessages':2000}   | {'maxBytes':5000,'maxMessages':2000}",
            "{'maxDuration':'61s'} | max_duration        | {}                     | {'maxDuration':'300s'}",
            "{'maxDuration':'61s'} | max_duration        | {'maxDuration':'90s','maxBytes':7000} | {'maxDuration':'90s'}",
            "{'maxDuration':'61.5s'} | max_duration.seconds | {'maxDuration':'90.25s'} | {'maxDuration':'90.5s'}",
            "{'maxDuration':'61.5s'} | max_duration.nanos   | {'maxDuration':'90.25s'} | {'maxDuration':'61.25s'}",
            "{'bucket':'a'}      | bucket                | {'bucket':'b'}         | {'bucket':'b'}",
            "{'bucket':'a'}      | bucket                | {}                     | {}",
            "{'bucket':'a'}      | filename_prefix filename_suffix filename_datetime_format service_account_email"
                    + " | {'filenamePrefix':'p','filenameSuffix':'s','filenameDatetimeFormat':'f','serviceAccountEmail':'a@b'}"
                    + " | {'bucket':'a','filenamePrefix':'p','filenameSuffix':'s','filenameDatetimeFormat':'f','serviceAccountEmail':'a@b'}",
            "{}                  | avro_config           | {'avroConfig':{}}      | {'avroConfig':{}}",
            "{'avroConfig':{}}   | text_config           | {'textConfig':{}}      | {}",
            "{'avroConfig':{}}   | text_config           | {}                     | {'avroConfig':{}}",
            "{'avroConfig':{}}   | avro_config           | {}                     | {}",
            "{}                  | text_config avro_config | {'avroConfig':{}}    | {'avroConfig':{}}",
            "{}                  | avro_config.write_metadata | {'avroConfig':{'writeMetadata':true}} | {'avroConfig':{'writeMetadata':true}}",
            "{'avroConfig':{'writeMetadata':true}} | avro_config.write_metadata | {'avroConfig':{}} | {'avroConfig':{}}",
            "{'avroConfig':{'writeMetadata':true}} | avro_config.write_metadata | {} | {'avroConfig':{}}",
            "{'avroConfig':{'writeMetadata':true}} | avro_config.use_topic_schema | {'avroConfig':{'useTopicSchema':true}}"
                    + " | {'avroConfig':{'writeMetadata':true,'useTopicSchema':true}}",
            "{}                  | avro_config.use_topic_schema | {}              | {}"})
    void maskOfAFieldChangesOnlyThatField(String stored, String fields, String sent, String left) {
        List<String> paths = Arrays.stream(fields.split(" ")).map(field -> "cloud_storage_config." + field).toList();

        assertEquals(CloudStorageExport.withDefaults(fromRest(left)), CloudStorageExport.updated(paths,
                CloudStorageExport.withDefaults(fromRest(stored)), fromRest(sent)));
    }

    @Test
    void maskOfTheWholeConfigReplacesItAndAnotherMaskKeepsIt() {
        CloudStorageConfig stored = CloudStorageExport.withDefaults(fromRest("{'bucket':'a','maxBytes':5000}"));
        List<String> whole = List.of("cloud_storage_config.max_bytes", "cloud_storage_config");

        assertEquals(CloudStorageExport.withDefaults(fromRest("{'bucket':'b'}")),
                CloudStorageExport.updated(whole, stored, fromRest("{'bucket':'b'}")));
        assertNull(CloudStorageExport.updated(whole, stored, null));
        assertEquals(stored, CloudStorageExport.updated(List.of("labels"), stored, null));
        assertEquals(CloudStorageExport.withDefaults(fromRest("{'maxBytes':5000}")), CloudStorageExport.updated(
                List.of("cloud_storage_config.max_bytes"), null, fromRest("{'maxBytes':5000}")));
    }

    private static CloudStorageConfig files(String prefix, String suffix) {
        return CloudStorageExport.withDefaults(CloudStorageConfig.newBuilder()
                .setFilenamePrefix(prefix).setFilenameSuffix(suffix).build());
    }

    private static CloudStorageConfig fromRest(String config) {
        return CloudStorageExport.fromRest(json("{'cloudStorageConfig':" + config + "}"), "");
    }

    private static Map<String, Object> json(String text) {
        return JSON.readValue(text.replace('\'', '"'), new TypeReference<>() {});
    }

    private static String refusal(Executable call) {
        GcpException refused = assertThrows(GcpException.class, call);
        assertEquals("INVALID_ARGUMENT", refused.getGcpStatus());
        return refused.getMessage();
    }
}
