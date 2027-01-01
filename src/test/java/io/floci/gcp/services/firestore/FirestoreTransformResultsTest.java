package io.floci.gcp.services.firestore;

import com.google.firestore.v1.ArrayValue;
import com.google.firestore.v1.BatchWriteRequest;
import com.google.firestore.v1.BatchWriteResponse;
import com.google.firestore.v1.CommitRequest;
import com.google.firestore.v1.CommitResponse;
import com.google.firestore.v1.Document;
import com.google.firestore.v1.DocumentTransform;
import com.google.firestore.v1.DocumentTransform.FieldTransform;
import com.google.firestore.v1.GetDocumentRequest;
import com.google.firestore.v1.Precondition;
import com.google.firestore.v1.Value;
import com.google.firestore.v1.Write;
import com.google.firestore.v1.WriteRequest;
import com.google.firestore.v1.WriteResponse;
import com.google.firestore.v1.WriteResult;
import com.google.protobuf.NullValue;
import io.floci.core.storage.InMemoryStorage;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The results of field transforms in the answer to a write, one for each transform and in the same order. */
class FirestoreTransformResultsTest {

    private static final String DB = "projects/p1/databases/(default)";
    private static final String NAME = DB + "/documents/counters/visits";
    private static final Value NULL = Value.newBuilder().setNullValue(NullValue.NULL_VALUE).build();
    private static final List<FieldTransform> TRANSFORMS = List.of(
            FieldTransform.newBuilder().setFieldPath("at")
                    .setSetToServerValue(FieldTransform.ServerValue.REQUEST_TIME).build(),
            FieldTransform.newBuilder().setFieldPath("n").setIncrement(number(2)).build(),
            FieldTransform.newBuilder().setFieldPath("n").setIncrement(number(3)).build(),
            FieldTransform.newBuilder().setFieldPath("tags").setAppendMissingElements(one()).build(),
            FieldTransform.newBuilder().setFieldPath("tags").setRemoveAllFromArray(one()).build());
    private static final Write PLAIN = Write.newBuilder()
            .setUpdate(Document.newBuilder().setName(NAME).putFields("n", number(1))).build();
    private static final Write TRANSFORMED = PLAIN.toBuilder().addAllUpdateTransforms(TRANSFORMS).build();

    private FirestoreController controller;

    @BeforeEach
    void setUp() {
        controller = new FirestoreController(new FirestoreService(new InMemoryStorage<>()));
    }

    @Test
    void commitReturnsTheResultOfEachTransform() {
        Answer<CommitResponse> answer = new Answer<>();

        controller.commit(CommitRequest.newBuilder().setDatabase(DB)
                .addWrites(TRANSFORMED).addWrites(PLAIN).build(), answer);

        assertResults(3, 6, answer.only().getWriteResults(0));
        assertEquals(List.of(), answer.only().getWriteResults(1).getTransformResultsList());
    }

    @Test
    void batchWriteReturnsTheResultOfEachTransform() {
        Answer<BatchWriteResponse> answer = new Answer<>();

        controller.batchWrite(BatchWriteRequest.newBuilder().setDatabase(DB).addWrites(TRANSFORMED).build(), answer);

        assertResults(3, 6, answer.only().getWriteResults(0));
    }

    @Test
    void writeStreamReturnsTheResultOfEachTransform() {
        Answer<WriteResponse> answer = new Answer<>();

        controller.write(answer).onNext(WriteRequest.newBuilder().setDatabase(DB).addWrites(TRANSFORMED).build());

        assertResults(3, 6, answer.only().getWriteResults(0));
    }

    @Test
    void aWriteOfOnlyTransformsReturnsTheirResults() {
        Answer<CommitResponse> answer = new Answer<>();
        Write transform = Write.newBuilder().setTransform(DocumentTransform.newBuilder()
                .setDocument(NAME).addAllFieldTransforms(TRANSFORMS)).build();

        controller.commit(CommitRequest.newBuilder().setDatabase(DB)
                .addWrites(PLAIN).addWrites(transform).build(), answer);

        assertResults(3, 6, answer.only().getWriteResults(1));
    }

