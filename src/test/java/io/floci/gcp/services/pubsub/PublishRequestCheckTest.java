package io.floci.gcp.services.pubsub;

import com.google.protobuf.ByteString;
import com.google.pubsub.v1.PubsubMessage;
import io.floci.gcp.core.common.GcpException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

// The texts are what Pub/Sub in us-central1 answered, over gRPC and over REST.
class PublishRequestCheckTest {

    private static final String QUOTAS = " Refer to https://cloud.google.com/pubsub/quotas for more information.";
    private static final String EMPTY_MESSAGE = "One or more messages in the publish request is empty. Each message"
            + " must contain either non-empty data, or at least one attribute.";
    private static final String TOO_MANY_ATTRIBUTES = "There are too many attributes in the request. The request"
            + " contains 101 attributes, but the maximum allowed is 100." + QUOTAS;
    private static final PubsubMessage VALID = data("x").build();
    private static final PubsubMessage EMPTY = PubsubMessage.getDefaultInstance();
    private static final String TWO_BYTES = "é";

    @Test
    void requestWithoutMessagesIsRefused() {
        assertEquals("The value for message_count is too small. You passed 0 in the request, but the minimum"
                + " value is 1.", refusal(List.of()));
    }

    @Test
    void requestWithMoreThanAThousandMessagesIsRefusedBeforeItsMessagesAreRead() {
        assertDoesNotThrow(() -> PublishRequestCheck.check(Collections.nCopies(1000, VALID)));

        List<PubsubMessage> messages = new ArrayList<>(Collections.nCopies(1000, VALID));
        messages.add(EMPTY);
        assertEquals("The value for message_count is too large. You passed 1001 in the request, but the maximum"
                + " value is 1000.", refusal(messages));
    }

    @Test
    void messageWithoutDataAndAttributesIsRefused() {
        assertEquals(EMPTY_MESSAGE, refusal(List.of(EMPTY)));
        assertEquals(EMPTY_MESSAGE, refusal(List.of(PubsubMessage.newBuilder().setOrderingKey("k").build())));
        assertEquals(EMPTY_MESSAGE, refusal(List.of(VALID, EMPTY)));
    }

