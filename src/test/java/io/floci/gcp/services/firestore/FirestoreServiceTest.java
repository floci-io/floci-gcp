package io.floci.gcp.services.firestore;

import com.google.firestore.v1.ArrayValue;
import com.google.firestore.v1.Cursor;
import com.google.firestore.v1.Document;
import com.google.firestore.v1.DocumentMask;
import com.google.firestore.v1.DocumentTransform;
import com.google.firestore.v1.MapValue;
import com.google.firestore.v1.Precondition;
import com.google.firestore.v1.StructuredQuery;
import com.google.firestore.v1.Value;
import com.google.firestore.v1.Write;
import com.google.protobuf.ByteString;
import com.google.protobuf.Int32Value;
import com.google.protobuf.NullValue;
import com.google.protobuf.Timestamp;
import com.google.type.LatLng;
import io.floci.core.storage.InMemoryStorage;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.firestore.model.StoredDocument;
import io.floci.gcp.services.firestore.model.StoredValue;
import io.grpc.Status;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class FirestoreServiceTest {

    private FirestoreService service;
    private InMemoryStorage<String, StoredDocument> storage;
    private static final String DB = "projects/p1/databases/(default)";
    private static final String DOC_NAME = DB + "/documents/users/alice";
    private static final Value NULL = Value.newBuilder().setNullValue(NullValue.NULL_VALUE).build();

    @BeforeEach
    void setUp() {
        storage = new InMemoryStorage<>();
        service = new FirestoreService(storage);
    }

    @Test
    void writeAndGetDocumentReturnsStoredFields() {
        Document doc = Document.newBuilder()
                .setName(DOC_NAME)
                .putFields("name", Value.newBuilder().setStringValue("Alice").build())
                .build();

        service.applyWrite(Write.newBuilder().setUpdate(doc).build(), Instant.now());

        Optional<StoredDocument> result = service.getDocument(DOC_NAME);
        assertTrue(result.isPresent());
        assertEquals(DOC_NAME, result.get().getName());
        assertEquals("string", result.get().getFields().get("name").getType());
    }

    @Test
    void getMissingDocumentReturnsEmpty() {
        Optional<StoredDocument> result = service.getDocument(DB + "/documents/users/missing");
        assertTrue(result.isEmpty());
    }

    @Test
    void deleteDocumentRemovesIt() {
        Document doc = Document.newBuilder().setName(DOC_NAME).build();
        service.applyWrite(Write.newBuilder().setUpdate(doc).build(), Instant.now());

        service.applyWrite(Write.newBuilder().setDelete(DOC_NAME).build(), Instant.now());

        assertTrue(service.getDocument(DOC_NAME).isEmpty());
    }

    @Test
    void secondWriteOverwritesFields() {
        Document v1 = Document.newBuilder()
                .setName(DOC_NAME)
                .putFields("a", Value.newBuilder().setStringValue("1").build())
                .build();
        service.applyWrite(Write.newBuilder().setUpdate(v1).build(), Instant.now());

        Document v2 = Document.newBuilder()
                .setName(DOC_NAME)
                .putFields("b", Value.newBuilder().setStringValue("2").build())
                .build();
        service.applyWrite(Write.newBuilder().setUpdate(v2).build(), Instant.now());

        StoredDocument stored = service.getDocument(DOC_NAME).orElseThrow();
        assertNotNull(stored.getFields().get("b"));
    }

    @Test
    void runQueryReturnsDocumentsInCollection() {
        for (String id : List.of("doc1", "doc2")) {
            Document doc = Document.newBuilder()
                    .setName(DB + "/documents/col/" + id)
                    .build();
            service.applyWrite(Write.newBuilder().setUpdate(doc).build(), Instant.now());
        }

        StructuredQuery query = StructuredQuery.newBuilder()
                .addFrom(StructuredQuery.CollectionSelector.newBuilder()
                        .setCollectionId("col").build())
                .build();

        List<StoredDocument> results = service.runQuery(DB + "/documents", query);
        assertEquals(2, results.size());
    }

    @Test
    void runQueryMatchesNestedMapFieldPath() {
        service.applyWrite(nestedBillingDocument("matching", "cus_matching"), Instant.now());
        service.applyWrite(nestedBillingDocument("different", "cus_different"), Instant.now());
        service.applyWrite(Write.newBuilder()
                .setUpdate(Document.newBuilder()
                        .setName(DB + "/documents/customers/missing")
                        .putFields("name", Value.newBuilder().setStringValue("No billing field").build())
                        .build())
                .build(), Instant.now());

        StructuredQuery query = StructuredQuery.newBuilder()
                .addFrom(StructuredQuery.CollectionSelector.newBuilder()
                        .setCollectionId("customers").build())
                .setWhere(StructuredQuery.Filter.newBuilder()
                        .setFieldFilter(StructuredQuery.FieldFilter.newBuilder()
                                .setField(StructuredQuery.FieldReference.newBuilder()
                                        .setFieldPath("billing.stripe_customer_id"))
                                .setOp(StructuredQuery.FieldFilter.Operator.EQUAL)
                                .setValue(Value.newBuilder().setStringValue("cus_matching"))))
                .build();

        List<StoredDocument> results = service.runQuery(DB + "/documents", query);

        assertEquals(List.of(DB + "/documents/customers/matching"),
                results.stream().map(StoredDocument::getName).toList());
    }

    @Test
    void nestedInclusiveInequalitiesRejectIncompatibleTypes() {
        service.applyWrite(nestedValueDocument("number", "threshold",
                Value.newBuilder().setIntegerValue(10).build()), Instant.now());
        service.applyWrite(nestedValueDocument("string", "threshold",
                Value.newBuilder().setStringValue("10").build()), Instant.now());
        service.applyWrite(nestedValueDocument("boolean", "threshold",
                Value.newBuilder().setBooleanValue(true).build()), Instant.now());

        for (StructuredQuery.FieldFilter.Operator operator : List.of(
                StructuredQuery.FieldFilter.Operator.LESS_THAN_OR_EQUAL,
                StructuredQuery.FieldFilter.Operator.GREATER_THAN_OR_EQUAL)) {
            List<StoredDocument> results = runNestedFilter(
                    "billing.threshold", operator, Value.newBuilder().setIntegerValue(10).build());

            assertEquals(List.of(DB + "/documents/customers/number"),
                    results.stream().map(StoredDocument::getName).toList());
        }
    }

    @Test
    void nestedInclusiveInequalitiesPreserveNumericCrossComparison() {
        service.applyWrite(nestedValueDocument("integer", "threshold",
                Value.newBuilder().setIntegerValue(10).build()), Instant.now());
        service.applyWrite(nestedValueDocument("double", "threshold",
                Value.newBuilder().setDoubleValue(10.0).build()), Instant.now());
        service.applyWrite(nestedValueDocument("different", "threshold",
                Value.newBuilder().setDoubleValue(11.0).build()), Instant.now());

        List<StoredDocument> results = runNestedFilter(
                "billing.threshold",
                StructuredQuery.FieldFilter.Operator.GREATER_THAN_OR_EQUAL,
                Value.newBuilder().setDoubleValue(10.0).build());

        assertEquals(Set.of(
                        DB + "/documents/customers/integer",
                        DB + "/documents/customers/double",
                        DB + "/documents/customers/different"),
                Set.copyOf(results.stream().map(StoredDocument::getName).toList()));
    }

    @Test
    void nestedInclusiveInequalitiesPreserveSameTypeStringComparison() {
        service.applyWrite(nestedValueDocument("alpha", "tier",
                Value.newBuilder().setStringValue("alpha").build()), Instant.now());
        service.applyWrite(nestedValueDocument("beta", "tier",
                Value.newBuilder().setStringValue("beta").build()), Instant.now());
        service.applyWrite(nestedValueDocument("number", "tier",
                Value.newBuilder().setIntegerValue(0).build()), Instant.now());

        List<StoredDocument> results = runNestedFilter(
                "billing.tier",
                StructuredQuery.FieldFilter.Operator.LESS_THAN_OR_EQUAL,
                Value.newBuilder().setStringValue("beta").build());

        assertEquals(List.of(
                        DB + "/documents/customers/alpha",
                        DB + "/documents/customers/beta"),
                results.stream().map(StoredDocument::getName).toList());
    }

    @Test
    void equalFilterMatchesTimestampReadBackFromDocument() {
        Timestamp at = Timestamp.newBuilder().setSeconds(1756555200).build();
        service.applyWrite(topLevelValueDocument("matching", "at",
                Value.newBuilder().setTimestampValue(at).build()), Instant.now());
        service.applyWrite(topLevelValueDocument("different", "at",
                Value.newBuilder().setTimestampValue(
                        at.toBuilder().setSeconds(at.getSeconds() + 1)).build()), Instant.now());

        List<StoredDocument> results = runTopLevelFilter("at",
                StructuredQuery.FieldFilter.Operator.EQUAL, Value.newBuilder().setTimestampValue(at).build());

        assertEquals(List.of(DB + "/documents/customers/matching"),
                results.stream().map(StoredDocument::getName).toList());
    }

    @Test
    void notEqualFilterExcludesMatchingTimestampInsteadOfMatchingEverything() {
        Timestamp at = Timestamp.newBuilder().setSeconds(1756555200).build();
        service.applyWrite(topLevelValueDocument("matching", "at",
                Value.newBuilder().setTimestampValue(at).build()), Instant.now());
        service.applyWrite(topLevelValueDocument("different", "at",
                Value.newBuilder().setTimestampValue(
                        at.toBuilder().setSeconds(at.getSeconds() + 1)).build()), Instant.now());

        List<StoredDocument> results = runTopLevelFilter("at",
                StructuredQuery.FieldFilter.Operator.NOT_EQUAL, Value.newBuilder().setTimestampValue(at).build());

        assertEquals(List.of(DB + "/documents/customers/different"),
                results.stream().map(StoredDocument::getName).toList());
    }

    @Test
    void notEqualFilterLeavesOutNullAndMissingFields() {
        writeNullAndNaNFixture();
        StructuredQuery.FieldFilter.Operator notEqual = StructuredQuery.FieldFilter.Operator.NOT_EQUAL;

        assertEquals(List.of("nan", "two", "text"), ids(runTopLevelFilter("n", notEqual, intValue(1))));
        assertEquals(List.of("one", "two", "text"), ids(runTopLevelFilter("n", notEqual, dbl(Double.NaN))));
        assertEquals(List.of("nan", "one", "two", "text"), ids(runTopLevelFilter("n", notEqual, NULL)));
    }

    @Test
    void notInFilterLeavesOutNullAndMissingFields() {
        writeNullAndNaNFixture();

        assertEquals(List.of("nan", "two", "text"), ids(runNotIn(intValue(1))));
        assertEquals(List.of("nan", "one"), ids(runNotIn(intValue(2),
                Value.newBuilder().setStringValue("1").build())));
    }

    @Test
    void notInFilterWithANullMatchesNothing() {
        writeNullAndNaNFixture();

        assertEquals(List.of(), ids(runNotIn(NULL)));
        assertEquals(List.of(), ids(runNotIn(intValue(1), NULL)));
    }

    @Test
    void negativeUnaryFiltersLeaveOutNullAndMissingFields() {
        writeNullAndNaNFixture();

        assertEquals(List.of("one", "two", "text"),
                ids(runUnaryFilter(StructuredQuery.UnaryFilter.Operator.IS_NOT_NAN)));
        assertEquals(List.of("nan", "one", "two", "text"),
                ids(runUnaryFilter(StructuredQuery.UnaryFilter.Operator.IS_NOT_NULL)));
        assertEquals(List.of("nan"), ids(runUnaryFilter(StructuredQuery.UnaryFilter.Operator.IS_NAN)));
        assertEquals(List.of("null"), ids(runUnaryFilter(StructuredQuery.UnaryFilter.Operator.IS_NULL)));
    }

    private void writeNullAndNaNFixture() {
        service.applyWrite(topLevelValueDocument("missing", "other", intValue(0)), Instant.now());
        service.applyWrite(topLevelValueDocument("null", "n", NULL), Instant.now());
        service.applyWrite(topLevelValueDocument("nan", "n", dbl(Double.NaN)), Instant.now());
        service.applyWrite(topLevelValueDocument("one", "n", intValue(1)), Instant.now());
        service.applyWrite(topLevelValueDocument("two", "n", intValue(2)), Instant.now());
        service.applyWrite(topLevelValueDocument("text", "n",
                Value.newBuilder().setStringValue("1").build()), Instant.now());
    }

    private List<StoredDocument> runNotIn(Value... values) {
        return runTopLevelFilter("n", StructuredQuery.FieldFilter.Operator.NOT_IN, Value.newBuilder()
                .setArrayValue(ArrayValue.newBuilder().addAllValues(List.of(values))).build());
    }

    private List<StoredDocument> runUnaryFilter(StructuredQuery.UnaryFilter.Operator operator) {
        return service.runQuery(DB + "/documents", StructuredQuery.newBuilder()
                .addFrom(StructuredQuery.CollectionSelector.newBuilder().setCollectionId("customers"))
                .setWhere(StructuredQuery.Filter.newBuilder()
                        .setUnaryFilter(StructuredQuery.UnaryFilter.newBuilder()
                                .setField(StructuredQuery.FieldReference.newBuilder().setFieldPath("n"))
                                .setOp(operator)))
                .build());
    }

    @Test
    void timestampValueIsRoundedDownToMicrosecondsOnWrite() {
        Timestamp at = Timestamp.newBuilder().setSeconds(1756555200).setNanos(123_456_789).build();
        Value nested = Value.newBuilder().setArrayValue(ArrayValue.newBuilder()
                .addValues(Value.newBuilder().setTimestampValue(at))).build();
        Document doc = Document.newBuilder()
                .setName(DOC_NAME)
                .putFields("at", Value.newBuilder().setTimestampValue(at).build())
                .putFields("history", nested)
                .build();
        service.applyWrite(Write.newBuilder().setUpdate(doc).build(), Instant.now());

        StoredDocument stored = service.getDocument(DOC_NAME).orElseThrow();

        Timestamp expected = at.toBuilder().setNanos(123_456_000).build();
        assertEquals(expected, stored.getFields().get("at").toProto().getTimestampValue());
        assertEquals(expected, stored.getFields().get("history").toProto()
                .getArrayValue().getValues(0).getTimestampValue());
    }

    @Test
    void timestampFiltersIgnorePrecisionBelowMicroseconds() {
        writeSubMicrosecondTimestampFixture();
        Value probe = timestamp(1756555200, 456);

        assertEquals(List.of("written"), ids(runTopLevelFilter("at",
                StructuredQuery.FieldFilter.Operator.EQUAL, probe)));
        assertEquals(List.of("nextMicro"), ids(runTopLevelFilter("at",
                StructuredQuery.FieldFilter.Operator.NOT_EQUAL, probe)));
        assertEquals(List.of(), ids(runTopLevelFilter("at",
                StructuredQuery.FieldFilter.Operator.LESS_THAN, probe)));
        assertEquals(List.of("written", "nextMicro"), ids(runTopLevelFilter("at",
                StructuredQuery.FieldFilter.Operator.GREATER_THAN_OR_EQUAL, probe)));
    }

    @Test
    void timestampCursorIgnoresPrecisionBelowMicroseconds() {
        writeSubMicrosecondTimestampFixture();
        StructuredQuery query = StructuredQuery.newBuilder()
                .addFrom(StructuredQuery.CollectionSelector.newBuilder()
                        .setCollectionId("customers").build())
                .addOrderBy(StructuredQuery.Order.newBuilder()
                        .setField(StructuredQuery.FieldReference.newBuilder().setFieldPath("at"))
                        .setDirection(StructuredQuery.Direction.ASCENDING))
                .setStartAt(Cursor.newBuilder().addValues(timestamp(1756555200, 456)).setBefore(true))
                .build();

        assertEquals(List.of("written", "nextMicro"), ids(service.runQuery(DB + "/documents", query)));
    }

    @Test
    void serverTimestampIsStoredAtMicrosecondsAndMatchesItsReadBackValue() {
        String name = DB + "/documents/customers/stamped";
        service.applyWrite(Write.newBuilder()
                .setUpdate(Document.newBuilder().setName(name))
                .addUpdateTransforms(DocumentTransform.FieldTransform.newBuilder()
                        .setFieldPath("at")
                        .setSetToServerValue(DocumentTransform.FieldTransform.ServerValue.REQUEST_TIME))
                .build(), Instant.ofEpochSecond(1756555200, 123_456_789));

        Value readBack = service.getDocument(name).orElseThrow().getFields().get("at").toProto();

        assertEquals(List.of("stamped"), ids(runTopLevelFilter("at",
                StructuredQuery.FieldFilter.Operator.EQUAL, readBack)));
        assertEquals(123_456_000, readBack.getTimestampValue().getNanos());
    }

    @Test
    void storedTimestampWithNanosecondsMatchesItsOwnReadBackValue() {
        storeTimestampDocument("legacy", Instant.ofEpochSecond(1756555200, 123_456_789));
        Value readBack = service.getDocument(DB + "/documents/customers/legacy").orElseThrow()
                .getFields().get("at").toProto();

        assertEquals(List.of("legacy"), ids(runTopLevelFilter("at",
                StructuredQuery.FieldFilter.Operator.EQUAL, readBack)));
        assertEquals(List.of("legacy"), ids(runTopLevelFilter("at",
                StructuredQuery.FieldFilter.Operator.LESS_THAN_OR_EQUAL, readBack)));
        StructuredQuery endAt = StructuredQuery.newBuilder()
                .addFrom(StructuredQuery.CollectionSelector.newBuilder()
                        .setCollectionId("customers").build())
                .addOrderBy(StructuredQuery.Order.newBuilder()
                        .setField(StructuredQuery.FieldReference.newBuilder().setFieldPath("at"))
                        .setDirection(StructuredQuery.Direction.ASCENDING))
                .setEndAt(Cursor.newBuilder().addValues(readBack).setBefore(false))
                .build();
        assertEquals(List.of("legacy"), ids(service.runQuery(DB + "/documents", endAt)));
    }

    @Test
    void serverTimestampsStoredInTheSameMicrosecondSortAsEqual() {
        storeTimestampDocument("a", Instant.ofEpochSecond(1756555200, 123_456_700));
        storeTimestampDocument("b", Instant.ofEpochSecond(1756555200, 123_456_200));

        assertEquals(List.of("a", "b"), ids(orderByTimestampThenName(StructuredQuery.Direction.ASCENDING)));
        assertEquals(List.of("b", "a"), ids(orderByTimestampThenName(StructuredQuery.Direction.DESCENDING)));
    }

    /** Stores a timestamp with its nanoseconds intact, as a document persisted before truncation was. */
    private void storeTimestampDocument(String id, Instant at) {
        String name = DB + "/documents/customers/" + id;
        StoredValue value = new StoredValue();
        value.setType("timestamp");
        value.setStringValue(at.toString());
        storage.put(name, new StoredDocument(name, at.toString(), at.toString(), Map.of("at", value)));
    }

    private List<StoredDocument> orderByTimestampThenName(StructuredQuery.Direction nameDirection) {
        StructuredQuery query = StructuredQuery.newBuilder()
                .addFrom(StructuredQuery.CollectionSelector.newBuilder()
                        .setCollectionId("customers").build())
                .addOrderBy(StructuredQuery.Order.newBuilder()
                        .setField(StructuredQuery.FieldReference.newBuilder().setFieldPath("at"))
                        .setDirection(StructuredQuery.Direction.ASCENDING))
                .addOrderBy(StructuredQuery.Order.newBuilder()
                        .setField(StructuredQuery.FieldReference.newBuilder().setFieldPath("__name__"))
                        .setDirection(nameDirection))
                .build();
        return service.runQuery(DB + "/documents", query);
    }

    private void writeSubMicrosecondTimestampFixture() {
        service.applyWrite(topLevelValueDocument("written", "at", timestamp(1756555200, 123)), Instant.now());
        service.applyWrite(topLevelValueDocument("nextMicro", "at", timestamp(1756555200, 1_000)), Instant.now());
    }

    private static Value timestamp(long seconds, int nanos) {
        return Value.newBuilder()
                .setTimestampValue(Timestamp.newBuilder().setSeconds(seconds).setNanos(nanos))
                .build();
    }

    @Test
    void geoPointValueReadsBackUnchanged() {
        LatLng at = LatLng.newBuilder().setLatitude(37.422).setLongitude(-122.084).build();
        Document doc = Document.newBuilder()
                .setName(DOC_NAME)
                .putFields("at", Value.newBuilder().setGeoPointValue(at).build())
                .build();
        service.applyWrite(Write.newBuilder().setUpdate(doc).build(), Instant.now());

        Value stored = service.getDocument(DOC_NAME).orElseThrow().getFields().get("at").toProto();

        assertEquals(Value.ValueTypeCase.GEO_POINT_VALUE, stored.getValueTypeCase());
        assertEquals(37.422, stored.getGeoPointValue().getLatitude());
        assertEquals(-122.084, stored.getGeoPointValue().getLongitude());
    }

    @Test
    void orderByGeoPointSortsByLatitudeThenLongitude() {
        writeGeoPointFixture();

        assertEquals(List.of("south", "origin", "west", "east"),
                ids(runGeoPointOrder(StructuredQuery.Direction.ASCENDING, null)));
        assertEquals(List.of("east", "west", "origin", "south"),
                ids(runGeoPointOrder(StructuredQuery.Direction.DESCENDING, null)));
    }

    @Test
    void geoPointCursorStartsAfterTheCursorPoint() {
        writeGeoPointFixture();

        Cursor startAfterWest = Cursor.newBuilder().addValues(geoPoint(10, -5)).setBefore(false).build();

        assertEquals(List.of("east"),
                ids(runGeoPointOrder(StructuredQuery.Direction.ASCENDING, startAfterWest)));
    }

    @Test
    void rangeFiltersOnGeoPointCompareLatitudeThenLongitude() {
        writeGeoPointFixture();
        service.applyWrite(topLevelValueDocument("text", "at",
                Value.newBuilder().setStringValue("10,-5").build()), Instant.now());

        assertEquals(Set.of("east"), Set.copyOf(ids(runTopLevelFilter("at",
                StructuredQuery.FieldFilter.Operator.GREATER_THAN, geoPoint(10, -5)))));
        assertEquals(Set.of("west", "east"), Set.copyOf(ids(runTopLevelFilter("at",
                StructuredQuery.FieldFilter.Operator.GREATER_THAN_OR_EQUAL, geoPoint(10, -5)))));
        assertEquals(Set.of("south"), Set.copyOf(ids(runTopLevelFilter("at",
                StructuredQuery.FieldFilter.Operator.LESS_THAN, geoPoint(0, 0)))));
        assertEquals(Set.of("south", "origin"), Set.copyOf(ids(runTopLevelFilter("at",
                StructuredQuery.FieldFilter.Operator.LESS_THAN_OR_EQUAL, geoPoint(0, 0)))));
    }

    @Test
    void orderByMixedTypesFollowsFirestoreTypeOrder() {
        List<String> ascending = List.of("null", "bool", "number", "timestamp", "string",
                "bytes", "reference", "geo", "array", "map");
        service.applyWrite(topLevelValueDocument("map", "v", mapOf("k", intValue(1))), Instant.now());
        service.applyWrite(topLevelValueDocument("string", "v",
                Value.newBuilder().setStringValue("a").build()), Instant.now());
        service.applyWrite(topLevelValueDocument("null", "v",
                Value.newBuilder().setNullValue(NullValue.NULL_VALUE).build()), Instant.now());
        service.applyWrite(topLevelValueDocument("geo", "v", geoPoint(1, 1)), Instant.now());
        service.applyWrite(topLevelValueDocument("number", "v", intValue(7)), Instant.now());
        service.applyWrite(topLevelValueDocument("array", "v", stringArray("a")), Instant.now());
        service.applyWrite(topLevelValueDocument("bytes", "v",
                Value.newBuilder().setBytesValue(ByteString.copyFromUtf8("a")).build()), Instant.now());
        service.applyWrite(topLevelValueDocument("timestamp", "v", timestamp(1, 0)), Instant.now());
        service.applyWrite(topLevelValueDocument("reference", "v",
                Value.newBuilder().setReferenceValue(DB + "/documents/customers/x").build()), Instant.now());
        service.applyWrite(topLevelValueDocument("bool", "v",
                Value.newBuilder().setBooleanValue(true).build()), Instant.now());

        assertEquals(ascending, ids(runOrder("v", StructuredQuery.Direction.ASCENDING, null)));
        assertEquals(ascending.reversed(), ids(runOrder("v", StructuredQuery.Direction.DESCENDING, null)));
    }

    @Test
    void startAtOnBytesPositionsTheCursorInsteadOfMatchingEverything() {
        service.applyWrite(topLevelValueDocument("low", "b", bytesOf(0x01)), Instant.now());
        service.applyWrite(topLevelValueDocument("mid", "b", bytesOf(0x7f)), Instant.now());
        service.applyWrite(topLevelValueDocument("high", "b", bytesOf(0x80)), Instant.now());

        Cursor startAtMid = Cursor.newBuilder().addValues(bytesOf(0x7f)).setBefore(true).build();
        assertEquals(List.of("mid", "high"), ids(runOrder("b", StructuredQuery.Direction.ASCENDING, startAtMid)));
    }

    @Test
    void cursorOnMixedTypesSkipsLowerTypeRanks() {
        service.applyWrite(topLevelValueDocument("number", "v", intValue(99)), Instant.now());
        service.applyWrite(topLevelValueDocument("bool", "v",
                Value.newBuilder().setBooleanValue(true).build()), Instant.now());
        service.applyWrite(topLevelValueDocument("string", "v",
                Value.newBuilder().setStringValue("m").build()), Instant.now());
        service.applyWrite(topLevelValueDocument("array", "v", stringArray("a")), Instant.now());

        Cursor startAtA = Cursor.newBuilder()
                .addValues(Value.newBuilder().setStringValue("a")).setBefore(true).build();
        assertEquals(List.of("string", "array"),
                ids(runOrder("v", StructuredQuery.Direction.ASCENDING, startAtA)));
    }

    @Test
    void orderByNameComparesPathSegments() {
        service.applyWrite(upsert(DB + "/documents/p/a-b/sub/s1", "k", "v"), Instant.now());
        service.applyWrite(upsert(DB + "/documents/p/a/sub/s1", "k", "v"), Instant.now());

        List<String> names = service.runQuery(DB + "/documents", collectionGroupQuery("sub")
                        .addOrderBy(StructuredQuery.Order.newBuilder()
                                .setField(StructuredQuery.FieldReference.newBuilder().setFieldPath("__name__")))
                        .build())
                .stream().map(StoredDocument::getName).toList();
        assertEquals(List.of(DB + "/documents/p/a/sub/s1", DB + "/documents/p/a-b/sub/s1"), names);
    }

    @Test
    void rangeFiltersAgainstNaNMatchNothing() {
        service.applyWrite(topLevelValueDocument("one", "n", dbl(1.0)), Instant.now());
        service.applyWrite(topLevelValueDocument("nan", "n", dbl(Double.NaN)), Instant.now());
        service.applyWrite(topLevelValueDocument("two", "n", intValue(2)), Instant.now());

        assertEquals(List.of(), ids(runTopLevelFilter("n",
                StructuredQuery.FieldFilter.Operator.LESS_THAN, dbl(Double.NaN))));
        assertEquals(List.of(), ids(runTopLevelFilter("n",
                StructuredQuery.FieldFilter.Operator.GREATER_THAN_OR_EQUAL, dbl(Double.NaN))));
        assertEquals(Set.of("one", "two"), Set.copyOf(ids(runTopLevelFilter("n",
                StructuredQuery.FieldFilter.Operator.GREATER_THAN, dbl(Double.NEGATIVE_INFINITY)))));
    }

    @Test
    void rangeFiltersOnBytesCompareUnsignedAndSkipOtherTypes() {
        service.applyWrite(topLevelValueDocument("mid", "b", bytesOf(0x7f)), Instant.now());
        service.applyWrite(topLevelValueDocument("high", "b", bytesOf(0x80)), Instant.now());
        service.applyWrite(topLevelValueDocument("text", "b",
                Value.newBuilder().setStringValue("zzz").build()), Instant.now());

        assertEquals(List.of("high"), ids(runTopLevelFilter("b",
                StructuredQuery.FieldFilter.Operator.GREATER_THAN, bytesOf(0x7f))));
    }

    private List<StoredDocument> runOrder(String field, StructuredQuery.Direction direction, Cursor startAt) {
        StructuredQuery.Builder query = StructuredQuery.newBuilder()
                .addFrom(StructuredQuery.CollectionSelector.newBuilder()
                        .setCollectionId("customers").build())
                .addOrderBy(StructuredQuery.Order.newBuilder()
                        .setField(StructuredQuery.FieldReference.newBuilder().setFieldPath(field))
                        .setDirection(direction));
        if (startAt != null) {
            query.setStartAt(startAt);
        }
        return service.runQuery(DB + "/documents", query.build());
    }

    private static Value bytesOf(int... values) {
        byte[] raw = new byte[values.length];
        for (int i = 0; i < values.length; i++) {
            raw[i] = (byte) values[i];
        }
        return Value.newBuilder().setBytesValue(ByteString.copyFrom(raw)).build();
    }

    private void writeGeoPointFixture() {
        service.applyWrite(topLevelValueDocument("east", "at", geoPoint(10, 5)), Instant.now());
        service.applyWrite(topLevelValueDocument("origin", "at", geoPoint(0, 0)), Instant.now());
        service.applyWrite(topLevelValueDocument("south", "at", geoPoint(-20, 50)), Instant.now());
        service.applyWrite(topLevelValueDocument("west", "at", geoPoint(10, -5)), Instant.now());
    }

    private List<StoredDocument> runGeoPointOrder(StructuredQuery.Direction direction, Cursor startAt) {
        StructuredQuery.Builder query = StructuredQuery.newBuilder()
                .addFrom(StructuredQuery.CollectionSelector.newBuilder()
                        .setCollectionId("customers").build())
                .addOrderBy(StructuredQuery.Order.newBuilder()
                        .setField(StructuredQuery.FieldReference.newBuilder().setFieldPath("at"))
                        .setDirection(direction));
        if (startAt != null) {
            query.setStartAt(startAt);
        }
        return service.runQuery(DB + "/documents", query.build());
    }

    private static Value geoPoint(double latitude, double longitude) {
        return Value.newBuilder()
                .setGeoPointValue(LatLng.newBuilder().setLatitude(latitude).setLongitude(longitude))
                .build();
    }

    @Test
    void aNameCursorNamingTheProjectByNumberPositionsAmongDocumentsStoredUnderTheId() {
        String byNumber = "projects/123456789012/databases/(default)/documents";
        service = new FirestoreService(storage, name -> name.replace("projects/123456789012/", "projects/p1/"));
        for (String id : List.of("a", "b", "c")) {
            service.applyWrite(Write.newBuilder().setUpdate(Document.newBuilder()
                    .setName(byNumber + "/customers/" + id)).build(), Instant.now());
        }
        Value b = Value.newBuilder().setReferenceValue(byNumber + "/customers/b").build();
        StructuredQuery.Builder byName = StructuredQuery.newBuilder()
                .addFrom(StructuredQuery.CollectionSelector.newBuilder().setCollectionId("customers"))
                .addOrderBy(StructuredQuery.Order.newBuilder()
                        .setField(StructuredQuery.FieldReference.newBuilder().setFieldPath("__name__")));

        assertEquals(List.of("c"), ids(service.runQuery(byNumber,
                byName.clone().setStartAt(Cursor.newBuilder().addValues(b)).build())));
        assertEquals(List.of("a", "b"), ids(service.runQuery(byNumber,
                byName.clone().setEndAt(Cursor.newBuilder().addValues(b)).build())));
    }

    @Test
    void documentsSavedUnderAProjectNumberMoveToTheProjectIdAtStartup() {
        String byNumber = "projects/123456789012/databases/(default)/documents/customers/";
        String byId = DB + "/documents/customers/";
        storage.put(byNumber + "old", new StoredDocument(byNumber + "old", "2026-01-01T00:00:00Z",
                "2026-01-02T00:00:00Z", Map.of("v", StoredValue.fromProto(
                        Value.newBuilder().setStringValue("saved").build()))));
        storage.put(byNumber + "both", new StoredDocument(byNumber + "both", "t", "t", Map.of()));
        storage.put(byId + "both", new StoredDocument(byId + "both", "t", "t", Map.of()));
        service = new FirestoreService(storage, name -> name.replace("projects/123456789012/", "projects/p1/"));

        assertEquals(1, service.renameNumberNamedDocuments());

        StoredDocument moved = service.getDocument(byNumber + "old").orElseThrow();
        assertEquals(byId + "old", moved.getName());
        assertEquals("2026-01-01T00:00:00Z", moved.getCreateTime());
        assertEquals("saved", moved.getFields().get("v").getStringValue());
        assertTrue(storage.get(byNumber + "old").isEmpty());
        assertTrue(storage.get(byNumber + "both").isPresent());
        assertEquals(List.of("both", "old"), ids(service.listDocuments(DB + "/documents", "customers", "")));
        assertEquals(0, service.renameNumberNamedDocuments());
    }

    private static List<String> ids(List<StoredDocument> docs) {
        return docs.stream().map(d -> d.getName().substring(d.getName().lastIndexOf('/') + 1)).toList();
    }

    @Test
    void equalFilterMatchesBytesReadBackFromDocument() {
        ByteString payload = ByteString.copyFromUtf8("secret");
        service.applyWrite(topLevelValueDocument("matching", "blob",
                Value.newBuilder().setBytesValue(payload).build()), Instant.now());
        service.applyWrite(topLevelValueDocument("different", "blob",
                Value.newBuilder().setBytesValue(ByteString.copyFromUtf8("other")).build()), Instant.now());

        List<StoredDocument> results = runTopLevelFilter("blob",
                StructuredQuery.FieldFilter.Operator.EQUAL, Value.newBuilder().setBytesValue(payload).build());

        assertEquals(List.of(DB + "/documents/customers/matching"),
                results.stream().map(StoredDocument::getName).toList());
    }

    @Test
    void equalFilterOnOutOfRangeTimestampDoesNotThrow() {
        Timestamp at = Timestamp.newBuilder().setSeconds(1756555200).build();
        service.applyWrite(topLevelValueDocument("matching", "at",
                Value.newBuilder().setTimestampValue(at).build()), Instant.now());

        List<StoredDocument> results = runTopLevelFilter("at", StructuredQuery.FieldFilter.Operator.EQUAL,
                Value.newBuilder().setTimestampValue(
                        Timestamp.newBuilder().setSeconds(Long.MAX_VALUE)).build());

        assertEquals(List.of(), results);
    }

    @Test
    void inFilterMatchesTimestampReadBackFromDocument() {
        Timestamp at = Timestamp.newBuilder().setSeconds(1756555200).build();
        service.applyWrite(topLevelValueDocument("matching", "at",
                Value.newBuilder().setTimestampValue(at).build()), Instant.now());
        service.applyWrite(topLevelValueDocument("different", "at",
                Value.newBuilder().setTimestampValue(
                        at.toBuilder().setSeconds(at.getSeconds() + 1)).build()), Instant.now());

        List<StoredDocument> results = runTopLevelFilter("at", StructuredQuery.FieldFilter.Operator.IN,
                Value.newBuilder().setArrayValue(ArrayValue.newBuilder()
                        .addValues(Value.newBuilder().setTimestampValue(at))).build());

        assertEquals(List.of(DB + "/documents/customers/matching"),
                results.stream().map(StoredDocument::getName).toList());
    }

    @Test
    void notInFilterExcludesMatchingTimestampInsteadOfMatchingEverything() {
        Timestamp at = Timestamp.newBuilder().setSeconds(1756555200).build();
        service.applyWrite(topLevelValueDocument("matching", "at",
                Value.newBuilder().setTimestampValue(at).build()), Instant.now());
        service.applyWrite(topLevelValueDocument("different", "at",
                Value.newBuilder().setTimestampValue(
                        at.toBuilder().setSeconds(at.getSeconds() + 1)).build()), Instant.now());

        List<StoredDocument> results = runTopLevelFilter("at", StructuredQuery.FieldFilter.Operator.NOT_IN,
                Value.newBuilder().setArrayValue(ArrayValue.newBuilder()
                        .addValues(Value.newBuilder().setTimestampValue(at))).build());

        assertEquals(List.of(DB + "/documents/customers/different"),
                results.stream().map(StoredDocument::getName).toList());
    }

    @Test
    void arrayContainsFilterMatchesTimestampElement() {
        Timestamp at = Timestamp.newBuilder().setSeconds(1756555200).build();
        service.applyWrite(topLevelValueDocument("matching", "history", Value.newBuilder()
                .setArrayValue(ArrayValue.newBuilder().addValues(Value.newBuilder().setTimestampValue(at)))
                .build()), Instant.now());
        service.applyWrite(topLevelValueDocument("different", "history", Value.newBuilder()
                .setArrayValue(ArrayValue.newBuilder().addValues(Value.newBuilder().setTimestampValue(
                        at.toBuilder().setSeconds(at.getSeconds() + 1))))
                .build()), Instant.now());

        List<StoredDocument> results = runTopLevelFilter("history",
                StructuredQuery.FieldFilter.Operator.ARRAY_CONTAINS, Value.newBuilder().setTimestampValue(at).build());

        assertEquals(List.of(DB + "/documents/customers/matching"),
                results.stream().map(StoredDocument::getName).toList());
    }

    @Test
    void arrayContainsAnyFilterMatchesTimestampElement() {
        Timestamp at = Timestamp.newBuilder().setSeconds(1756555200).build();
        service.applyWrite(topLevelValueDocument("matching", "history", Value.newBuilder()
                .setArrayValue(ArrayValue.newBuilder().addValues(Value.newBuilder().setTimestampValue(at)))
                .build()), Instant.now());
        service.applyWrite(topLevelValueDocument("different", "history", Value.newBuilder()
                .setArrayValue(ArrayValue.newBuilder().addValues(Value.newBuilder().setTimestampValue(
                        at.toBuilder().setSeconds(at.getSeconds() + 1))))
                .build()), Instant.now());

        List<StoredDocument> results = runTopLevelFilter("history",
                StructuredQuery.FieldFilter.Operator.ARRAY_CONTAINS_ANY,
                Value.newBuilder().setArrayValue(ArrayValue.newBuilder()
                        .addValues(Value.newBuilder().setTimestampValue(at))).build());

        assertEquals(List.of(DB + "/documents/customers/matching"),
                results.stream().map(StoredDocument::getName).toList());
    }

    @Test
    void arrayUnionDoesNotDuplicateMatchingTimestampElement() {
        Timestamp at = Timestamp.newBuilder().setSeconds(1756555200).build();
        String name = DB + "/documents/customers/union-target";
        service.applyWrite(topLevelValueDocument("union-target", "history", Value.newBuilder()
                .setArrayValue(ArrayValue.newBuilder().addValues(Value.newBuilder().setTimestampValue(at)))
                .build()), Instant.now());

        service.applyWrite(Write.newBuilder()
                .setTransform(DocumentTransform.newBuilder()
                        .setDocument(name)
                        .addFieldTransforms(DocumentTransform.FieldTransform.newBuilder()
                                .setFieldPath("history")
                                .setAppendMissingElements(ArrayValue.newBuilder()
                                        .addValues(Value.newBuilder().setTimestampValue(at)))))
                .build(), Instant.now());

        StoredValue history = service.getDocument(name).orElseThrow().getFields().get("history");
        assertEquals(1, history.getArrayValue().size());
    }

    @Test
    void arrayRemoveRemovesMatchingBytesElement() {
        ByteString payload = ByteString.copyFromUtf8("secret");
        String name = DB + "/documents/customers/remove-target";
        service.applyWrite(topLevelValueDocument("remove-target", "blobs", Value.newBuilder()
                .setArrayValue(ArrayValue.newBuilder().addValues(Value.newBuilder().setBytesValue(payload)))
                .build()), Instant.now());

        service.applyWrite(Write.newBuilder()
                .setTransform(DocumentTransform.newBuilder()
                        .setDocument(name)
                        .addFieldTransforms(DocumentTransform.FieldTransform.newBuilder()
                                .setFieldPath("blobs")
                                .setRemoveAllFromArray(ArrayValue.newBuilder()
                                        .addValues(Value.newBuilder().setBytesValue(payload)))))
                .build(), Instant.now());

        StoredValue blobs = service.getDocument(name).orElseThrow().getFields().get("blobs");
        assertEquals(0, blobs.getArrayValue().size());
    }

    @Test
    void equalityFilterMatchesArrayValue() {
        service.applyWrite(topLevelValueDocument("matching", "tags", stringArray("a", "b")), Instant.now());
        service.applyWrite(topLevelValueDocument("reordered", "tags", stringArray("b", "a")), Instant.now());
        service.applyWrite(topLevelValueDocument("longer", "tags", stringArray("a", "b", "c")), Instant.now());

        List<StoredDocument> results = runTopLevelFilter("tags",
                StructuredQuery.FieldFilter.Operator.EQUAL, stringArray("a", "b"));

        assertEquals(List.of(DB + "/documents/customers/matching"),
                results.stream().map(StoredDocument::getName).toList());
    }

    @Test
    void notEqualFilterExcludesMatchingMapValue() {
        Value address = Value.newBuilder().setMapValue(MapValue.newBuilder()
                .putFields("city", Value.newBuilder().setStringValue("Lisbon").build())
                .putFields("zip", Value.newBuilder().setIntegerValue(1000).build())).build();
        Value other = Value.newBuilder().setMapValue(MapValue.newBuilder()
                .putFields("city", Value.newBuilder().setStringValue("Porto").build())
                .putFields("zip", Value.newBuilder().setIntegerValue(1000).build())).build();
        service.applyWrite(topLevelValueDocument("matching", "address", address), Instant.now());
        service.applyWrite(topLevelValueDocument("different", "address", other), Instant.now());

        List<StoredDocument> results = runTopLevelFilter("address",
                StructuredQuery.FieldFilter.Operator.NOT_EQUAL, address);

        assertEquals(List.of(DB + "/documents/customers/different"),
                results.stream().map(StoredDocument::getName).toList());
    }

    @Test
    void arrayUnionSkipsElementAlreadyPresent() {
        String name = DB + "/documents/customers/union-string";
        service.applyWrite(topLevelValueDocument("union-string", "tags", stringArray()), Instant.now());

        service.applyWrite(appendMissing(name, "tags", Value.newBuilder().setStringValue("x").build()), Instant.now());
        service.applyWrite(appendMissing(name, "tags", Value.newBuilder().setStringValue("x").build()), Instant.now());

        StoredValue tags = service.getDocument(name).orElseThrow().getFields().get("tags");
        assertEquals(1, tags.getArrayValue().size());
    }

    @Test
    void arrayUnionSkipsMapElementAlreadyPresent() {
        String name = DB + "/documents/customers/union-map";
        Value entry = Value.newBuilder().setMapValue(MapValue.newBuilder()
                .putFields("id", Value.newBuilder().setStringValue("x").build())).build();
        service.applyWrite(topLevelValueDocument("union-map", "entries", Value.newBuilder()
                .setArrayValue(ArrayValue.newBuilder().addValues(entry)).build()), Instant.now());

        service.applyWrite(appendMissing(name, "entries", entry), Instant.now());

        StoredValue entries = service.getDocument(name).orElseThrow().getFields().get("entries");
        assertEquals(1, entries.getArrayValue().size());
    }

    @Test
    void arrayUnionTreatsIntegerAndDoubleAsEqual() {
        String name = DB + "/documents/customers/union-number";
        service.applyWrite(topLevelValueDocument("union-number", "vals", Value.newBuilder()
                .setArrayValue(ArrayValue.newBuilder().addValues(Value.newBuilder().setIntegerValue(3))).build()),
                Instant.now());

        service.applyWrite(appendMissing(name, "vals", Value.newBuilder().setDoubleValue(3.0).build()), Instant.now());

        List<StoredValue> vals = service.getDocument(name).orElseThrow().getFields().get("vals").getArrayValue();
        assertEquals(1, vals.size());
        assertEquals("integer", vals.get(0).getType());
        assertEquals(3L, vals.get(0).getIntegerValue());
        assertTrue(vals.get(0).matchesEqual(StoredValue.fromProto(Value.newBuilder().setDoubleValue(3.0).build())));
    }

    @Test
    void numericEqualityIsExactAcrossIntegerAndDouble() {
        // 2^53 + 1 has no double representation; the nearest double is 2^53.
        assertTrue(matches(integer(9007199254740992L), dbl(9007199254740992.0)));
        assertTrue(matches(dbl(9007199254740992.0), integer(9007199254740992L)));
        assertFalse(matches(integer(9007199254740993L), dbl(9007199254740992.0)));
        assertFalse(matches(dbl(9007199254740992.0), integer(9007199254740993L)));
        assertFalse(matches(integer(Long.MAX_VALUE), dbl(9.223372036854775807E18)));
        assertFalse(matches(integer(3), dbl(3.5)));
    }

    @Test
    void numericEqualityHandlesSignedZeroNaNAndInfinity() {
        assertTrue(matches(dbl(-0.0), dbl(0.0)));
        assertTrue(matches(dbl(0.0), dbl(-0.0)));
        assertTrue(matches(integer(0), dbl(-0.0)));
        assertTrue(matches(dbl(-0.0), integer(0)));

        // NaN matches only NaN.
        assertTrue(matches(dbl(Double.NaN), dbl(Double.NaN)));
        assertFalse(matches(dbl(Double.NaN), dbl(0.0)));
        assertFalse(matches(dbl(0.0), dbl(Double.NaN)));
        assertFalse(matches(integer(0), dbl(Double.NaN)));
        assertFalse(matches(dbl(Double.NaN), integer(0)));

        assertTrue(matches(dbl(Double.POSITIVE_INFINITY), dbl(Double.POSITIVE_INFINITY)));
        assertFalse(matches(dbl(Double.POSITIVE_INFINITY), dbl(Double.NEGATIVE_INFINITY)));
        assertFalse(matches(integer(Long.MAX_VALUE), dbl(Double.POSITIVE_INFINITY)));
        assertFalse(matches(dbl(Double.POSITIVE_INFINITY), integer(Long.MAX_VALUE)));
    }

    @Test
    void numericEdgeCasesApplyInsideArraysAndMaps() {
        Value intArray = Value.newBuilder().setArrayValue(ArrayValue.newBuilder()
                .addValues(integer(3)).addValues(integer(0))).build();
        Value doubleArray = Value.newBuilder().setArrayValue(ArrayValue.newBuilder()
                .addValues(dbl(3.0)).addValues(dbl(-0.0))).build();
        Value nanArray = Value.newBuilder().setArrayValue(ArrayValue.newBuilder()
                .addValues(dbl(Double.NaN))).build();
        Value bigInt = Value.newBuilder().setMapValue(MapValue.newBuilder()
                .putFields("n", integer(9007199254740993L))).build();
        Value bigDouble = Value.newBuilder().setMapValue(MapValue.newBuilder()
                .putFields("n", dbl(9007199254740992.0))).build();

        assertTrue(matches(intArray, doubleArray));
        assertTrue(matches(doubleArray, intArray));
        assertTrue(matches(nanArray, nanArray));
        assertFalse(matches(bigInt, bigDouble));
        assertFalse(matches(bigDouble, bigInt));

        service.applyWrite(topLevelValueDocument("ints", "vals", intArray), Instant.now());
        service.applyWrite(topLevelValueDocument("big", "vals", bigInt), Instant.now());
        assertEquals(List.of(DB + "/documents/customers/ints"),
                runTopLevelFilter("vals", StructuredQuery.FieldFilter.Operator.EQUAL, doubleArray)
                        .stream().map(StoredDocument::getName).toList());
        assertEquals(List.of(),
                runTopLevelFilter("vals", StructuredQuery.FieldFilter.Operator.EQUAL, bigDouble)
                        .stream().map(StoredDocument::getName).toList());
    }

    private static boolean matches(Value stored, Value query) {
        return StoredValue.fromProto(stored).matchesEqual(query);
    }

    private static Value integer(long value) {
        return Value.newBuilder().setIntegerValue(value).build();
    }

    private static Value dbl(double value) {
        return Value.newBuilder().setDoubleValue(value).build();
    }

    @Test
    void arrayRemoveRemovesMatchingMapElement() {
        String name = DB + "/documents/customers/remove-map";
        Value first = Value.newBuilder().setMapValue(MapValue.newBuilder()
                .putFields("id", Value.newBuilder().setStringValue("a").build())).build();
        Value second = Value.newBuilder().setMapValue(MapValue.newBuilder()
                .putFields("id", Value.newBuilder().setStringValue("b").build())).build();
        service.applyWrite(topLevelValueDocument("remove-map", "entries", Value.newBuilder()
                .setArrayValue(ArrayValue.newBuilder().addValues(first).addValues(second)).build()), Instant.now());

        service.applyWrite(Write.newBuilder()
                .setTransform(DocumentTransform.newBuilder()
                        .setDocument(name)
                        .addFieldTransforms(DocumentTransform.FieldTransform.newBuilder()
                                .setFieldPath("entries")
                                .setRemoveAllFromArray(ArrayValue.newBuilder().addValues(first))))
                .build(), Instant.now());

        StoredValue entries = service.getDocument(name).orElseThrow().getFields().get("entries");
        assertEquals(1, entries.getArrayValue().size());
        assertEquals("b", entries.getArrayValue().get(0).getMapValue().get("id").getStringValue());
    }

    private Value stringArray(String... values) {
        ArrayValue.Builder array = ArrayValue.newBuilder();
        for (String value : values) {
            array.addValues(Value.newBuilder().setStringValue(value));
        }
        return Value.newBuilder().setArrayValue(array).build();
    }

    private Write appendMissing(String name, String fieldPath, Value element) {
        return Write.newBuilder()
                .setTransform(DocumentTransform.newBuilder()
                        .setDocument(name)
                        .addFieldTransforms(DocumentTransform.FieldTransform.newBuilder()
                                .setFieldPath(fieldPath)
                                .setAppendMissingElements(ArrayValue.newBuilder().addValues(element))))
                .build();
    }

    @Test
    void nameEqualityFiltersCompareTheDocumentName() {
        for (String id : List.of("a", "b", "c")) {
            service.applyWrite(topLevelValueDocument(id, "n", Value.newBuilder().setIntegerValue(1).build()),
                    Instant.now());
        }

        assertEquals(List.of("b"), ids(runTopLevelFilter("__name__",
                StructuredQuery.FieldFilter.Operator.EQUAL, customerReference("b"))));
        assertEquals(List.of("a", "c"), ids(runTopLevelFilter("__name__",
                StructuredQuery.FieldFilter.Operator.NOT_EQUAL, customerReference("b"))));
        assertEquals(List.of("a", "c"), ids(runTopLevelFilter("__name__",
                StructuredQuery.FieldFilter.Operator.IN, references("a", "c"))));
        assertEquals(List.of("b"), ids(runTopLevelFilter("__name__",
                StructuredQuery.FieldFilter.Operator.NOT_IN, references("a", "c"))));
    }

    @Test
    void nameRangeFiltersCompareTheDocumentName() {
        for (String id : List.of("a", "b", "c")) {
            service.applyWrite(topLevelValueDocument(id, "n", Value.newBuilder().setIntegerValue(1).build()),
                    Instant.now());
        }

        assertEquals(List.of("a"), ids(runTopLevelFilter("__name__",
                StructuredQuery.FieldFilter.Operator.LESS_THAN, customerReference("b"))));
        assertEquals(List.of("a", "b"), ids(runTopLevelFilter("__name__",
                StructuredQuery.FieldFilter.Operator.LESS_THAN_OR_EQUAL, customerReference("b"))));
        assertEquals(List.of("c"), ids(runTopLevelFilter("__name__",
                StructuredQuery.FieldFilter.Operator.GREATER_THAN, customerReference("b"))));
        assertEquals(List.of("b", "c"), ids(runTopLevelFilter("__name__",
                StructuredQuery.FieldFilter.Operator.GREATER_THAN_OR_EQUAL, customerReference("b"))));
    }

    @Test
    void kindlessDescendantQueryBoundedByNameFindsACollectionSubtree() {
        // The shape of the query that recursiveDelete() sends for a collection.
        for (String path : List.of("customers/a", "customers/a/orders/o1", "other/z")) {
            service.applyWrite(Write.newBuilder()
                    .setUpdate(Document.newBuilder().setName(DB + "/documents/" + path)
                            .putFields("n", Value.newBuilder().setIntegerValue(1).build()))
                    .build(), Instant.now());
        }
        String min = "__id-9223372036854775808__";
        StructuredQuery query = StructuredQuery.newBuilder()
                .addFrom(StructuredQuery.CollectionSelector.newBuilder().setAllDescendants(true))
                .setWhere(StructuredQuery.Filter.newBuilder()
                        .setCompositeFilter(StructuredQuery.CompositeFilter.newBuilder()
                                .setOp(StructuredQuery.CompositeFilter.Operator.AND)
                                .addFilters(nameFilter(StructuredQuery.FieldFilter.Operator.GREATER_THAN_OR_EQUAL,
                                        DB + "/documents/customers/" + min))
                                .addFilters(nameFilter(StructuredQuery.FieldFilter.Operator.LESS_THAN,
                                        DB + "/documents/customers\0/" + min))))
                .build();

        List<String> names = service.runQuery(DB + "/documents", query).stream()
                .map(StoredDocument::getName).toList();

        assertEquals(List.of(DB + "/documents/customers/a", DB + "/documents/customers/a/orders/o1"), names);
    }

    private static Value customerReference(String id) {
        return Value.newBuilder().setReferenceValue(DB + "/documents/customers/" + id).build();
    }

    private static Value references(String... ids) {
        ArrayValue.Builder array = ArrayValue.newBuilder();
        for (String id : ids) {
            array.addValues(customerReference(id));
        }
        return Value.newBuilder().setArrayValue(array).build();
    }

    private static StructuredQuery.Filter nameFilter(StructuredQuery.FieldFilter.Operator operator, String name) {
        return StructuredQuery.Filter.newBuilder()
                .setFieldFilter(StructuredQuery.FieldFilter.newBuilder()
                        .setField(StructuredQuery.FieldReference.newBuilder().setFieldPath("__name__"))
                        .setOp(operator)
                        .setValue(Value.newBuilder().setReferenceValue(name)))
                .build();
    }

    private List<StoredDocument> runTopLevelFilter(String fieldPath,
            StructuredQuery.FieldFilter.Operator operator, Value value) {
        StructuredQuery query = StructuredQuery.newBuilder()
                .addFrom(StructuredQuery.CollectionSelector.newBuilder()
                        .setCollectionId("customers").build())
                .setWhere(StructuredQuery.Filter.newBuilder()
                        .setFieldFilter(StructuredQuery.FieldFilter.newBuilder()
                                .setField(StructuredQuery.FieldReference.newBuilder()
                                        .setFieldPath(fieldPath))
                                .setOp(operator)
                                .setValue(value)))
                .build();
        return service.runQuery(DB + "/documents", query);
    }

    private Write topLevelValueDocument(String id, String field, Value value) {
        return Write.newBuilder()
                .setUpdate(Document.newBuilder()
                        .setName(DB + "/documents/customers/" + id)
                        .putFields(field, value)
                        .build())
                .build();
    }

    private List<StoredDocument> runNestedFilter(String fieldPath,
            StructuredQuery.FieldFilter.Operator operator, Value value) {
        StructuredQuery query = StructuredQuery.newBuilder()
                .addFrom(StructuredQuery.CollectionSelector.newBuilder()
                        .setCollectionId("customers").build())
                .setWhere(StructuredQuery.Filter.newBuilder()
                        .setFieldFilter(StructuredQuery.FieldFilter.newBuilder()
                                .setField(StructuredQuery.FieldReference.newBuilder()
                                        .setFieldPath(fieldPath))
                                .setOp(operator)
                                .setValue(value)))
                .build();
        return service.runQuery(DB + "/documents", query);
    }

    private Write nestedValueDocument(String id, String field, Value value) {
        Value billing = Value.newBuilder()
                .setMapValue(MapValue.newBuilder().putFields(field, value))
                .build();
        return Write.newBuilder()
                .setUpdate(Document.newBuilder()
                        .setName(DB + "/documents/customers/" + id)
                        .putFields("billing", billing)
                        .build())
                .build();
    }

    private Write nestedBillingDocument(String id, String stripeCustomerId) {
        Value billing = Value.newBuilder()
                .setMapValue(MapValue.newBuilder()
                        .putFields("stripe_customer_id",
                                Value.newBuilder().setStringValue(stripeCustomerId).build()))
                .build();
        return Write.newBuilder()
                .setUpdate(Document.newBuilder()
                        .setName(DB + "/documents/customers/" + id)
                        .putFields("billing", billing)
                        .build())
                .build();
    }

    @Test
    void collectionGroupQueryMatchesSubcollectionsAtAnyDepth() {
        writeCollectionGroupFixture();

        List<String> names = service.runQuery(DB + "/documents", collectionGroupQuery("sub").build())
                .stream().map(StoredDocument::getName).sorted().toList();

        assertEquals(List.of(
                DB + "/documents/p/1/sub/s1",
                DB + "/documents/p/1/sub/s1/deeper/d1/sub/s3",
                DB + "/documents/p/2/sub/s2",
                DB + "/documents/sub/top"), names);
    }

    @Test
    void collectionGroupQueryIsScopedToParentDocument() {
        writeCollectionGroupFixture();

        List<String> names = service.runQuery(DB + "/documents/p/1", collectionGroupQuery("sub").build())
                .stream().map(StoredDocument::getName).sorted().toList();

        assertEquals(List.of(
                DB + "/documents/p/1/sub/s1",
                DB + "/documents/p/1/sub/s1/deeper/d1/sub/s3"), names);
    }

    @Test
    void collectionGroupQueryAppliesWhereFilter() {
        writeCollectionGroupFixture();

        StructuredQuery query = collectionGroupQuery("sub")
                .setWhere(StructuredQuery.Filter.newBuilder()
                        .setFieldFilter(StructuredQuery.FieldFilter.newBuilder()
                                .setField(StructuredQuery.FieldReference.newBuilder().setFieldPath("k"))
                                .setOp(StructuredQuery.FieldFilter.Operator.EQUAL)
                                .setValue(Value.newBuilder().setStringValue("match"))))
                .build();

        List<String> names = service.runQuery(DB + "/documents", query)
                .stream().map(StoredDocument::getName).sorted().toList();

        assertEquals(List.of(
                DB + "/documents/p/1/sub/s1/deeper/d1/sub/s3",
                DB + "/documents/p/2/sub/s2"), names);
    }

    @Test
    void collectionQueryWithoutAllDescendantsReturnsOnlyImmediateChildren() {
        writeCollectionGroupFixture();

        StructuredQuery query = StructuredQuery.newBuilder()
                .addFrom(StructuredQuery.CollectionSelector.newBuilder().setCollectionId("sub"))
                .build();

        List<String> names = service.runQuery(DB + "/documents/p/1", query)
                .stream().map(StoredDocument::getName).toList();

        assertEquals(List.of(DB + "/documents/p/1/sub/s1"), names);
    }

    private StructuredQuery.Builder collectionGroupQuery(String collectionId) {
        return StructuredQuery.newBuilder()
                .addFrom(StructuredQuery.CollectionSelector.newBuilder()
                        .setCollectionId(collectionId)
                        .setAllDescendants(true));
    }

    private void writeCollectionGroupFixture() {
        service.applyWrite(upsert(DB + "/documents/p/1", "k", "match"), Instant.now());
        service.applyWrite(upsert(DB + "/documents/p/1/sub/s1", "k", "other"), Instant.now());
        service.applyWrite(upsert(DB + "/documents/p/1/sub/s1/deeper/d1", "k", "match"), Instant.now());
        service.applyWrite(upsert(DB + "/documents/p/1/sub/s1/deeper/d1/sub/s3", "k", "match"), Instant.now());
        service.applyWrite(upsert(DB + "/documents/p/2/sub/s2", "k", "match"), Instant.now());
        service.applyWrite(upsert(DB + "/documents/p/2/subway/w1", "k", "match"), Instant.now());
        service.applyWrite(upsert(DB + "/documents/p/2/other/o1", "k", "match"), Instant.now());
        service.applyWrite(upsert(DB + "/documents/sub/top", "k", "other"), Instant.now());
    }

    @Test
    void listCollectionIdsReturnsCollections() {
        Document doc = Document.newBuilder()
                .setName(DB + "/documents/myCollection/docA")
                .build();
        service.applyWrite(Write.newBuilder().setUpdate(doc).build(), Instant.now());

        List<String> ids = service.listCollectionIds(DB + "/documents");
        assertTrue(ids.contains("myCollection"));
    }

    @Test
    void kindlessAllDescendantsQueryReturnsEveryDescendantOfTheParent() {
        writeCollectionGroupFixture();

        StructuredQuery query = StructuredQuery.newBuilder()
                .addFrom(StructuredQuery.CollectionSelector.newBuilder().setAllDescendants(true))
                .build();

        List<String> names = service.runQuery(DB + "/documents/p/1", query)
                .stream().map(StoredDocument::getName).toList();

        assertEquals(List.of(
                DB + "/documents/p/1/sub/s1",
                DB + "/documents/p/1/sub/s1/deeper/d1",
                DB + "/documents/p/1/sub/s1/deeper/d1/sub/s3"), names);
    }

    @Test
    void unorderedQueryReturnsDocumentsByName() {
        service.applyWrite(topLevelValueDocument("c", "v", intValue(1)), Instant.now());
        service.applyWrite(topLevelValueDocument("a", "v", intValue(1)), Instant.now());
        service.applyWrite(topLevelValueDocument("b", "v", intValue(1)), Instant.now());

        StructuredQuery query = StructuredQuery.newBuilder()
                .addFrom(StructuredQuery.CollectionSelector.newBuilder().setCollectionId("customers"))
                .build();

        assertEquals(List.of("a", "b", "c"), ids(service.runQuery(DB + "/documents", query)));
    }

    @Test
    void tiesOnTheOrderedFieldBreakByNameInTheLastDirection() {
        service.applyWrite(topLevelValueDocument("b", "v", intValue(1)), Instant.now());
        service.applyWrite(topLevelValueDocument("c", "v", intValue(2)), Instant.now());
        service.applyWrite(topLevelValueDocument("a", "v", intValue(1)), Instant.now());
        service.applyWrite(topLevelValueDocument("d", "v", intValue(2)), Instant.now());

        assertEquals(List.of("a", "b", "c", "d"),
                ids(runOrder("v", StructuredQuery.Direction.ASCENDING, null)));
        assertEquals(List.of("d", "c", "b", "a"),
                ids(runOrder("v", StructuredQuery.Direction.DESCENDING, null)));
    }

    @Test
    void cursorPastTheOrderedFieldUsesTheImplicitNameOrder() {
        service.applyWrite(topLevelValueDocument("a", "v", intValue(1)), Instant.now());
        service.applyWrite(topLevelValueDocument("b", "v", intValue(1)), Instant.now());
        service.applyWrite(topLevelValueDocument("c", "v", intValue(1)), Instant.now());

        Cursor startAfterA = Cursor.newBuilder()
                .addValues(intValue(1))
                .addValues(Value.newBuilder().setReferenceValue(DB + "/documents/customers/a"))
                .setBefore(false)
                .build();

        assertEquals(List.of("b", "c"), ids(runOrder("v", StructuredQuery.Direction.ASCENDING, startAfterA)));
    }

    @Test
    void nameCursorWithoutOrderByPositionsByName() {
        service.applyWrite(topLevelValueDocument("a", "v", intValue(1)), Instant.now());
        service.applyWrite(topLevelValueDocument("b", "v", intValue(1)), Instant.now());
        service.applyWrite(topLevelValueDocument("c", "v", intValue(1)), Instant.now());

        StructuredQuery query = StructuredQuery.newBuilder()
                .addFrom(StructuredQuery.CollectionSelector.newBuilder().setCollectionId("customers"))
                .setStartAt(Cursor.newBuilder()
                        .addValues(Value.newBuilder().setReferenceValue(DB + "/documents/customers/b"))
                        .setBefore(true))
                .build();

        assertEquals(List.of("b", "c"), ids(service.runQuery(DB + "/documents", query)));
    }

    @Test
    void inequalityFilterWithoutOrderBySortsByTheFilteredField() {
        service.applyWrite(topLevelValueDocument("a", "v", intValue(5)), Instant.now());
        service.applyWrite(topLevelValueDocument("b", "v", intValue(2)), Instant.now());
        service.applyWrite(topLevelValueDocument("c", "v", intValue(3)), Instant.now());
        service.applyWrite(topLevelValueDocument("d", "v", intValue(1)), Instant.now());

        assertEquals(List.of("b", "c", "a"), ids(runTopLevelFilter("v",
                StructuredQuery.FieldFilter.Operator.GREATER_THAN, intValue(1))));
    }

    @Test
    void isNotNullFilterWithoutOrderBySortsByTheFilteredField() {
        service.applyWrite(topLevelValueDocument("a", "v", intValue(5)), Instant.now());
        service.applyWrite(topLevelValueDocument("b", "v", intValue(2)), Instant.now());
        service.applyWrite(topLevelValueDocument("c", "v", Value.newBuilder()
                .setNullValue(NullValue.NULL_VALUE).build()), Instant.now());
        StructuredQuery query = StructuredQuery.newBuilder()
                .addFrom(StructuredQuery.CollectionSelector.newBuilder().setCollectionId("customers").build())
                .setWhere(StructuredQuery.Filter.newBuilder()
                        .setUnaryFilter(StructuredQuery.UnaryFilter.newBuilder()
                                .setField(StructuredQuery.FieldReference.newBuilder().setFieldPath("v"))
                                .setOp(StructuredQuery.UnaryFilter.Operator.IS_NOT_NULL)))
                .build();

        assertEquals(List.of("b", "a"), ids(service.runQuery(DB + "/documents", query)));
    }

    @Test
    void implicitInequalityOrderLeavesOutDocumentsWithoutTheField() {
        service.applyWrite(fieldsDocument("d1", "a", intValue(2)), Instant.now());
        service.applyWrite(fieldsDocument("d2", "b", boolValue(true)), Instant.now());
        service.applyWrite(fieldsDocument("d3", "a", intValue(0), "b", boolValue(true)), Instant.now());
        service.applyWrite(fieldsDocument("d4", "a", intValue(5), "b", boolValue(false)), Instant.now());
        StructuredQuery.Builder query = StructuredQuery.newBuilder()
                .addFrom(StructuredQuery.CollectionSelector.newBuilder().setCollectionId("customers"))
                .setWhere(compositeFilter(StructuredQuery.CompositeFilter.Operator.OR,
                        fieldFilter("a", StructuredQuery.FieldFilter.Operator.GREATER_THAN, intValue(1)),
                        fieldFilter("b", StructuredQuery.FieldFilter.Operator.EQUAL, boolValue(true))));

        assertEquals(List.of("d3", "d1", "d4"), ids(service.runQuery(DB + "/documents", query.build())));
        assertEquals(List.of("d3", "d1"), ids(service.runQuery(DB + "/documents",
                query.setLimit(Int32Value.of(2)).build())));
    }

    @Test
    void notEqualFilterWithoutOrderBySortsByTheFilteredField() {
        service.applyWrite(topLevelValueDocument("e1", "k", intValue(3)), Instant.now());
        service.applyWrite(topLevelValueDocument("e2", "k", intValue(1)), Instant.now());
        service.applyWrite(topLevelValueDocument("e3", "k", intValue(2)), Instant.now());

        assertEquals(List.of("e2", "e1"), ids(runTopLevelFilter("k",
                StructuredQuery.FieldFilter.Operator.NOT_EQUAL, intValue(2))));
    }

    @Test
    void twoInequalityFieldsAreOrderedByFieldPath() {
        service.applyWrite(fieldsDocument("x", "a", intValue(2), "b", intValue(1)), Instant.now());
        service.applyWrite(fieldsDocument("y", "a", intValue(1), "b", intValue(2)), Instant.now());
        service.applyWrite(fieldsDocument("z", "a", intValue(1), "b", intValue(1)), Instant.now());
        StructuredQuery query = StructuredQuery.newBuilder()
                .addFrom(StructuredQuery.CollectionSelector.newBuilder().setCollectionId("customers"))
                .setWhere(compositeFilter(StructuredQuery.CompositeFilter.Operator.AND,
                        fieldFilter("b", StructuredQuery.FieldFilter.Operator.GREATER_THAN, intValue(0)),
                        fieldFilter("a", StructuredQuery.FieldFilter.Operator.GREATER_THAN, intValue(0))))
                .build();

        assertEquals(List.of("z", "y", "x"), ids(service.runQuery(DB + "/documents", query)));
    }

    @Test
    void quotedExplicitOrderIsNotRepeatedForTheInequalityField() {
        service.applyWrite(topLevelValueDocument("p", "age", intValue(30)), Instant.now());
        service.applyWrite(topLevelValueDocument("q", "age", intValue(30)), Instant.now());
        service.applyWrite(topLevelValueDocument("r", "age", intValue(40)), Instant.now());
        StructuredQuery query = StructuredQuery.newBuilder()
                .addFrom(StructuredQuery.CollectionSelector.newBuilder().setCollectionId("customers"))
                .setWhere(fieldFilter("age", StructuredQuery.FieldFilter.Operator.GREATER_THAN, intValue(1)))
                .addOrderBy(StructuredQuery.Order.newBuilder()
                        .setField(StructuredQuery.FieldReference.newBuilder().setFieldPath("`age`"))
                        .setDirection(StructuredQuery.Direction.ASCENDING))
                .setStartAt(Cursor.newBuilder()
                        .addValues(intValue(30))
                        .addValues(Value.newBuilder().setReferenceValue(DB + "/documents/customers/p"))
                        .setBefore(false))
                .build();

        assertEquals(List.of("q", "r"), ids(service.runQuery(DB + "/documents", query)));
    }

    @Test
    void orderByReturnsOnlyDocumentsThatHaveTheOrderedField() {
        service.applyWrite(topLevelValueDocument("young", "age", intValue(20)), Instant.now());
        service.applyWrite(topLevelValueDocument("old", "age", intValue(70)), Instant.now());
        service.applyWrite(topLevelValueDocument("unknown", "name", Value.newBuilder()
                .setStringValue("x").build()), Instant.now());
        service.applyWrite(topLevelValueDocument("nulled", "age", Value.newBuilder()
                .setNullValue(NullValue.NULL_VALUE).build()), Instant.now());

        assertEquals(List.of("nulled", "young", "old"),
                ids(runOrder("age", StructuredQuery.Direction.ASCENDING, null)));
        assertEquals(List.of("old", "young", "nulled"),
                ids(runOrder("age", StructuredQuery.Direction.DESCENDING, null)));
    }

    @Test
    void listDocumentsDefaultsToNameOrderAndHonoursOrderBy() {
        service.applyWrite(topLevelValueDocument("b", "age", intValue(30)), Instant.now());
        service.applyWrite(topLevelValueDocument("c", "age", intValue(10)), Instant.now());
        service.applyWrite(topLevelValueDocument("a", "age", intValue(20)), Instant.now());
        service.applyWrite(topLevelValueDocument("d", "name", Value.newBuilder()
                .setStringValue("x").build()), Instant.now());

        assertEquals(List.of("a", "b", "c", "d"),
                ids(service.listDocuments(DB + "/documents", "customers", "")));
        assertEquals(List.of("b", "a", "c"),
                ids(service.listDocuments(DB + "/documents", "customers", "age desc")));
        assertEquals(List.of("d", "c", "b", "a"),
                ids(service.listDocuments(DB + "/documents", "customers", "__name__ DESC")));
    }

    @Test
    void listDocumentsOrdersByABacktickedFieldPath() {
        service.applyWrite(topLevelValueDocument("a", "x y", intValue(1)), Instant.now());
        service.applyWrite(topLevelValueDocument("b", "x y", intValue(3)), Instant.now());
        service.applyWrite(topLevelValueDocument("c", "x y", intValue(2)), Instant.now());

        assertEquals(List.of("b", "c", "a"),
                ids(service.listDocuments(DB + "/documents", "customers", "`x y` desc")));
    }

    @Test
    void listDocumentsWithoutCollectionIdListsDirectChildrenOfEveryCollection() {
        writeCollectionGroupFixture();

        List<String> names = service.listDocuments(DB + "/documents/p/2", "", "")
                .stream().map(StoredDocument::getName).toList();

        assertEquals(List.of(
                DB + "/documents/p/2/other/o1",
                DB + "/documents/p/2/sub/s2",
                DB + "/documents/p/2/subway/w1"), names);
    }

    @Test
    void listDocumentsRejectsMalformedOrderBy() {
        GcpException e = assertThrows(GcpException.class,
                () -> service.listDocuments(DB + "/documents", "customers", "age sideways"));
        assertEquals(Status.Code.INVALID_ARGUMENT, e.getGrpcCode());
    }

    @Test
    void beginTransactionReturnsByteArray() {
        byte[] txn = service.beginTransaction();
        assertNotNull(txn);
        assertTrue(txn.length > 0);
    }

    private Write upsert(String name, String field, String value) {
        return Write.newBuilder()
                .setUpdate(Document.newBuilder()
                        .setName(name)
                        .putFields(field, Value.newBuilder().setStringValue(value).build())
                        .build())
                .build();
    }

    @Test
    void createPreconditionFailsWhenDocumentExists() {
        service.applyWrite(upsert(DOC_NAME, "a", "1"), Instant.now());

        Write create = upsert(DOC_NAME, "a", "2").toBuilder()
                .setCurrentDocument(Precondition.newBuilder().setExists(false).build())
                .build();
        GcpException ex = assertThrows(GcpException.class,
                () -> service.applyWrite(create, Instant.now()));
        assertEquals(Status.Code.ALREADY_EXISTS, ex.getGrpcCode());
    }

    @Test
    void updatePreconditionFailsWhenDocumentMissing() {
        Write update = upsert(DOC_NAME, "a", "1").toBuilder()
                .setCurrentDocument(Precondition.newBuilder().setExists(true).build())
                .build();
        GcpException ex = assertThrows(GcpException.class,
                () -> service.applyWrite(update, Instant.now()));
        assertEquals(Status.Code.NOT_FOUND, ex.getGrpcCode());
    }

    @Test
    void staleUpdateTimePreconditionFails() {
        service.applyWrite(upsert(DOC_NAME, "a", "1"), Instant.parse("2026-01-01T00:00:00Z"));

        Write update = upsert(DOC_NAME, "a", "2").toBuilder()
                .setCurrentDocument(Precondition.newBuilder()
                        .setUpdateTime(Timestamp.newBuilder()
                                .setSeconds(Instant.parse("2025-01-01T00:00:00Z").getEpochSecond())
                                .build())
                        .build())
                .build();
        GcpException ex = assertThrows(GcpException.class,
                () -> service.applyWrite(update, Instant.now()));
        assertEquals(Status.Code.FAILED_PRECONDITION, ex.getGrpcCode());
        assertEquals("1", service.getDocument(DOC_NAME).orElseThrow()
                .getFields().get("a").getStringValue());
    }

    @Test
    void matchingUpdateTimePreconditionSucceeds() {
        Instant written = Instant.parse("2026-01-01T00:00:00.123456789Z");
        service.applyWrite(upsert(DOC_NAME, "a", "1"), written);

        Write update = upsert(DOC_NAME, "a", "2").toBuilder()
                .setCurrentDocument(Precondition.newBuilder()
                        .setUpdateTime(Timestamp.newBuilder()
                                .setSeconds(written.getEpochSecond())
                                .setNanos(written.getNano())
                                .build())
                        .build())
                .build();
        service.applyWrite(update, Instant.now());
        assertEquals("2", service.getDocument(DOC_NAME).orElseThrow()
                .getFields().get("a").getStringValue());
    }

    @Test
    void commitAppliesNothingWhenAnyPreconditionFails() {
        String other = DB + "/documents/users/bob";
        Write failing = upsert(DOC_NAME, "a", "1").toBuilder()
                .setCurrentDocument(Precondition.newBuilder().setExists(true).build())
                .build();

        assertThrows(GcpException.class, () -> service.commit(
                List.of(upsert(other, "b", "1"), failing), new byte[0], Instant.now()));
        assertTrue(service.getDocument(other).isEmpty());
    }

    @Test
    void conflictingTransactionAborts() {
        service.applyWrite(upsert(DOC_NAME, "counter", "0"), Instant.now());

        byte[] tx1 = service.beginTransaction();
        byte[] tx2 = service.beginTransaction();
        service.recordTransactionRead(tx1, DOC_NAME);
        service.recordTransactionRead(tx2, DOC_NAME);

        service.commit(List.of(upsert(DOC_NAME, "counter", "1")), tx1, Instant.now());

        GcpException ex = assertThrows(GcpException.class, () -> service.commit(
                List.of(upsert(DOC_NAME, "counter", "1")), tx2, Instant.now()));
        assertEquals(Status.Code.ABORTED, ex.getGrpcCode());
        assertEquals("1", service.getDocument(DOC_NAME).orElseThrow()
                .getFields().get("counter").getStringValue());
    }

    @Test
    void nonConflictingTransactionCommits() {
        service.applyWrite(upsert(DOC_NAME, "a", "1"), Instant.now());

        byte[] tx = service.beginTransaction();
        service.recordTransactionRead(tx, DOC_NAME);
        service.commit(List.of(upsert(DOC_NAME, "a", "2")), tx, Instant.now());

        assertEquals("2", service.getDocument(DOC_NAME).orElseThrow()
                .getFields().get("a").getStringValue());
    }

    @Test
    void transactionReadOfMissingDocumentDetectsCreation() {
        byte[] tx = service.beginTransaction();
        service.recordTransactionRead(tx, DOC_NAME);

        service.applyWrite(upsert(DOC_NAME, "a", "1"), Instant.now());

        GcpException ex = assertThrows(GcpException.class, () -> service.commit(
                List.of(upsert(DOC_NAME, "a", "2")), tx, Instant.now()));
        assertEquals(Status.Code.ABORTED, ex.getGrpcCode());
    }

    @Test
    void recordedSnapshotVersionDetectsWriteRacingTheRead() {
        service.applyWrite(upsert(DOC_NAME, "a", "1"), Instant.parse("2026-01-01T00:00:00Z"));
        byte[] tx = service.beginTransaction();
        String snapshotVersion = service.getDocument(DOC_NAME).orElseThrow().getUpdateTime();

        // write lands between the read and the read being recorded
        service.applyWrite(upsert(DOC_NAME, "a", "2"), Instant.parse("2026-01-02T00:00:00Z"));
        service.recordTransactionRead(tx, DOC_NAME, snapshotVersion);

        GcpException ex = assertThrows(GcpException.class, () -> service.commit(
                List.of(upsert(DOC_NAME, "a", "3")), tx, Instant.now()));
        assertEquals(Status.Code.ABORTED, ex.getGrpcCode());
    }

    @Test
    void retriedCommitOfAbortedTransactionStillAborts() {
        service.applyWrite(upsert(DOC_NAME, "a", "1"), Instant.now());
        byte[] tx = service.beginTransaction();
        service.recordTransactionRead(tx, DOC_NAME);
        service.applyWrite(upsert(DOC_NAME, "a", "2"), Instant.now().plusSeconds(1));

        List<Write> writes = List.of(upsert(DOC_NAME, "a", "3"));
        assertThrows(GcpException.class, () -> service.commit(writes, tx, Instant.now()));
        GcpException retry = assertThrows(GcpException.class,
                () -> service.commit(writes, tx, Instant.now()));
        assertEquals(Status.Code.ABORTED, retry.getGrpcCode());
    }

    @Test
    void unparseableStoredUpdateTimeFailsPreconditionInsteadOfCrashing() {
        storage.put(DOC_NAME, new StoredDocument(DOC_NAME, "not-a-timestamp", "not-a-timestamp", null));

        Write update = upsert(DOC_NAME, "a", "1").toBuilder()
                .setCurrentDocument(Precondition.newBuilder()
                        .setUpdateTime(Timestamp.newBuilder().setSeconds(1).build())
                        .build())
                .build();
        GcpException ex = assertThrows(GcpException.class,
                () -> service.applyWrite(update, Instant.now()));
        assertEquals(Status.Code.FAILED_PRECONDITION, ex.getGrpcCode());
    }

    @Test
    void rollbackDiscardsTransactionState() {
        byte[] tx = service.beginTransaction();
        service.recordTransactionRead(tx, DOC_NAME);
        service.rollback(tx);

        service.applyWrite(upsert(DOC_NAME, "a", "1"), Instant.now());
        // committing a rolled-back (unknown) transaction skips validation
        service.commit(List.of(upsert(DOC_NAME, "a", "2")), tx, Instant.now());
        assertEquals("2", service.getDocument(DOC_NAME).orElseThrow()
                .getFields().get("a").getStringValue());
    }

    @Test
    void updateMaskWithDottedPathUpdatesOnlyThatNestedField() {
        service.applyWrite(Write.newBuilder().setUpdate(profileDocument()).build(), Instant.now());

        service.applyWrite(Write.newBuilder()
                .setUpdate(Document.newBuilder().setName(DOC_NAME)
                        .putFields("m", mapOf("x", intValue(9))))
                .setUpdateMask(DocumentMask.newBuilder().addFieldPaths("m.x"))
                .build(), Instant.now());

        StoredDocument stored = service.getDocument(DOC_NAME).orElseThrow();
        assertEquals(9L, stored.getFields().get("m").getMapValue().get("x").getIntegerValue());
        assertEquals(2L, stored.getFields().get("m").getMapValue().get("y").getIntegerValue());
        assertEquals("k", stored.getFields().get("keep").getStringValue());
    }

    @Test
    void updateMaskMergesNewNestedFieldAlongsideSiblings() {
        service.applyWrite(Write.newBuilder().setUpdate(profileDocument()).build(), Instant.now());

        service.applyWrite(Write.newBuilder()
                .setUpdate(Document.newBuilder().setName(DOC_NAME)
                        .putFields("m", mapOf("z", intValue(3))))
                .setUpdateMask(DocumentMask.newBuilder().addFieldPaths("m.z"))
                .build(), Instant.now());

        assertEquals(Set.of("x", "y", "z"), service.getDocument(DOC_NAME).orElseThrow()
                .getFields().get("m").getMapValue().keySet());
    }

    @Test
    void updateMaskDeletesNestedFieldAbsentFromInput() {
        service.applyWrite(Write.newBuilder().setUpdate(profileDocument()).build(), Instant.now());

        service.applyWrite(Write.newBuilder()
                .setUpdate(Document.newBuilder().setName(DOC_NAME))
                .setUpdateMask(DocumentMask.newBuilder().addFieldPaths("m.x"))
                .build(), Instant.now());

        assertEquals(Set.of("y"), service.getDocument(DOC_NAME).orElseThrow()
                .getFields().get("m").getMapValue().keySet());
    }

    @Test
    void updateMaskWithQuotedSegmentAddressesLiteralKey() {
        service.applyWrite(Write.newBuilder().setUpdate(profileDocument()).build(), Instant.now());

        service.applyWrite(Write.newBuilder()
                .setUpdate(Document.newBuilder().setName(DOC_NAME)
                        .putFields("m", mapOf("a.b", intValue(5))))
                .setUpdateMask(DocumentMask.newBuilder().addFieldPaths("m.`a.b`"))
                .build(), Instant.now());

        assertEquals(5L, service.getDocument(DOC_NAME).orElseThrow()
                .getFields().get("m").getMapValue().get("a.b").getIntegerValue());
    }

    @Test
    void updateMaskCreatesMissingParentMaps() {
        service.applyWrite(Write.newBuilder().setUpdate(profileDocument()).build(), Instant.now());

        service.applyWrite(Write.newBuilder()
                .setUpdate(Document.newBuilder().setName(DOC_NAME)
                        .putFields("settings", mapOf("theme", mapOf("color",
                                Value.newBuilder().setStringValue("blue").build()))))
                .setUpdateMask(DocumentMask.newBuilder().addFieldPaths("settings.theme.color"))
                .build(), Instant.now());

        StoredDocument stored = service.getDocument(DOC_NAME).orElseThrow();
        assertEquals("blue", stored.getFields().get("settings").getMapValue().get("theme")
                .getMapValue().get("color").getStringValue());
        assertEquals(Set.of("x", "y"), stored.getFields().get("m").getMapValue().keySet());
    }

    @Test
    void updateMaskWithDottedPathDoesNotMutatePreviouslyReadDocument() {
        service.applyWrite(Write.newBuilder().setUpdate(profileDocument()).build(), Instant.now());
        StoredDocument before = service.getDocument(DOC_NAME).orElseThrow();

        service.applyWrite(Write.newBuilder()
                .setUpdate(Document.newBuilder().setName(DOC_NAME)
                        .putFields("m", mapOf("z", intValue(3))))
                .setUpdateMask(DocumentMask.newBuilder().addFieldPaths("m.z"))
                .build(), Instant.now());

        assertEquals(Set.of("x", "y"), before.getFields().get("m").getMapValue().keySet());
    }

    @Test
    void emptyUpdateMaskWithTransformKeepsExistingFields() {
        service.applyWrite(Write.newBuilder().setUpdate(profileDocument()).build(), Instant.now());

        service.applyWrite(Write.newBuilder()
                .setUpdate(Document.newBuilder().setName(DOC_NAME))
                .setUpdateMask(DocumentMask.getDefaultInstance())
                .addUpdateTransforms(DocumentTransform.FieldTransform.newBuilder()
                        .setFieldPath("a").setIncrement(intValue(5)))
                .build(), Instant.now());

        StoredDocument stored = service.getDocument(DOC_NAME).orElseThrow();
        assertEquals(6L, stored.getFields().get("a").getIntegerValue());
        assertEquals("k", stored.getFields().get("keep").getStringValue());
        assertEquals(Set.of("x", "y"), stored.getFields().get("m").getMapValue().keySet());
    }

    @Test
    void transformAtDottedPathIncrementsNestedField() {
        service.applyWrite(Write.newBuilder().setUpdate(profileDocument()).build(), Instant.now());

        service.applyWrite(Write.newBuilder()
                .setUpdate(Document.newBuilder().setName(DOC_NAME))
                .setUpdateMask(DocumentMask.getDefaultInstance())
                .addUpdateTransforms(DocumentTransform.FieldTransform.newBuilder()
                        .setFieldPath("m.x").setIncrement(intValue(4)))
                .build(), Instant.now());

        StoredDocument stored = service.getDocument(DOC_NAME).orElseThrow();
        assertEquals(5L, stored.getFields().get("m").getMapValue().get("x").getIntegerValue());
        assertEquals(2L, stored.getFields().get("m").getMapValue().get("y").getIntegerValue());
    }

    @Test
    void incrementOfMixedNumbersAddsThemAsDoubles() {
        assertEquals(dbl(10.5), afterTransform(intValue(10), increment(dbl(0.5))));
        assertEquals(dbl(3.5), afterTransform(dbl(1.5), increment(intValue(2))));
        assertEquals(dbl(3.75), afterTransform(dbl(1.5), increment(dbl(2.25))));
    }

    @Test
    void incrementStopsAtTheIntegerLimits() {
        assertEquals(intValue(Long.MAX_VALUE), afterTransform(intValue(Long.MAX_VALUE - 1), increment(intValue(2))));
        assertEquals(intValue(Long.MIN_VALUE), afterTransform(intValue(Long.MIN_VALUE + 1), increment(intValue(-2))));
    }

    @Test
    void maximumAndMinimumKeepTheTypeOfTheChosenNumber() {
        assertEquals(dbl(7.5), afterTransform(intValue(7), maximum(dbl(7.5))));
        assertEquals(intValue(7), afterTransform(intValue(7), maximum(dbl(6.5))));
        assertEquals(dbl(6.5), afterTransform(intValue(7), minimum(dbl(6.5))));
        assertEquals(intValue(7), afterTransform(intValue(7), minimum(dbl(7.5))));
    }

    @Test
    void maximumAndMinimumKeepTheStoredValueWhenTheNumbersAreEqual() {
        for (Value stored : List.of(intValue(3), dbl(3.0))) {
            for (Value operand : List.of(intValue(3), dbl(3.0))) {
                assertEquals(stored, afterTransform(stored, maximum(operand)));
                assertEquals(stored, afterTransform(stored, minimum(operand)));
            }
        }
        assertEquals(dbl(-0.0), afterTransform(dbl(-0.0), maximum(intValue(0))));
        assertEquals(intValue(0), afterTransform(intValue(0), minimum(dbl(-0.0))));
    }

    @Test
    void maximumAndMinimumWithNaNAreNaN() {
        Value nan = dbl(Double.NaN);
        assertEquals(nan, afterTransform(intValue(1), maximum(nan)));
        assertEquals(nan, afterTransform(intValue(1), minimum(nan)));
        assertEquals(nan, afterTransform(nan, maximum(intValue(1))));
        assertEquals(nan, afterTransform(nan, minimum(intValue(1))));
    }

    @Test
    void numericTransformsSetAFieldThatIsMissingOrNotANumber() {
        Value text = Value.newBuilder().setStringValue("text").build();
        for (Value stored : new Value[] {null, text, Value.newBuilder().setNullValueValue(0).build()}) {
            assertEquals(intValue(-4), afterTransform(stored, increment(intValue(-4))));
            assertEquals(intValue(-4), afterTransform(stored, maximum(intValue(-4))));
            assertEquals(dbl(4.5), afterTransform(stored, minimum(dbl(4.5))));
        }
    }

    @Test
    void transformsOfOneWriteApplyInOrder() {
        assertEquals(intValue(6), afterTransform(intValue(1),
                increment(intValue(9)), minimum(intValue(5)), increment(intValue(1))));
    }

    @Test
    void numericTransformWithoutANumberIsRefusedBeforeAnyWrite() {
        Value text = Value.newBuilder().setStringValue("1").build();
        Write valid = Write.newBuilder().setUpdate(profileDocument()).build();
        for (DocumentTransform.FieldTransform.Builder transform
                : List.of(increment(text), maximum(text), minimum(text))) {
            GcpException ex = assertThrows(GcpException.class, () -> service.commit(
                    List.of(valid, transformWrite(transform)), null, Instant.now()));
            assertEquals(Status.Code.INVALID_ARGUMENT, ex.getGrpcCode());
            assertTrue(service.getDocument(DOC_NAME).isEmpty());
        }
    }

    private Value afterTransform(Value stored, DocumentTransform.FieldTransform.Builder... transforms) {
        Document.Builder document = Document.newBuilder().setName(DOC_NAME);
        if (stored != null) {
            document.putFields("n", stored);
        }
        service.applyWrite(Write.newBuilder().setUpdate(document).build(), Instant.now());
        service.applyWrite(transformWrite(transforms), Instant.now());
        return service.getDocument(DOC_NAME).orElseThrow().getFields().get("n").toProto();
    }

    private static Write transformWrite(DocumentTransform.FieldTransform.Builder... transforms) {
        Write.Builder write = Write.newBuilder()
                .setUpdate(Document.newBuilder().setName(DOC_NAME))
                .setUpdateMask(DocumentMask.getDefaultInstance());
        for (DocumentTransform.FieldTransform.Builder transform : transforms) {
            write.addUpdateTransforms(transform.setFieldPath("n"));
        }
        return write.build();
    }

    private static DocumentTransform.FieldTransform.Builder increment(Value operand) {
        return DocumentTransform.FieldTransform.newBuilder().setIncrement(operand);
    }

    private static DocumentTransform.FieldTransform.Builder maximum(Value operand) {
        return DocumentTransform.FieldTransform.newBuilder().setMaximum(operand);
    }

    private static DocumentTransform.FieldTransform.Builder minimum(Value operand) {
        return DocumentTransform.FieldTransform.newBuilder().setMinimum(operand);
    }

    @Test
    void splitFieldPathUnquotesBacktickSegments() {
        assertEquals(List.of("a", "b.c", "d`e"), FirestoreService.splitFieldPath("a.`b.c`.`d\\`e`"));
    }

    @Test
    void transformsAtDottedPathAppendAndRemoveNestedArrayElements() {
        service.applyWrite(Write.newBuilder().setUpdate(profileDocument()).build(), Instant.now());
        Value tags = Value.newBuilder().setArrayValue(ArrayValue.newBuilder()
                .addValues(intValue(1)).addValues(intValue(2))).build();

        service.applyWrite(Write.newBuilder()
                .setUpdate(Document.newBuilder().setName(DOC_NAME))
                .setUpdateMask(DocumentMask.getDefaultInstance())
                .addUpdateTransforms(DocumentTransform.FieldTransform.newBuilder()
                        .setFieldPath("m.tags").setAppendMissingElements(tags.getArrayValue()))
                .addUpdateTransforms(DocumentTransform.FieldTransform.newBuilder()
                        .setFieldPath("m.tags").setRemoveAllFromArray(ArrayValue.newBuilder()
                                .addValues(intValue(1))))
                .build(), Instant.now());

        StoredDocument stored = service.getDocument(DOC_NAME).orElseThrow();
        List<StoredValue> remaining = stored.getFields().get("m").getMapValue().get("tags").getArrayValue();
        assertEquals(List.of(2L), remaining.stream().map(StoredValue::getIntegerValue).toList());
        assertEquals(1L, stored.getFields().get("m").getMapValue().get("x").getIntegerValue());
    }

    @Test
    void queryOnQuotedFieldPathFindsValueWrittenThroughQuotedMask() {
        String name = DB + "/documents/customers/c1";
        service.applyWrite(Write.newBuilder()
                .setUpdate(Document.newBuilder().setName(name)
                        .putFields("m", mapOf("a.b", intValue(5))))
                .setUpdateMask(DocumentMask.newBuilder().addFieldPaths("m.`a.b`"))
                .build(), Instant.now());

        assertEquals(1, runNestedFilter("m.`a.b`", StructuredQuery.FieldFilter.Operator.EQUAL,
                intValue(5)).size());
    }

    @Test
    void malformedFieldPathsAreRejected() {
        for (String path : List.of("m..x", ".m", "m.", "m.`x", "m.`x\\", "m.``")) {
            GcpException ex = assertThrows(GcpException.class,
                    () -> FirestoreService.splitFieldPath(path), path);
            assertEquals(Status.Code.INVALID_ARGUMENT, ex.getGrpcCode(), path);
        }
    }

    @Test
    void fieldPathsDeeperThanTwentySegmentsAreRejected() {
        assertEquals(20, FirestoreService.splitFieldPath(String.join(".", "a".repeat(20).split(""))).size());

        String tooDeep = String.join(".", "a".repeat(10_000).split(""));
        GcpException ex = assertThrows(GcpException.class,
                () -> service.applyWrite(Write.newBuilder()
                        .setUpdate(Document.newBuilder().setName(DOC_NAME))
                        .setUpdateMask(DocumentMask.newBuilder().addFieldPaths(tooDeep))
                        .build(), Instant.now()));
        assertEquals(Status.Code.INVALID_ARGUMENT, ex.getGrpcCode());
    }

    @Test
    void commitWithMalformedFieldPathAppliesNoWrites() {
        String other = DB + "/documents/users/bob";
        Write malformed = Write.newBuilder()
                .setUpdate(Document.newBuilder().setName(DOC_NAME))
                .setUpdateMask(DocumentMask.newBuilder().addFieldPaths("m..x"))
                .build();

        assertThrows(GcpException.class, () -> service.commit(
                List.of(upsert(other, "b", "1"), malformed), new byte[0], Instant.now()));
        assertTrue(service.getDocument(other).isEmpty());
        assertTrue(service.getDocument(DOC_NAME).isEmpty());
    }

    private static Document profileDocument() {
        return Document.newBuilder()
                .setName(DOC_NAME)
                .putFields("a", intValue(1))
                .putFields("keep", Value.newBuilder().setStringValue("k").build())
                .putFields("m", mapOf("x", intValue(1), "y", intValue(2)))
                .build();
    }

    private static Value boolValue(boolean value) {
        return Value.newBuilder().setBooleanValue(value).build();
    }

    private Write fieldsDocument(String id, Object... fieldsAndValues) {
        Document.Builder doc = Document.newBuilder().setName(DB + "/documents/customers/" + id);
        for (int i = 0; i < fieldsAndValues.length; i += 2) {
            doc.putFields((String) fieldsAndValues[i], (Value) fieldsAndValues[i + 1]);
        }
        return Write.newBuilder().setUpdate(doc).build();
    }

    private static StructuredQuery.Filter fieldFilter(String fieldPath,
            StructuredQuery.FieldFilter.Operator operator, Value value) {
        return StructuredQuery.Filter.newBuilder()
                .setFieldFilter(StructuredQuery.FieldFilter.newBuilder()
                        .setField(StructuredQuery.FieldReference.newBuilder().setFieldPath(fieldPath))
                        .setOp(operator)
                        .setValue(value))
                .build();
    }

    private static StructuredQuery.Filter compositeFilter(StructuredQuery.CompositeFilter.Operator operator,
            StructuredQuery.Filter... filters) {
        return StructuredQuery.Filter.newBuilder()
                .setCompositeFilter(StructuredQuery.CompositeFilter.newBuilder()
                        .setOp(operator)
                        .addAllFilters(List.of(filters)))
                .build();
    }

    private static Value intValue(long value) {
        return Value.newBuilder().setIntegerValue(value).build();
    }

    private static Value mapOf(Object... keysAndValues) {
        MapValue.Builder map = MapValue.newBuilder();
        for (int i = 0; i < keysAndValues.length; i += 2) {
            map.putFields((String) keysAndValues[i], (Value) keysAndValues[i + 1]);
        }
        return Value.newBuilder().setMapValue(map).build();
    }
}