    @Test
    void maximumAndMinimumReturnTheNumberTheyKeep() {
        Value half = Value.newBuilder().setDoubleValue(7.5).build();
        Write write = Write.newBuilder()
                .setUpdate(Document.newBuilder().setName(NAME).putFields("n", number(5)))
                .addUpdateTransforms(FieldTransform.newBuilder().setFieldPath("n").setMaximum(half))
                .addUpdateTransforms(FieldTransform.newBuilder().setFieldPath("n").setMinimum(number(3)))
                .addUpdateTransforms(FieldTransform.newBuilder().setFieldPath("n").setMaximum(number(1)))
                .addUpdateTransforms(FieldTransform.newBuilder().setFieldPath("missing").setMinimum(number(4)))
                .build();
        Answer<CommitResponse> answer = new Answer<>();

        controller.commit(CommitRequest.newBuilder().setDatabase(DB).addWrites(write).build(), answer);

        assertEquals(List.of(half, number(3), number(3), number(4)),
                answer.only().getWriteResults(0).getTransformResultsList());
    }

    @Test
    void aWriteOfOnlyTransformsCreatesAMissingDocument() {
        Write transform = Write.newBuilder().setTransform(DocumentTransform.newBuilder()
                .setDocument(NAME).addAllFieldTransforms(TRANSFORMS)).build();
        Answer<CommitResponse> answer = new Answer<>();

        controller.commit(CommitRequest.newBuilder().setDatabase(DB).addWrites(transform).build(), answer);

        assertResults(2, 5, answer.only().getWriteResults(0));
        Answer<Document> read = new Answer<>();
        controller.getDocument(GetDocumentRequest.newBuilder().setName(NAME).build(), read);
        assertEquals(number(5), read.only().getFieldsOrThrow("n"));
        assertEquals(answer.only().getCommitTime(), read.only().getCreateTime());
        assertEquals(read.only().getCreateTime(), read.only().getUpdateTime());
    }

    @Test
    void aWriteOfOnlyTransformsThatNeedsTheDocumentDoesNotCreateIt() {
        Write transform = Write.newBuilder().setTransform(DocumentTransform.newBuilder()
                .setDocument(NAME).addAllFieldTransforms(TRANSFORMS))
                .setCurrentDocument(Precondition.newBuilder().setExists(true)).build();
        Answer<CommitResponse> answer = new Answer<>();

        controller.commit(CommitRequest.newBuilder().setDatabase(DB).addWrites(transform).build(), answer);

        assertEquals(Status.Code.NOT_FOUND, Status.fromThrowable(answer.error).getCode());
        Answer<Document> read = new Answer<>();
        controller.getDocument(GetDocumentRequest.newBuilder().setName(NAME).build(), read);
        assertEquals(Status.Code.NOT_FOUND, Status.fromThrowable(read.error).getCode());
    }

    private static void assertResults(long first, long second, WriteResult result) {
        List<Value> results = result.getTransformResultsList();
        assertEquals(TRANSFORMS.size(), results.size());
        assertTrue(results.get(0).hasTimestampValue());
        // Google's emulator gives null for both array transforms.
        assertEquals(List.of(number(first), number(second), NULL, NULL), results.subList(1, results.size()));
    }

    private static Value number(long value) {
        return Value.newBuilder().setIntegerValue(value).build();
    }

    private static ArrayValue one() {
        return ArrayValue.newBuilder().addValues(number(1)).build();
    }

    private static final class Answer<T> implements StreamObserver<T> {

        private final List<T> messages = new ArrayList<>();
        private Throwable error;

        T only() {
            assertNull(error);
            assertEquals(1, messages.size());
            return messages.getFirst();
        }

        @Override
        public void onNext(T value) {
            messages.add(value);
        }

        @Override
        public void onError(Throwable t) {
            error = t;
        }

        @Override
        public void onCompleted() {
            // Nothing to record.
        }
    }
}
