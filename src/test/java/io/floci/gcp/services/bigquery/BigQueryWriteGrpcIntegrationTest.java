package io.floci.gcp.services.bigquery;

import com.google.cloud.bigquery.storage.v1.AnnotationsProto;
import com.google.cloud.bigquery.storage.v1.AppendRowsRequest;
import com.google.cloud.bigquery.storage.v1.AppendRowsResponse;
import com.google.cloud.bigquery.storage.v1.ArrowRecordBatch;
import com.google.cloud.bigquery.storage.v1.ArrowSchema;
import com.google.cloud.bigquery.storage.v1.BatchCommitWriteStreamsRequest;
import com.google.cloud.bigquery.storage.v1.BatchCommitWriteStreamsResponse;
import com.google.cloud.bigquery.storage.v1.BigQueryWriteGrpc;
import com.google.cloud.bigquery.storage.v1.CreateWriteStreamRequest;
import com.google.cloud.bigquery.storage.v1.FinalizeWriteStreamRequest;
import com.google.cloud.bigquery.storage.v1.FinalizeWriteStreamResponse;
import com.google.cloud.bigquery.storage.v1.FlushRowsRequest;
import com.google.cloud.bigquery.storage.v1.GetWriteStreamRequest;
import com.google.cloud.bigquery.storage.v1.ProtoRows;
import com.google.cloud.bigquery.storage.v1.ProtoSchema;
import com.google.cloud.bigquery.storage.v1.RowError;
import com.google.cloud.bigquery.storage.v1.StorageError;
import com.google.cloud.bigquery.storage.v1.TableFieldSchema;
import com.google.cloud.bigquery.storage.v1.WriteStream;
import com.google.cloud.bigquery.storage.v1.WriteStreamView;
import com.google.protobuf.ByteString;
import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldOptions;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.DynamicMessage;
import com.google.protobuf.Int64Value;
import io.floci.gcp.core.common.RequestScopes;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.math.BigDecimal;
import java.net.URI;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.IntStream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Storage Write API over gRPC on the shared port, in mock mode. Rows are written as proto rows
 * with a hand-built DescriptorProto (what the client libraries send) and read back over REST.
 */
