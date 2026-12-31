package io.floci.gcp.services.datastore;

import com.google.datastore.v1.CompositeFilter;
import com.google.datastore.v1.Entity;
import com.google.datastore.v1.Filter;
import com.google.datastore.v1.GqlQuery;
import com.google.datastore.v1.GqlQueryParameter;
import com.google.datastore.v1.Key;
import com.google.datastore.v1.KindExpression;
import com.google.datastore.v1.Mutation;
import com.google.datastore.v1.PartitionId;
import com.google.datastore.v1.PropertyFilter;
import com.google.datastore.v1.PropertyReference;
import com.google.datastore.v1.Query;
import com.google.datastore.v1.Value;
import io.floci.core.storage.InMemoryStorage;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.GqlParser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DatastoreAncestorQueryServiceTest {

    private static final String PROJECT = "p1";
    private static final Key ALICE = key("", "Author", "alice");
    private static final Key BOB = key("", "Author", "bob");
    private static final Key POST = key("", "Author", "alice", "Post", "first");
    private static final Key COMMENT = key("", "Author", "alice", "Post", "first", "Comment", "c1");
    private static final Key POST_OF_BOB = key("", "Author", "bob", "Post", "first");
    private static final Key OTHER_NS_ALICE = key("other", "Author", "alice");
    private static final Key OTHER_NS_POST = key("other", "Author", "alice", "Post", "first");

    private DatastoreService service;

    @BeforeEach
    void setUp() {
        service = new DatastoreService(new InMemoryStorage<>());
        for (Key key : List.of(ALICE, BOB, POST, COMMENT, POST_OF_BOB, OTHER_NS_ALICE)) {
            service.applyMutation(PROJECT, Mutation.newBuilder()
                    .setUpsert(Entity.newBuilder().setKey(key)).build(), Instant.now());
        }
    }

    @Test
    void aQueryWithoutAKindReturnsEveryKindOfItsNamespace() {
        assertEquals(Set.of(ALICE, BOB, POST, COMMENT, POST_OF_BOB), run(Query.getDefaultInstance()));
    }

    @Test
    void aQueryWithoutAKindInANamedNamespaceReturnsOnlyThatNamespace() {
        service.applyMutation(PROJECT, Mutation.newBuilder()
                .setUpsert(Entity.newBuilder().setKey(OTHER_NS_POST)).build(), Instant.now());

        assertEquals(Set.of(OTHER_NS_ALICE, OTHER_NS_POST),
                runInNamespace("other", Query.getDefaultInstance()));
    }

    @Test
    void anAncestorQueryWithoutAKindReturnsTheAncestorAndAllItsDescendants() {
        assertEquals(Set.of(ALICE, POST, COMMENT),
                run(Query.newBuilder().setFilter(hasAncestor(ALICE)).build()));
    }

    @Test
    void gqlFiltersByAnAncestor() {
        assertEquals(Set.of(POST), run(GqlParser.toStructuredQuery(GqlQuery.newBuilder()
                .setQueryString("SELECT * FROM Post WHERE __key__ HAS ANCESTOR @author")
                .putNamedBindings("author", GqlQueryParameter.newBuilder()
                        .setValue(Value.newBuilder().setKeyValue(ALICE)).build()).build())));
        assertEquals(Set.of(POST), run(GqlParser.toStructuredQuery(GqlQuery.newBuilder()
                .setAllowLiterals(true)
                .setQueryString("SELECT * FROM Post WHERE __key__ HAS ANCESTOR KEY(Author, 'alice')").build())));
    }

    @Test
    void gqlSupportsKindlessAncestorAndMultiSegmentAndNumericKeyLiterals() {
        Key numericParent = Key.newBuilder()
                .setPartitionId(PartitionId.newBuilder().setProjectId(PROJECT))
                .addPath(Key.PathElement.newBuilder().setKind("Author").setId(7))
                .build();
        Key numericPost = numericParent.toBuilder()
                .addPath(Key.PathElement.newBuilder().setKind("Post").setName("num"))
                .build();
        service.applyMutation(PROJECT, Mutation.newBuilder()
                .setUpsert(Entity.newBuilder().setKey(numericPost)).build(), Instant.now());

        assertEquals(Set.of(ALICE, POST, COMMENT), run(GqlParser.toStructuredQuery(GqlQuery.newBuilder()
                .setAllowLiterals(true)
                .setQueryString("SELECT * WHERE __key__ HAS ANCESTOR KEY(Author, 'alice')")
                .build())));
        assertEquals(Set.of(COMMENT), run(GqlParser.toStructuredQuery(GqlQuery.newBuilder()
                .setAllowLiterals(true)
                .setQueryString("SELECT * FROM Comment WHERE __key__ HAS ANCESTOR KEY(Author, 'alice', Post, 'first')")
                .build())));
        assertEquals(Set.of(numericPost), run(GqlParser.toStructuredQuery(GqlQuery.newBuilder()
                .setAllowLiterals(true)
                .setQueryString("SELECT * FROM Post WHERE __key__ HAS ANCESTOR KEY(Author, 7)")
                .build())));
    }

    @Test
    void gqlKeyLiteralInheritsQueryNamespaceUnlessOverridden() {
        service.applyMutation(PROJECT, Mutation.newBuilder()
                .setUpsert(Entity.newBuilder().setKey(OTHER_NS_POST)).build(), Instant.now());
        PartitionId otherPartition = PartitionId.newBuilder().setProjectId(PROJECT).setNamespaceId("other").build();

        Query inherited = GqlParser.toStructuredQuery(GqlQuery.newBuilder()
                .setAllowLiterals(true)
                .setQueryString("SELECT * FROM Post WHERE __key__ HAS ANCESTOR KEY(Author, 'alice')")
                .build(), otherPartition);
        assertEquals(Set.of(OTHER_NS_POST), runInNamespace("other", inherited));

        Query explicitMismatch = GqlParser.toStructuredQuery(GqlQuery.newBuilder()
                .setAllowLiterals(true)
                .setQueryString("SELECT * FROM Post WHERE __key__ HAS ANCESTOR KEY(NAMESPACE('other'), Author, 'alice')")
                .build());
        GcpException refused = assertThrows(GcpException.class, () -> run(explicitMismatch));
        assertEquals("INVALID_ARGUMENT", refused.getGcpStatus());
    }

    @Test
    void gqlCombinesHasAncestorWithPropertyFilterAndPositionalBinding() {
        Key publishedPost = key("", "Author", "alice", "Post", "second");
        service.applyMutation(PROJECT, Mutation.newBuilder()
                .setUpsert(Entity.newBuilder()
                        .setKey(publishedPost)
                        .putProperties("status", Value.newBuilder().setStringValue("published").build()))
                .build(), Instant.now());

        Query query = GqlParser.toStructuredQuery(GqlQuery.newBuilder()
                .setAllowLiterals(true)
                .setQueryString("SELECT * FROM Post WHERE __key__ HAS ANCESTOR @1 AND status = 'published'")
                .addPositionalBindings(GqlQueryParameter.newBuilder()
                        .setValue(Value.newBuilder().setKeyValue(ALICE)))
                .build());

        assertEquals(Set.of(publishedPost), run(query));
    }

    @Test
    void anAncestorOfAnotherNamespaceOrWithoutAPathIsRefused() {
        for (Key ancestor : List.of(key("other", "Author", "alice"), key(""))) {
            Query query = Query.newBuilder().addKind(KindExpression.newBuilder().setName("Post"))
                    .setFilter(hasAncestor(ancestor)).build();
            GcpException refused = assertThrows(GcpException.class, () -> run(query));
            assertEquals("INVALID_ARGUMENT", refused.getGcpStatus());
        }
    }

    @Test
    void invalidAncestorIsRefusedEvenWhenKindHasNoEntitiesOrInsideCompositeFilter() {
        Key incomplete = Key.newBuilder()
                .setPartitionId(PartitionId.newBuilder().setProjectId(PROJECT))
                .addPath(Key.PathElement.newBuilder().setKind("Author"))
                .build();
        Key otherProject = Key.newBuilder()
                .setPartitionId(PartitionId.newBuilder().setProjectId("other-project"))
                .addPath(Key.PathElement.newBuilder().setKind("Author").setName("alice"))
                .build();

        for (Key invalid : List.of(key(""), key("other", "Author", "alice"), incomplete, otherProject)) {
            Query emptyKind = Query.newBuilder()
                    .addKind(KindExpression.newBuilder().setName("NonExistent"))
                    .setFilter(hasAncestor(invalid))
                    .build();
            assertEquals("INVALID_ARGUMENT", assertThrows(GcpException.class, () -> run(emptyKind)).getGcpStatus());

            Query composite = Query.newBuilder()
                    .addKind(KindExpression.newBuilder().setName("Post"))
                    .setFilter(Filter.newBuilder().setCompositeFilter(CompositeFilter.newBuilder()
                            .setOp(CompositeFilter.Operator.AND)
                            .addFilters(hasAncestor(invalid))))
                    .build();
            assertEquals("INVALID_ARGUMENT", assertThrows(GcpException.class, () -> run(composite)).getGcpStatus());
        }
    }

    @Test
    void unboundGqlHasAncestorParameterOrEmptyKeyLiteralIsRefused() {
        GcpException unbound = assertThrows(GcpException.class, () -> GqlParser.toStructuredQuery(GqlQuery.newBuilder()
                .setQueryString("SELECT * FROM Post WHERE __key__ HAS ANCESTOR @missing")
                .build()));
        assertEquals("INVALID_ARGUMENT", unbound.getGcpStatus());

        GcpException emptyKey = assertThrows(GcpException.class, () -> GqlParser.toStructuredQuery(GqlQuery.newBuilder()
                .setAllowLiterals(true)
                .setQueryString("SELECT * FROM Post WHERE __key__ HAS ANCESTOR KEY()")
                .build()));
        assertEquals("INVALID_ARGUMENT", emptyKey.getGcpStatus());
    }

    private Set<Key> run(Query query) {
        return runInNamespace("", query);
    }

    private Set<Key> runInNamespace(String namespace, Query query) {
        PartitionId partition = PartitionId.newBuilder()
                .setProjectId(PROJECT)
                .setNamespaceId(namespace)
                .build();
        return service.runQuery(PROJECT, partition, query).stream()
                .map(entity -> service.toProto(entity).getKey()).collect(Collectors.toSet());
    }

    private static Filter hasAncestor(Key ancestor) {
        return Filter.newBuilder().setPropertyFilter(PropertyFilter.newBuilder()
                .setProperty(PropertyReference.newBuilder().setName("__key__"))
                .setOp(PropertyFilter.Operator.HAS_ANCESTOR)
                .setValue(Value.newBuilder().setKeyValue(ancestor))).build();
    }

    private static Key key(String namespace, String... path) {
        Key.Builder key = Key.newBuilder().setPartitionId(PartitionId.newBuilder()
                .setProjectId(PROJECT).setNamespaceId(namespace));
        for (int i = 0; i < path.length; i += 2) {
            key.addPath(Key.PathElement.newBuilder().setKind(path[i]).setName(path[i + 1]));
        }
        return key.build();
    }
}