    @Test
    void attributeWithAnEmptyValueMakesAMessage() {
        accepted(attribute("k", ""));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "goog", "googx", "GOOGx", "Goog-x", "gOoG", "goog_x", "googleclient_x", "googclient",
            "googclient_", "googclient_x", "GOOGCLIENT_x", "googclient_deliveryattempt", "googclient_baggage",
            "googclient_b3", "googclient_traceparentx", "googclient_message_id"})
    void emptyOrReservedAttributeKeyIsRefused(String key) {
        assertEquals(notValid(key), refusal(List.of(attribute(key, "v"))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"xgoog", "goo", "googclient_traceparent", "googclient_tracestate",
            "googclient_OpenTelemetrySpanContext", "googclient_opentelemetryspancontext",
            "googclient_OpenCensusTagContextKey", "googclient_OpenCensusTraceContextKey", "googclient_schemaname",
            "googclient_schemaencoding", "googclient_schemarevisionid", "googclient_TraceParent",
            "Googclient_traceparent", "googclient_SchemaEncoding"})
    void clientLibraryKeysUnderTheReservedPrefixAreAccepted(String key) {
        accepted(attribute(key, "v"));
    }

    @Test
    void attributeKeySizeIsCountedInBytes() {
        accepted(attribute("k".repeat(256), "v"));
        accepted(attribute(TWO_BYTES.repeat(128), "v"));

        String long257 = "k".repeat(257);
        assertEquals("The attribute \"" + long257 + "\" in the request has a key that is too large. The size is"
                + " 257 bytes, but the maximum allowed is 256." + QUOTAS, refusal(List.of(attribute(long257, "v"))));
        String long258 = TWO_BYTES.repeat(129);
        assertEquals("The attribute \"" + long258 + "\" in the request has a key that is too large. The size is"
                + " 258 bytes, but the maximum allowed is 256." + QUOTAS, refusal(List.of(attribute(long258, "v"))));
    }

    @Test
    void attributeValueSizeIsCountedInBytes() {
        accepted(attribute("k", "v".repeat(1024)));

        assertEquals("The attribute \"k\" in the request has a value that is too large. The size is 1025 bytes,"
                + " but the maximum allowed is 1024." + QUOTAS, refusal(List.of(attribute("k", "v".repeat(1025)))));
        assertEquals("The attribute \"k\" in the request has a value that is too large. The size is 1026 bytes,"
                + " but the maximum allowed is 1024." + QUOTAS,
                refusal(List.of(attribute("k", TWO_BYTES.repeat(513)))));
        assertEquals("The attribute \"a\"b\" in the request has a value that is too large. The size is 1025"
                + " bytes, but the maximum allowed is 1024." + QUOTAS,
                refusal(List.of(attribute("a\"b", "v".repeat(1025)))));
    }

    @Test
    void messageWithMoreThanAHundredAttributesIsRefused() {
        accepted(attributes(numbered(100)));

        assertEquals(TOO_MANY_ATTRIBUTES, refusal(List.of(attributes(numbered(101)))));
    }

    @Test
    void orderingKeySizeIsCountedInBytesAndReportedAsCharacters() {
        accepted(data("x").setOrderingKey("o".repeat(1024)).build());

        assertEquals(orderingKeyTooLong(1025),
                refusal(List.of(data("x").setOrderingKey("o".repeat(1025)).build())));
        assertEquals(orderingKeyTooLong(1026),
                refusal(List.of(data("x").setOrderingKey(TWO_BYTES.repeat(513)).build())));
    }

    @Test
    void firstMessageThatFailsNamesTheError() {
        PubsubMessage reservedKey = attribute("googk", "v");
        PubsubMessage longValue = attribute("k", "v".repeat(1025));
        PubsubMessage longOrderingKey = data("x").setOrderingKey("o".repeat(1025)).build();
        String notValid = refusal(List.of(reservedKey));
        String valueTooLarge = refusal(List.of(longValue));

        assertEquals(EMPTY_MESSAGE, refusal(List.of(EMPTY, reservedKey)));
        assertEquals(notValid, refusal(List.of(reservedKey, EMPTY)));
        assertEquals(valueTooLarge, refusal(List.of(longValue, EMPTY)));
        assertEquals(valueTooLarge, refusal(List.of(VALID, longValue, reservedKey)));
        assertEquals(orderingKeyTooLong(1025), refusal(List.of(longOrderingKey, reservedKey)));
        assertEquals(notValid, refusal(List.of(reservedKey, longOrderingKey)));
        assertEquals(EMPTY_MESSAGE, refusal(List.of(EMPTY, attributes(numbered(101)))));
        assertEquals(TOO_MANY_ATTRIBUTES, refusal(List.of(attributes(numbered(101)), EMPTY)));
    }

    @Test
    void orderingKeyIsCheckedBeforeTheAttributesAndTheirCountBeforeEachOfThem() {
        String longOrderingKey = "o".repeat(1025);
        Map<String, String> reservedKeyFirst = new LinkedHashMap<>();
        reservedKeyFirst.put("googk", "v");
        reservedKeyFirst.putAll(numbered(100));

        assertEquals(orderingKeyTooLong(1025),
                refusal(List.of(PubsubMessage.newBuilder().setOrderingKey(longOrderingKey).build())));
        assertEquals(orderingKeyTooLong(1025), refusal(List.of(
                PubsubMessage.newBuilder().putAttributes("googk", "v").setOrderingKey(longOrderingKey).build())));
        assertEquals(TOO_MANY_ATTRIBUTES, refusal(List.of(attributes(reservedKeyFirst))));
    }

    @Test
    void reservedKeyIsReportedBeforeItsSizeAndBeforeTheSizeOfItsValue() {
        String longReservedKey = "goog" + "k".repeat(257);

        assertEquals(notValid(longReservedKey), refusal(List.of(attribute(longReservedKey, "v"))));
        assertEquals(notValid("googk"), refusal(List.of(attribute("googk", "v".repeat(1025)))));
    }

    private static String refusal(List<PubsubMessage> messages) {
        GcpException refused = assertThrows(GcpException.class, () -> PublishRequestCheck.check(messages));
        assertEquals(400, refused.getHttpStatus());
        return refused.getMessage();
    }

    private static void accepted(PubsubMessage message) {
        assertDoesNotThrow(() -> PublishRequestCheck.check(List.of(message)));
    }

    private static String notValid(String key) {
        return "The request contains an attribute key that is not valid (key=" + key + "). Attribute keys must be"
                + " non-empty and must not begin with 'goog' (case-insensitive).";
    }

    private static String orderingKeyTooLong(int bytes) {
        return "An ordering key in the request is too long. The length is " + bytes
                + " characters, but the maximum allowed is 1024." + QUOTAS;
    }

    private static PubsubMessage.Builder data(String data) {
        return PubsubMessage.newBuilder().setData(ByteString.copyFromUtf8(data));
    }

    private static PubsubMessage attribute(String key, String value) {
        return PubsubMessage.newBuilder().putAttributes(key, value).build();
    }

    private static PubsubMessage attributes(Map<String, String> attributes) {
        return PubsubMessage.newBuilder().putAllAttributes(attributes).build();
    }

    private static Map<String, String> numbered(int count) {
        Map<String, String> attributes = new LinkedHashMap<>();
        for (int i = 0; i < count; i++) {
            attributes.put("k" + i, "v");
        }
        return attributes;
    }
}