@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class BigQueryWriteGrpcIntegrationTest {

    private static final String PROJECT = "bq-write-it";
    private static final String BASE = "/bigquery/v2/projects/" + PROJECT;
    private static final String TABLE = "projects/" + PROJECT + "/datasets/writes/tables/events";

    private static final DescriptorProto ROW = DescriptorProto.newBuilder()
            .setName("Row")
            .addField(field("name", 1, FieldDescriptorProto.Type.TYPE_STRING))
            .addField(field("age", 2, FieldDescriptorProto.Type.TYPE_INT64))
            .addField(field("ts", 3, FieldDescriptorProto.Type.TYPE_INT64))
            .addField(field("d", 4, FieldDescriptorProto.Type.TYPE_INT32))
            .addField(field("dt", 5, FieldDescriptorProto.Type.TYPE_INT64))
            .addField(field("n", 6, FieldDescriptorProto.Type.TYPE_BYTES))
            .addField(field("tags", 7, FieldDescriptorProto.Type.TYPE_STRING)
                    .setLabel(FieldDescriptorProto.Label.LABEL_REPEATED))
            .addField(field("addr", 8, FieldDescriptorProto.Type.TYPE_MESSAGE).setTypeName("Addr"))
            .addField(field("col_dW5pdCBwcmljZQ", 9, FieldDescriptorProto.Type.TYPE_DOUBLE)
                    .setOptions(columnName("unit price")))
            .addNestedType(DescriptorProto.newBuilder().setName("Addr")
                    .addField(field("city", 1, FieldDescriptorProto.Type.TYPE_STRING)))
            .build();
    private static final Descriptor DESCRIPTOR = descriptor(ROW);

    @TestHTTPResource
    URI endpoint;

    @Inject
    BigQueryStorageWrite storageWrite;

    private ManagedChannel channel;
    private BigQueryWriteGrpc.BigQueryWriteBlockingStub write;

    private static FieldDescriptorProto.Builder field(String name, int number, FieldDescriptorProto.Type type) {
        return FieldDescriptorProto.newBuilder().setName(name).setNumber(number).setType(type)
                .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL);
    }

    private static FieldOptions columnName(String column) {
        return FieldOptions.newBuilder().setExtension(AnnotationsProto.columnName, column).build();
    }

    private static Descriptor descriptor(DescriptorProto proto) {
        try {
            return FileDescriptor.buildFrom(FileDescriptorProto.newBuilder().setName("t.proto")
                    .addMessageType(proto).build(), new FileDescriptor[0]).findMessageTypeByName(proto.getName());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** NUMERIC bytes as BigDecimalByteStringEncoder writes them: little-endian, scale 9. */
    private static ByteString numeric(String value) {
        byte[] bytes = new BigDecimal(value).setScale(9).unscaledValue().toByteArray();
        for (int i = 0, j = bytes.length - 1; i < j; i++, j--) {
            byte b = bytes[i];
            bytes[i] = bytes[j];
            bytes[j] = b;
        }
        return ByteString.copyFrom(bytes);
    }

    /** CivilTimeEncoder.encodePacked64DatetimeMicros. */
    private static long datetime(int year, int month, int day, int hour, int minute, int second, int micros) {
        long seconds = ((long) year << 26) | ((long) month << 22) | ((long) day << 17)
                | ((long) hour << 12) | ((long) minute << 6) | second;
        return (seconds << 20) | micros;
    }

    private static ByteString row(String name, Long age) {
        DynamicMessage.Builder row = DynamicMessage.newBuilder(DESCRIPTOR);
        if (name != null) {
            row.setField(DESCRIPTOR.findFieldByName("name"), name);
        }
        if (age != null) {
            row.setField(DESCRIPTOR.findFieldByName("age"), age);
        }
        return row.build().toByteString();
    }

    private static AppendRowsRequest.Builder request(String stream, DescriptorProto schema, ByteString... rows) {
        AppendRowsRequest.ProtoData.Builder data = AppendRowsRequest.ProtoData.newBuilder()
                .setRows(ProtoRows.newBuilder().addAllSerializedRows(Arrays.asList(rows)));
        if (schema != null) {
            data.setWriterSchema(ProtoSchema.newBuilder().setProtoDescriptor(schema));
        }
        AppendRowsRequest.Builder request = AppendRowsRequest.newBuilder().setProtoRows(data);
        if (stream != null) {
            request.setWriteStream(stream);
        }
        return request;
    }

    /** One AppendRows connection; each request waits for its response. */
    private final class Connection implements AutoCloseable {
        private final BlockingQueue<Object> responses = new LinkedBlockingQueue<>();
        private final StreamObserver<AppendRowsRequest> requests;
        private volatile boolean errorSeen;

        Connection() {
            requests = BigQueryWriteGrpc.newStub(channel).appendRows(new StreamObserver<>() {
                @Override
                public void onNext(AppendRowsResponse value) {
                    responses.add(value);
                }

                @Override
                public void onError(Throwable t) {
                    responses.add(t);
                }

                @Override
                public void onCompleted() {
                    responses.add("completed");
                }
            });
        }

        AppendRowsResponse send(AppendRowsRequest.Builder request) throws Exception {
            sendAsync(request);
            return await();
        }

        /** Sends without waiting for the response, the way a pipelining client does. */
        void sendAsync(AppendRowsRequest.Builder request) {
            requests.onNext(request.build());
        }

        AppendRowsResponse await() throws Exception {
            Object response = responses.poll(30, TimeUnit.SECONDS);
            if (response instanceof Throwable t) {
                errorSeen = true;
                throw (Exception) t;
            }
            return (AppendRowsResponse) response;
        }

        @Override
        public void close() throws Exception {
            requests.onCompleted();
            if (errorSeen) {
                // await() already returned the call's error, so no "completed" can follow.
                return;
            }
            assertEquals("completed", responses.poll(10, TimeUnit.SECONDS));
        }
    }

    private static List<List<Object>> tableRows() {
        return given().queryParam("formatOptions.useInt64Timestamp", true)
                .when().get(BASE + "/datasets/writes/tables/events/data")
                .then().statusCode(200).extract().jsonPath().getList("rows.f.v");
    }

    private static StorageError storageError(AppendRowsResponse response) throws Exception {
        return response.getError().getDetails(0).unpack(StorageError.class);
    }

    @BeforeEach
    void connect() {
        channel = ManagedChannelBuilder.forAddress(endpoint.getHost(), endpoint.getPort()).usePlaintext().build();
        write = BigQueryWriteGrpc.newBlockingStub(channel);
    }

    @AfterEach
    void close() throws InterruptedException {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }

    @Test
    @Order(1)
    void seed() {
        given().contentType("application/json").body("{\"datasetReference\": {\"datasetId\": \"writes\"}}")
                .when().post(BASE + "/datasets").then().statusCode(200);
        given().contentType("application/json").body("""
                {"tableReference": {"tableId": "events"}, "schema": {"fields": [
                  {"name": "name", "type": "STRING", "mode": "REQUIRED"},
                  {"name": "age", "type": "INT64"},
                  {"name": "ts", "type": "TIMESTAMP"},
                  {"name": "d", "type": "DATE"},
                  {"name": "dt", "type": "DATETIME"},
                  {"name": "n", "type": "NUMERIC"},
                  {"name": "tags", "type": "STRING", "mode": "REPEATED"},
                  {"name": "addr", "type": "RECORD", "fields": [{"name": "city", "type": "STRING"}]},
                  {"name": "unit price", "type": "FLOAT64"}]}}
                """).when().post(BASE + "/datasets/writes/tables").then().statusCode(200);
    }

    @Test
    @Order(2)
    void defaultStreamAppendsTypedRows() throws Exception {
        DynamicMessage.Builder full = DynamicMessage.newBuilder(DESCRIPTOR)
                .setField(DESCRIPTOR.findFieldByName("name"), "ada")
                .setField(DESCRIPTOR.findFieldByName("age"), 36L)
                .setField(DESCRIPTOR.findFieldByName("ts"), 1_700_000_000_123_456L)
                .setField(DESCRIPTOR.findFieldByName("d"), 19_723)
                .setField(DESCRIPTOR.findFieldByName("dt"), datetime(2024, 1, 2, 3, 4, 5, 6))
                .setField(DESCRIPTOR.findFieldByName("n"), numeric("-12.5"))
                .addRepeatedField(DESCRIPTOR.findFieldByName("tags"), "a")
                .addRepeatedField(DESCRIPTOR.findFieldByName("tags"), "b")
                .setField(DESCRIPTOR.findFieldByName("addr"), DynamicMessage.newBuilder(
                                DESCRIPTOR.findNestedTypeByName("Addr"))
                        .setField(DESCRIPTOR.findNestedTypeByName("Addr").findFieldByName("city"), "London").build())
                .setField(DESCRIPTOR.findFieldByName("col_dW5pdCBwcmljZQ"), 9.5);
        try (Connection connection = new Connection()) {
            // The Java client names the default stream "<table>/_default".
            AppendRowsResponse first = connection.send(request(TABLE + "/_default", ROW, full.build().toByteString()));
            assertTrue(first.hasAppendResult(), first.toString());
            assertFalse(first.getAppendResult().hasOffset());
            assertEquals(TABLE + "/_default", first.getWriteStream());
            // Later requests on the connection may omit the stream and the schema.
            assertTrue(connection.send(request(null, null, row("bob", null))).hasAppendResult());
        }
        assertEquals(List.of(
                Arrays.asList("ada", "36", "1700000000123456", "2024-01-01", "2024-01-02T03:04:05.000006", "-12.5",
                        List.of(Map.of("v", "a"), Map.of("v", "b")), Map.of("f", List.of(Map.of("v", "London"))), "9.5"),
                Arrays.asList("bob", null, null, null, null, null, List.of(), null, null)), tableRows());
        // A NULL cell keeps its "v" key, which the Python client reads unconditionally.
        given().when().get(BASE + "/datasets/writes/tables/events/data")
                .then().body("rows[1].f[1]", hasKey("v"));
    }

    @Test
    @Order(3)
    void getWriteStreamDescribesTheDefaultStream() {
        WriteStream full = write.getWriteStream(GetWriteStreamRequest.newBuilder()
                .setName(TABLE + "/streams/_default").setView(WriteStreamView.FULL).build());
        assertEquals(TABLE + "/streams/_default", full.getName());
        assertEquals(WriteStream.Type.COMMITTED, full.getType());
        assertEquals("us", full.getLocation());
        assertEquals(full.getCreateTime(), full.getCommitTime());
        assertEquals(TableFieldSchema.Type.INT64, full.getTableSchema().getFields(1).getType());
        assertEquals(TableFieldSchema.Mode.REQUIRED, full.getTableSchema().getFields(0).getMode());
        assertEquals(TableFieldSchema.Type.STRUCT, full.getTableSchema().getFields(7).getType());
        assertEquals(TableFieldSchema.Type.DOUBLE, full.getTableSchema().getFields(8).getType());
        assertFalse(write.getWriteStream(GetWriteStreamRequest.newBuilder().setName(TABLE + "/_default").build())
                .hasTableSchema());
    }

    @Test
    @Order(4)
    void committedStreamEnforcesOffsets() throws Exception {
        WriteStream stream = write.createWriteStream(CreateWriteStreamRequest.newBuilder().setParent(TABLE)
                .setWriteStream(WriteStream.newBuilder().setType(WriteStream.Type.COMMITTED)).build());
        assertTrue(stream.getName().startsWith(TABLE + "/streams/"));
        assertTrue(stream.hasTableSchema());
        try (Connection connection = new Connection()) {
            AppendRowsResponse first = connection.send(request(stream.getName(), ROW, row("c1", 1L), row("c2", 2L))
                    .setOffset(Int64Value.of(0)));
            assertEquals(0, first.getAppendResult().getOffset().getValue());
            assertEquals(2, connection.send(request(null, null, row("c3", 3L))).getAppendResult().getOffset().getValue());

            AppendRowsResponse retry = connection.send(request(null, null, row("c1", 1L)).setOffset(Int64Value.of(0)));
            assertEquals(Status.Code.ALREADY_EXISTS.value(), retry.getError().getCode());
            assertEquals(StorageError.StorageErrorCode.OFFSET_ALREADY_EXISTS, storageError(retry).getCode());
            assertTrue(retry.getError().getMessage().contains("expected offset 3, received 0"));

            AppendRowsResponse ahead = connection.send(request(null, null, row("c9", 9L)).setOffset(Int64Value.of(10)));
            assertEquals(Status.Code.OUT_OF_RANGE.value(), ahead.getError().getCode());
            assertEquals(StorageError.StorageErrorCode.OFFSET_OUT_OF_RANGE, storageError(ahead).getCode());
        }
        assertEquals(5, tableRows().size(), "committed rows are visible immediately");
        assertEquals(3, write.finalizeWriteStream(FinalizeWriteStreamRequest.newBuilder()
                .setName(stream.getName()).build()).getRowCount());
        try (Connection connection = new Connection()) {
            AppendRowsResponse finalized = connection.send(request(stream.getName(), ROW, row("c4", 4L)));
            assertEquals(StorageError.StorageErrorCode.STREAM_FINALIZED, storageError(finalized).getCode());
        }
    }

    @Test
    @Order(5)
    void pendingStreamsCommitAtomically() throws Exception {
        List<String> names = new ArrayList<>();
        for (String prefix : List.of("p", "q")) {
            WriteStream stream = write.createWriteStream(CreateWriteStreamRequest.newBuilder().setParent(TABLE)
                    .setWriteStream(WriteStream.newBuilder().setType(WriteStream.Type.PENDING)).build());
            assertFalse(stream.hasCommitTime());
            try (Connection connection = new Connection()) {
                connection.send(request(stream.getName(), ROW, row(prefix + "1", 1L), row(prefix + "2", 2L)));
            }
            names.add(stream.getName());
        }
        assertEquals(5, tableRows().size(), "pending rows stay invisible");
        BatchCommitWriteStreamsRequest commit = BatchCommitWriteStreamsRequest.newBuilder().setParent(TABLE)
                .addAllWriteStreams(names).build();
        BatchCommitWriteStreamsResponse notFinalized = write.batchCommitWriteStreams(commit);
        assertFalse(notFinalized.hasCommitTime());
        assertEquals(StorageError.StorageErrorCode.INVALID_STREAM_STATE, notFinalized.getStreamErrors(0).getCode());

        names.forEach(name -> write.finalizeWriteStream(FinalizeWriteStreamRequest.newBuilder().setName(name).build()));
        BatchCommitWriteStreamsResponse committed = write.batchCommitWriteStreams(commit);
        assertTrue(committed.hasCommitTime());
        assertEquals(9, tableRows().size());
        assertTrue(write.getWriteStream(GetWriteStreamRequest.newBuilder().setName(names.get(0)).build())
                .hasCommitTime());
        assertEquals(StorageError.StorageErrorCode.STREAM_ALREADY_COMMITTED,
                write.batchCommitWriteStreams(commit).getStreamErrors(0).getCode());
    }

    @Test
    @Order(6)
    void bufferedStreamShowsRowsUpToTheFlushedOffset() throws Exception {
        WriteStream stream = write.createWriteStream(CreateWriteStreamRequest.newBuilder().setParent(TABLE)
                .setWriteStream(WriteStream.newBuilder().setType(WriteStream.Type.BUFFERED)).build());
        try (Connection connection = new Connection()) {
            connection.send(request(stream.getName(), ROW, row("b1", 1L), row("b2", 2L), row("b3", 3L)));
        }
        assertEquals(1, write.flushRows(FlushRowsRequest.newBuilder().setWriteStream(stream.getName())
                .setOffset(Int64Value.of(1)).build()).getOffset());
        assertEquals(11, tableRows().size());
        assertEquals(Status.Code.OUT_OF_RANGE, assertThrows(StatusRuntimeException.class,
                () -> write.flushRows(FlushRowsRequest.newBuilder().setWriteStream(stream.getName())
                        .setOffset(Int64Value.of(3)).build())).getStatus().getCode());
        write.flushRows(FlushRowsRequest.newBuilder().setWriteStream(stream.getName())
                .setOffset(Int64Value.of(2)).build());
        assertEquals(12, tableRows().size());
    }

    @Test
    @Order(7)
    void rejectedAppendsKeepTheConnectionOpen() throws Exception {
        DescriptorProto extra = ROW.toBuilder().addField(field("nope", 20, FieldDescriptorProto.Type.TYPE_STRING))
                .build();
        DescriptorProto mismatched = DescriptorProto.newBuilder().setName("Row")
                .addField(field("age", 1, FieldDescriptorProto.Type.TYPE_STRING)).build();
        try (Connection connection = new Connection()) {
            AppendRowsResponse extraFields = connection.send(request(TABLE + "/streams/_default", extra, row("x", 1L)));
            assertEquals(Status.Code.INVALID_ARGUMENT.value(), extraFields.getError().getCode());
            assertEquals(StorageError.StorageErrorCode.SCHEMA_MISMATCH_EXTRA_FIELDS, storageError(extraFields).getCode());
            assertTrue(extraFields.getError().getMessage().contains("'nope'"));

            AppendRowsResponse wrongType = connection.send(request(TABLE + "/streams/_default", mismatched));
            assertTrue(wrongType.getError().getMessage().contains("proto field type string"),
                    wrongType.getError().getMessage());

            AppendRowsResponse missingRequired = connection.send(
                    request(TABLE + "/streams/_default", ROW, row("ok", 1L), row(null, 2L)));
            assertEquals(Status.Code.INVALID_ARGUMENT.value(), missingRequired.getError().getCode());
            assertEquals(1, missingRequired.getRowErrorsCount());
            assertEquals(1, missingRequired.getRowErrors(0).getIndex());

            AppendRowsResponse unknown = connection.send(request(TABLE + "/streams/missing", ROW, row("x", 1L)));
            assertEquals(StorageError.StorageErrorCode.STREAM_NOT_FOUND, storageError(unknown).getCode());

            AppendRowsResponse arrowWithoutSchema = connection.send(AppendRowsRequest.newBuilder()
                    .setWriteStream(TABLE + "/_default").setArrowRows(AppendRowsRequest.ArrowData.getDefaultInstance()));
            assertTrue(arrowWithoutSchema.getError().getMessage().contains("writer_schema"));
        }
        assertEquals(12, tableRows().size(), "a request with a bad row appends nothing");

        try (Connection connection = new Connection()) {
            AppendRowsResponse noSchema = connection.send(request(TABLE + "/_default", null, row("x", 1L)));
            assertTrue(noSchema.getError().getMessage().contains("writer_schema"));
        }
        StatusRuntimeException noStream = assertThrows(StatusRuntimeException.class, () -> {
            try (Connection connection = new Connection()) {
                connection.send(request(null, ROW, row("x", 1L)));
            }
        });
        assertEquals(Status.Code.INVALID_ARGUMENT, noStream.getStatus().getCode());
    }

    @Test
    @Order(18)
    void timePartitionedStreamRejectsRowsOutsideTheStreamingWindow() throws Exception {
        given().contentType("application/json").body("""
                {"tableReference": {"tableId": "stream_events"},
                 "schema": {"fields": [{"name": "event_date", "type": "DATE"}]},
                 "timePartitioning": {"type": "DAY", "field": "event_date"}}
                """).when().post(BASE + "/datasets/writes/tables").then().statusCode(200);
        DescriptorProto partitionRow = DescriptorProto.newBuilder().setName("PartitionRow")
                .addField(field("event_date", 1, FieldDescriptorProto.Type.TYPE_INT32)).build();
        Descriptor partitionDescriptor = descriptor(partitionRow);
        int days = Math.toIntExact(LocalDate.now(ZoneOffset.UTC).minusYears(10).minusDays(1).toEpochDay());
        ByteString oldRow = DynamicMessage.newBuilder(partitionDescriptor)
                .setField(partitionDescriptor.findFieldByName("event_date"), days).build().toByteString();
        String table = "projects/" + PROJECT + "/datasets/writes/tables/stream_events";

        try (Connection connection = new Connection()) {
            AppendRowsResponse rejected = connection.send(request(table + "/_default", partitionRow, oldRow));
            assertEquals(Status.Code.INVALID_ARGUMENT.value(), rejected.getError().getCode());
            assertEquals(1, rejected.getRowErrorsCount());
            assertEquals(0, rejected.getRowErrors(0).getIndex());
        }
        given().when().get(BASE + "/datasets/writes/tables/stream_events/data")
                .then().statusCode(200).body("totalRows", equalTo("0"));
    }

    @Test
    @Order(18)
    void valuesBreakingAColumnConstraintAreFieldsErrors() throws Exception {
        given().contentType("application/json").body("""
                {"tableReference": {"tableId": "constrained"},
                 "schema": {"fields": [{"name": "label", "type": "STRING", "maxLength": "5"}]}}
                """).when().post(BASE + "/datasets/writes/tables").then().statusCode(200);
        DescriptorProto labelRow = DescriptorProto.newBuilder().setName("LabelRow")
                .addField(field("label", 1, FieldDescriptorProto.Type.TYPE_STRING)).build();
        Descriptor labelDescriptor = descriptor(labelRow);
        ByteString shortRow = DynamicMessage.newBuilder(labelDescriptor)
                .setField(labelDescriptor.findFieldByName("label"), "short").build().toByteString();
        ByteString longRow = DynamicMessage.newBuilder(labelDescriptor)
                .setField(labelDescriptor.findFieldByName("label"), "much too long").build().toByteString();
        String table = "projects/" + PROJECT + "/datasets/writes/tables/constrained";

        try (Connection connection = new Connection()) {
            AppendRowsResponse rejected = connection.send(request(table + "/_default", labelRow, shortRow, longRow));
            assertEquals(Status.Code.INVALID_ARGUMENT.value(), rejected.getError().getCode());
            assertEquals(1, rejected.getRowErrorsCount());
            assertEquals(1, rejected.getRowErrors(0).getIndex());
            assertEquals(RowError.RowErrorCode.FIELDS_ERROR, rejected.getRowErrors(0).getCode());
            assertTrue(rejected.getRowErrors(0).getMessage().contains("STRING(5)"),
                    rejected.getRowErrors(0).getMessage());

            AppendRowsResponse accepted = connection.send(request(table + "/_default", labelRow, shortRow));
            assertEquals(AppendRowsResponse.ResponseCase.APPEND_RESULT, accepted.getResponseCase());
        }
        given().when().get(BASE + "/datasets/writes/tables/constrained/data")
                .then().statusCode(200).body("totalRows", equalTo("1"));
    }

    @Test
    @Order(18)
    void writeStreamSchemaCarriesColumnConstraints() {
        given().contentType("application/json").body("""
                {"tableReference": {"tableId": "constrained_schema"},
                 "schema": {"fields": [
                   {"name": "label", "type": "STRING", "maxLength": "5"},
                   {"name": "amount", "type": "NUMERIC", "precision": "5", "scale": "2"},
                   {"name": "nested", "type": "RECORD", "fields": [
                     {"name": "code", "type": "BYTES", "maxLength": "8"},
                     {"name": "big", "type": "BIGNUMERIC", "precision": "40", "scale": "38"}]}]}}
                """).when().post(BASE + "/datasets/writes/tables").then().statusCode(200);
        String table = "projects/" + PROJECT + "/datasets/writes/tables/constrained_schema";

        WriteStream full = write.getWriteStream(GetWriteStreamRequest.newBuilder()
                .setName(table + "/streams/_default").setView(WriteStreamView.FULL).build());
        TableFieldSchema label = full.getTableSchema().getFields(0);
        assertEquals(5, label.getMaxLength());
        TableFieldSchema amount = full.getTableSchema().getFields(1);
        assertEquals(5, amount.getPrecision());
        assertEquals(2, amount.getScale());
        TableFieldSchema nested = full.getTableSchema().getFields(2);
        assertEquals(8, nested.getFields(0).getMaxLength());
        assertEquals(40, nested.getFields(1).getPrecision());
        assertEquals(38, nested.getFields(1).getScale());
    }

    private static ByteString arrowFixture(String name) throws Exception {
        try (java.io.InputStream in = BigQueryWriteGrpcIntegrationTest.class
                .getResourceAsStream("/bigquery/arrow/" + name)) {
            return ByteString.readFrom(in);
        }
    }

    private static AppendRowsRequest.Builder arrowRequest(String stream, String schema, String batch) throws Exception {
        AppendRowsRequest.ArrowData.Builder data = AppendRowsRequest.ArrowData.newBuilder()
                .setRows(ArrowRecordBatch.newBuilder().setSerializedRecordBatch(arrowFixture(batch)));
        if (schema != null) {
            data.setWriterSchema(ArrowSchema.newBuilder().setSerializedSchema(arrowFixture(schema)));
        }
        AppendRowsRequest.Builder request = AppendRowsRequest.newBuilder().setArrowRows(data);
        if (stream != null) {
            request.setWriteStream(stream);
        }
        return request;
    }

    @Test
    @Order(8)
    void arrowRowsAppendToCommittedStreams() throws Exception {
        given().contentType("application/json").body("""
                {"tableReference": {"tableId": "arrow"}, "schema": {"fields": [
                  {"name": "name", "type": "STRING", "mode": "REQUIRED"}, {"name": "age", "type": "INT64"},
                  {"name": "ts", "type": "TIMESTAMP"}, {"name": "d", "type": "DATE"},
                  {"name": "dt", "type": "DATETIME"}, {"name": "n", "type": "NUMERIC"},
                  {"name": "big", "type": "BIGNUMERIC"}, {"name": "tags", "type": "STRING", "mode": "REPEATED"},
                  {"name": "addr", "type": "RECORD", "fields": [{"name": "city", "type": "STRING"}]},
                  {"name": "f", "type": "FLOAT64"}, {"name": "ok", "type": "BOOL"}, {"name": "raw", "type": "BYTES"},
                  {"name": "t", "type": "TIME"}, {"name": "iv", "type": "INTERVAL"}, {"name": "small", "type": "INT64"}]}}
                """).when().post(BASE + "/datasets/writes/tables").then().statusCode(200);
        String table = "projects/" + PROJECT + "/datasets/writes/tables/arrow";
        WriteStream stream = write.createWriteStream(CreateWriteStreamRequest.newBuilder().setParent(table)
                .setWriteStream(WriteStream.newBuilder().setType(WriteStream.Type.COMMITTED)).build());
        try (Connection connection = new Connection()) {
            AppendRowsResponse first = connection.send(arrowRequest(stream.getName(), "schema.bin", "batch.bin")
                    .setOffset(Int64Value.of(0)));
            assertEquals(0, first.getAppendResult().getOffset().getValue(), first.toString());
            // Later batches reuse the connection's schema.
            assertEquals(3, connection.send(arrowRequest(null, null, "batch.bin")).getAppendResult()
                    .getOffset().getValue());
            AppendRowsResponse nullName = connection.send(arrowRequest(null, null, "batch-null-name.bin"));
            assertEquals(Status.Code.INVALID_ARGUMENT.value(), nullName.getError().getCode());
            assertEquals(1, nullName.getRowErrors(0).getIndex());
            // Switching a connection to proto rows needs a proto schema.
            assertTrue(connection.send(request(null, null, row("x", 1L))).getError().getMessage()
                    .contains("writer_schema"));
        }
        List<List<Object>> rows = given().queryParam("formatOptions.useInt64Timestamp", true)
                .when().get(BASE + "/datasets/writes/tables/arrow/data")
                .then().statusCode(200).extract().jsonPath().getList("rows.f.v");
        assertEquals(6, rows.size());
        assertEquals(Arrays.asList("ada", "36", "1704164645123456", "2024-01-01", "2024-01-02T03:04:05.000006",
                "12.5", "1.25", List.of(Map.of("v", "a"), Map.of("v", "b")), Map.of("f", List.of(Map.of("v", "London"))),
                "1.5", "true", "AQI=", "01:02:03.500000", "1-2 3 1:2:3.5", "255"), rows.get(0));
    }

    @Test
    @Order(9)
    void unaryErrorsMapToGrpcCodes() {
        assertEquals(Status.Code.INVALID_ARGUMENT, assertThrows(StatusRuntimeException.class,
                () -> write.createWriteStream(CreateWriteStreamRequest.newBuilder().setParent(TABLE)
                        .setWriteStream(WriteStream.getDefaultInstance()).build())).getStatus().getCode());
        assertEquals(Status.Code.NOT_FOUND, assertThrows(StatusRuntimeException.class,
                () -> write.createWriteStream(CreateWriteStreamRequest.newBuilder()
                        .setParent("projects/" + PROJECT + "/datasets/writes/tables/missing")
                        .setWriteStream(WriteStream.newBuilder().setType(WriteStream.Type.PENDING)).build()))
                .getStatus().getCode());
        assertEquals(Status.Code.INVALID_ARGUMENT, assertThrows(StatusRuntimeException.class,
                () -> write.finalizeWriteStream(FinalizeWriteStreamRequest.newBuilder()
                        .setName(TABLE + "/streams/_default").build())).getStatus().getCode());
        assertEquals(Status.Code.NOT_FOUND, assertThrows(StatusRuntimeException.class,
                () -> write.getWriteStream(GetWriteStreamRequest.newBuilder()
                        .setName(TABLE + "/streams/nope").build())).getStatus().getCode());
        assertNotNull(write.getWriteStream(GetWriteStreamRequest.newBuilder().setName(TABLE + "/_default").build()));
    }

    private String finalizedPendingStream(String prefix) throws Exception {
        WriteStream stream = write.createWriteStream(CreateWriteStreamRequest.newBuilder().setParent(TABLE)
                .setWriteStream(WriteStream.newBuilder().setType(WriteStream.Type.PENDING)).build());
        try (Connection connection = new Connection()) {
            connection.send(request(stream.getName(), ROW, row(prefix + "1", 1L), row(prefix + "2", 2L)));
        }
        write.finalizeWriteStream(FinalizeWriteStreamRequest.newBuilder().setName(stream.getName()).build());
        return stream.getName();
    }

    @Test
    @Order(9)
    void aStreamNamedTwiceIsCommittedOnce() throws Exception {
        String name = finalizedPendingStream("dup");
        int before = tableRows().size();
        BatchCommitWriteStreamsResponse committed = write.batchCommitWriteStreams(BatchCommitWriteStreamsRequest
                .newBuilder().setParent(TABLE).addWriteStreams(name).addWriteStreams(name).build());
        assertTrue(committed.hasCommitTime());
        assertEquals(before + 2, tableRows().size());
    }

    /**
     * Runs a Storage Write call on its own thread, with the project context the controller sets.
     * The calls go to the service directly: over gRPC, each connection's calls run on the event
     * loop Vert.x assigned it, and two connections landing on one loop could never meet.
     */
    private static <T> FutureTask<T> call(String project, Supplier<T> action) {
        FutureTask<T> task = new FutureTask<>(() -> RequestScopes.callAs(project, action));
        Thread thread = new Thread(task);
        thread.setDaemon(true);
        thread.start();
        return task;
    }

    /** Waits until {@code count} threads are blocked entering {@code monitor}. */
    private static void awaitBlockedOn(Object monitor, int count) throws InterruptedException {
        ThreadMXBean threads = ManagementFactory.getThreadMXBean();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (true) {
            long blocked = Arrays.stream(threads.dumpAllThreads(true, false))
                    .filter(info -> info.getThreadState() == Thread.State.BLOCKED && info.getLockInfo() != null
                            && info.getLockInfo().getIdentityHashCode() == System.identityHashCode(monitor)
                            && info.getLockInfo().getClassName().equals(monitor.getClass().getName()))
                    .count();
            if (blocked == count) {
                return;
            }
            assertTrue(System.nanoTime() < deadline, blocked + " of " + count + " calls reached the stream monitor");
            Thread.sleep(10);
        }
    }

    @Test
    @Order(10)
    void concurrentCommitsOfOneStreamCommitItOnce() throws Exception {
        String name = finalizedPendingStream("race");
        int before = tableRows().size();
        BatchCommitWriteStreamsRequest commit = BatchCommitWriteStreamsRequest.newBuilder().setParent(TABLE)
                .addWriteStreams(name).build();
        Object monitor = storageWrite.monitorForTest(name);
        List<FutureTask<BatchCommitWriteStreamsResponse>> results = new ArrayList<>();
        // Both commits pass every check made before the monitor, then wait on it together.
        synchronized (monitor) {
            for (int i = 0; i < 2; i++) {
                results.add(call(PROJECT, () -> storageWrite.batchCommitWriteStreams(commit)));
            }
            awaitBlockedOn(monitor, 2);
        }
        int succeeded = 0;
        for (FutureTask<BatchCommitWriteStreamsResponse> result : results) {
            BatchCommitWriteStreamsResponse response = result.get(30, TimeUnit.SECONDS);
            if (response.hasCommitTime()) {
                succeeded++;
            } else {
                assertEquals(StorageError.StorageErrorCode.STREAM_ALREADY_COMMITTED,
                        response.getStreamErrors(0).getCode());
            }
        }
        assertEquals(1, succeeded);
        assertEquals(before + 2, tableRows().size());
    }

    @Test
    @Order(11)
    void pendingStreamStateSurvivesLosingTheLiveStreams() throws Exception {
        WriteStream stream = write.createWriteStream(CreateWriteStreamRequest.newBuilder().setParent(TABLE)
                .setWriteStream(WriteStream.newBuilder().setType(WriteStream.Type.PENDING)).build());
        try (Connection connection = new Connection()) {
            connection.send(request(stream.getName(), ROW, row("kept1", 1L), row("kept2", 2L)));
        }
        int before = tableRows().size();

        storageWrite.clear();

        try (Connection connection = new Connection()) {
            AppendRowsResponse appended = connection.send(request(stream.getName(), ROW, row("kept3", 3L)));
            assertEquals(2, appended.getAppendResult().getOffset().getValue(), "offset carried over");
        }
        storageWrite.clear();
        write.finalizeWriteStream(FinalizeWriteStreamRequest.newBuilder().setName(stream.getName()).build());
        storageWrite.clear();
        assertTrue(write.batchCommitWriteStreams(BatchCommitWriteStreamsRequest.newBuilder().setParent(TABLE)
                .addWriteStreams(stream.getName()).build()).hasCommitTime());
        assertEquals(before + 3, tableRows().size());

        storageWrite.clear();
        assertTrue(write.getWriteStream(GetWriteStreamRequest.newBuilder().setName(stream.getName()).build())
                .hasCommitTime());
    }

    private WriteStream createStream(WriteStream.Type type) {
        return write.createWriteStream(CreateWriteStreamRequest.newBuilder().setParent(TABLE)
                .setWriteStream(WriteStream.newBuilder().setType(type)).build());
    }

    @Test
    @Order(12)
    void aCommittedAppendRetriedAfterACrashIsNotAppliedTwice() throws Exception {
        WriteStream stream = createStream(WriteStream.Type.COMMITTED);
        try (Connection connection = new Connection()) {
            connection.send(request(stream.getName(), ROW, row("x0", 0L)).setOffset(Int64Value.of(0)));
            storageWrite.suppressPersistForTest(true);
            try {
                connection.send(request(null, null, row("x1", 1L)).setOffset(Int64Value.of(1)));
            } finally {
                storageWrite.suppressPersistForTest(false);
            }
        }
        int before = tableRows().size();
        storageWrite.clear();
        try (Connection connection = new Connection()) {
            AppendRowsResponse retry = connection.send(request(stream.getName(), ROW, row("x1", 1L))
                    .setOffset(Int64Value.of(1)));
            assertEquals(StorageError.StorageErrorCode.OFFSET_ALREADY_EXISTS, storageError(retry).getCode());
        }
        assertEquals(before, tableRows().size());
    }

    @Test
    @Order(13)
    void aPendingCommitRetriedAfterACrashIsNotAppliedTwice() throws Exception {
        String name = finalizedPendingStream("crash");
        int before = tableRows().size();
        BatchCommitWriteStreamsRequest commit = BatchCommitWriteStreamsRequest.newBuilder().setParent(TABLE)
                .addWriteStreams(name).build();
        storageWrite.suppressPersistForTest(true);
        try {
            assertTrue(write.batchCommitWriteStreams(commit).hasCommitTime());
        } finally {
            storageWrite.suppressPersistForTest(false);
        }
        storageWrite.clear();
        assertEquals(StorageError.StorageErrorCode.STREAM_ALREADY_COMMITTED,
                write.batchCommitWriteStreams(commit).getStreamErrors(0).getCode());
        assertEquals(before + 2, tableRows().size());
    }

    @Test
    @Order(14)
    void anEmptyStreamInAnInterruptedBatchIsReconciledToo() throws Exception {
        String full = finalizedPendingStream("mixed");
        WriteStream empty = createStream(WriteStream.Type.PENDING);
        write.finalizeWriteStream(FinalizeWriteStreamRequest.newBuilder().setName(empty.getName()).build());
        BatchCommitWriteStreamsRequest commit = BatchCommitWriteStreamsRequest.newBuilder().setParent(TABLE)
                .addWriteStreams(full).addWriteStreams(empty.getName()).build();
        storageWrite.suppressPersistForTest(true);
        try {
            assertTrue(write.batchCommitWriteStreams(commit).hasCommitTime());
        } finally {
            storageWrite.suppressPersistForTest(false);
        }
        storageWrite.clear();
        assertTrue(write.getWriteStream(GetWriteStreamRequest.newBuilder().setName(empty.getName()).build())
                .hasCommitTime(), "the empty stream is committed with the rest of its batch");
        BatchCommitWriteStreamsResponse retry = write.batchCommitWriteStreams(commit);
        assertEquals(2, retry.getStreamErrorsCount());
        retry.getStreamErrorsList().forEach(error ->
                assertEquals(StorageError.StorageErrorCode.STREAM_ALREADY_COMMITTED, error.getCode()));
    }

    @Test
    @Order(15)
    void aBufferedFlushRetriedAfterACrashIsNotAppliedTwice() throws Exception {
        WriteStream stream = createStream(WriteStream.Type.BUFFERED);
        try (Connection connection = new Connection()) {
            connection.send(request(stream.getName(), ROW, row("f1", 1L), row("f2", 2L), row("f3", 3L)));
        }
        int before = tableRows().size();
        FlushRowsRequest flush = FlushRowsRequest.newBuilder().setWriteStream(stream.getName())
                .setOffset(Int64Value.of(1)).build();
        storageWrite.suppressPersistForTest(true);
        try {
            write.flushRows(flush);
        } finally {
            storageWrite.suppressPersistForTest(false);
        }
        storageWrite.clear();
        write.flushRows(flush);
        assertEquals(before + 2, tableRows().size());
        write.flushRows(FlushRowsRequest.newBuilder().setWriteStream(stream.getName())
                .setOffset(Int64Value.of(2)).build());
        assertEquals(before + 3, tableRows().size(), "the unflushed row is still held");
    }

    @Test
    @Order(16)
    void aResetDropsLiveStreamsEvenWhenTheTableIsRecreated() throws Exception {
        WriteStream stream = createStream(WriteStream.Type.PENDING);
        try (Connection connection = new Connection()) {
            connection.send(request(stream.getName(), ROW, row("old", 1L)));
        }
        given().when().post("/_floci-gcp/state/reset").then().statusCode(200);
        seed();

        try (Connection connection = new Connection()) {
            AppendRowsResponse append = connection.send(request(stream.getName(), ROW, row("stale", 2L)));
            assertEquals(StorageError.StorageErrorCode.STREAM_NOT_FOUND, storageError(append).getCode());
        }
        assertEquals(StorageError.StorageErrorCode.STREAM_NOT_FOUND, write.batchCommitWriteStreams(
                BatchCommitWriteStreamsRequest.newBuilder().setParent(TABLE).addWriteStreams(stream.getName())
                        .build()).getStreamErrors(0).getCode());
        List<List<Object>> rows = tableRows();
        assertTrue(rows == null || rows.isEmpty(), "no pre-reset rows reach the recreated table");
    }

    @Test
    @Order(17)
    void aCallInFlightAcrossAResetDoesNotResurrectItsStream() throws Exception {
        String name = createStream(WriteStream.Type.PENDING).getName();
        Object monitor = storageWrite.monitorForTest(name);
        FutureTask<FinalizeWriteStreamResponse> finalize;
        // The finalize holds the stream from before the reset and saves it after.
        synchronized (monitor) {
            finalize = call(PROJECT, () -> storageWrite.finalizeWriteStream(name));
            awaitBlockedOn(monitor, 1);
            given().when().post("/_floci-gcp/state/reset").then().statusCode(200);
        }
        finalize.get(30, TimeUnit.SECONDS);
        seed();

        assertEquals(Status.Code.NOT_FOUND, assertThrows(StatusRuntimeException.class,
                () -> write.getWriteStream(GetWriteStreamRequest.newBuilder().setName(name).build()))
                .getStatus().getCode());
    }

    @Test
    @Order(18)
    void pipelinedAppendsOnOneConnectionAreAllAcknowledged() throws Exception {
        int appends = 200;
        List<AppendRowsResponse> responses = new ArrayList<>();
        try (Connection connection = new Connection()) {
            // A client that pipelines sends the next append without waiting for the previous response.
            for (int index = 0; index < appends; index++) {
                connection.sendAsync(request(index == 0 ? TABLE + "/_default" : null,
                        index == 0 ? ROW : null, row("pipelined-" + index, null)));
            }
            for (int index = 0; index < appends; index++) {
                responses.add(connection.await());
            }
        }

        assertEquals(appends, responses.stream().filter(AppendRowsResponse::hasAppendResult).count(),
                "every pipelined append is acknowledged");
        assertEquals(IntStream.range(0, appends).mapToObj(index -> "pipelined-" + index).toList(),
                tableRows().stream().map(row -> String.valueOf(row.getFirst())).toList());
    }
}
