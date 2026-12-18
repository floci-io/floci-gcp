package io.floci.gcp.services.pubsub;

import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.pubsub.model.StoredSchema;
import io.floci.gcp.services.pubsub.model.StoredSchemaRevision;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.apache.avro.Schema;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

/** Pub/Sub schemas and their revisions. Only Avro schemas are supported. */
@ApplicationScoped
public class PubSubSchemaService {

    private static final Logger LOG = Logger.getLogger(PubSubSchemaService.class);

    static final String AVRO = "AVRO";
    static final String TYPE_UNSPECIFIED = "TYPE_UNSPECIFIED";
    static final int MOST_REVISIONS = 20;

    private static final String INVALID_ARGUMENT = "Request contains an invalid argument.";
    private static final String SCHEMA_DOCS =
            " Refer to https://cloud.google.com/pubsub/docs/schemas for more information.";

    private final StorageBackend<String, StoredSchema> store;
    private final Clock clock;
    private final Supplier<String> revisionIds;
    // Held for every read, change and write of a schema record, so two changes never start from the same record.
    // Nothing else is locked while it is held. A change writes a new record and leaves the stored one as it was,
    // so a reader without the lock sees the record before the change or after it.
    private final Object changes = new Object();

    /** One revision of a schema under the name a response gives it. */
    public record Revision(String name, String type, String revisionId, String definition, String createTime) {}

    @Inject
    public PubSubSchemaService(StorageFactory storageFactory) {
        this(storageFactory.createGlobal("pubsub-schemas", "pubsub-schemas.json",
                new TypeReference<Map<String, StoredSchema>>() {}), Clock.systemUTC(),
                PubSubSchemaService::randomRevisionId);
    }

    PubSubSchemaService(StorageBackend<String, StoredSchema> store, Clock clock, Supplier<String> revisionIds) {
        this.store = store;
        this.clock = clock;
        this.revisionIds = revisionIds;
    }

    public Revision create(String parent, String schemaId, String type, String definition) {
        SchemaName name = SchemaName.parseWithoutRevision(parent + "/schemas/" + schemaId);
        LOG.infof("createSchema name=%s", name.schema());
        parsed(type, definition);
        synchronized (changes) {
            if (store.get(name.schema()).isPresent()) {
                throw GcpException.alreadyExists(
                        "Resource already exists in the project (resource=" + name.schema() + ").");
            }
            StoredSchema schema = new StoredSchema(name.schema(), type);
            StoredSchemaRevision revision = newRevision(schema, definition);
            store.put(name.schema(), with(schema, revision));
            return view(schema, revision, name.schema());
        }
    }

    /** Returns the newest revision, or the one the name ends with. */
    public Revision get(String name) {
        SchemaName parsed = SchemaName.parse(name);
        StoredSchema schema = store.get(parsed.schema()).orElseThrow(() -> notFound(name));
        if (!parsed.pinned()) {
            return view(schema, newest(schema), parsed.schema());
        }
        StoredSchemaRevision revision = revision(schema, parsed.revision()).orElseThrow(() -> notFound(name));
        return view(schema, revision, parsed.at(revision.getRevisionId()));
    }

    public List<Revision> list(String parent) {
        String prefix = "projects/" + SchemaName.projectOf(parent) + "/schemas/";
        return store.scan(key -> key.startsWith(prefix)).stream()
                .sorted(Comparator.comparing(StoredSchema::getName))
                .map(schema -> view(schema, newest(schema), schema.getName()))
                .toList();
    }

    /** Returns every revision, newest first. */
    public List<Revision> listRevisions(String name) {
        SchemaName parsed = SchemaName.parse(name);
        StoredSchema schema = store.get(parsed.schema()).orElseThrow(() -> notFound(name));
        return schema.getRevisions().reversed().stream()
                .map(revision -> view(schema, revision, parsed.at(revision.getRevisionId())))
                .toList();
    }

    /**
     * Adds a revision to the schema that {@code schemaName} names. Pub/Sub reads the target from the schema in the
     * request and uses the name of the request only to report a schema that does not exist.
     */
    public Revision commit(String requestName, String schemaName, String type, String definition) {
        SchemaName target = SchemaName.parse(schemaName);
        LOG.infof("commitSchema name=%s", target.schema());
        Schema next = parsed(type, definition);
        synchronized (changes) {
            StoredSchema schema = store.get(target.schema()).orElseThrow(() -> notFound(requestName));
            requireRoom(schema);
            StoredSchemaRevision previous = newest(schema);
            Optional<String> conflict = AvroCompatibility.conflict(
                    AvroDefinition.parse(previous.getDefinition()), next);
            if (conflict.isPresent()) {
                throw GcpException.failedPrecondition("Compatibility checking failed to commit a schema revision for "
                        + "(schema=\"" + target.given() + "\"). (reason=\"Revision is incompatible with previous "
                        + "revision: " + previous.getRevisionId() + ". Failed with error: " + conflict.get() + ")."
                        + SCHEMA_DOCS);
            }
            StoredSchemaRevision revision = newRevision(schema, definition);
            store.put(schema.getName(), with(schema, revision));
            return view(schema, revision, target.at(revision.getRevisionId()));
        }
    }

    /** Adds a revision with the definition of an older one. */
    public Revision rollback(String name, String revisionId) {
        if (revisionId == null || revisionId.isEmpty()) {
            throw GcpException.invalidArgument(INVALID_ARGUMENT);
        }
        SchemaName parsed = SchemaName.parse(name);
        LOG.infof("rollbackSchema name=%s", parsed.schema());
        synchronized (changes) {
            StoredSchema schema = store.get(parsed.schema()).orElseThrow(() -> notFound(name));
            StoredSchemaRevision source = revision(schema, revisionId).orElseThrow(() -> notFound(parsed.schema()));
            if (source == newest(schema)) {
                throw GcpException.failedPrecondition("Cannot rollback to the latest revision: (schema=\""
                        + name + "\")." + SCHEMA_DOCS);
            }
            requireRoom(schema);
            StoredSchemaRevision revision = newRevision(schema, source.getDefinition());
            store.put(schema.getName(), with(schema, revision));
            return view(schema, revision, parsed.at(revision.getRevisionId()));
        }
    }

    public Revision deleteRevision(String name) {
        if (!SchemaName.namesRevision(name)) {
            throw GcpException.invalidArgument(INVALID_ARGUMENT);
        }
        SchemaName parsed = SchemaName.parse(name);
        LOG.infof("deleteSchemaRevision name=%s", parsed.schema());
        synchronized (changes) {
            StoredSchema schema = store.get(parsed.schema()).orElseThrow(() -> notFound(name));
            if (schema.getRevisions().size() == 1) {
                throw GcpException.failedPrecondition("This schema contains only one revision, which can only be "
                        + "deleted by deleting the parent schema: (schema=\"" + name + "\")." + SCHEMA_DOCS);
            }
            StoredSchemaRevision revision = revision(schema, parsed.revision()).orElseThrow(() -> notFound(name));
            List<StoredSchemaRevision> kept = new ArrayList<>(schema.getRevisions());
            kept.remove(revision);
            store.put(schema.getName(), copy(schema, kept));
            return view(schema, revision, parsed.at(revision.getRevisionId()));
        }
    }

    public void delete(String name) {
        SchemaName parsed = SchemaName.parseWithoutRevision(name);
        LOG.infof("deleteSchema name=%s", parsed.schema());
        synchronized (changes) {
            if (store.get(parsed.schema()).isEmpty()) {
                throw notFound(name);
            }
            store.delete(parsed.schema());
        }
    }

    public void validateSchema(String parent, String type, String definition) {
        SchemaName.projectOf(parent, () -> GcpException.invalidArgument(INVALID_ARGUMENT));
        parsed(type, definition);
    }

    /**
     * Checks a message against a stored schema, or against the given definition when no name is given.
     * A request that carries neither passes a null type.
     */
    public void validateMessage(String parent, String name, String type, String definition,
            AvroMessages.Encoding encoding, byte[] message) {
        SchemaName.projectOf(parent);
        if (encoding == null) {
            throw invalidArgumentNamed("Invalid message encoding type: ENCODING_UNSPECIFIED");
        }
        Schema schema;
        if (name != null && !name.isEmpty()) {
            schema = AvroDefinition.parse(get(name).definition());
        } else if (type != null) {
            schema = parsed(type, definition);
        } else {
            throw invalidArgumentNamed("Must provide either a schema name or an inline Schema object.");
        }
        AvroMessages.validate(schema, encoding, message);
    }

    private static Schema parsed(String type, String definition) {
        if (type == null || type.isEmpty() || type.equals(TYPE_UNSPECIFIED)) {
            throw GcpException.invalidArgument("The schema's type must be specified.");
        }
        if (!type.equals(AVRO)) {
            throw GcpException.unimplemented("floci-gcp supports AVRO schemas only, not " + type + ".");
        }
        return AvroDefinition.parse(definition);
    }

    private static void requireRoom(StoredSchema schema) {
        if (schema.getRevisions().size() >= MOST_REVISIONS) {
            throw GcpException.resourceExhausted("You have exceeded your revisions per schema quota (schema=\""
                    + schema.getName() + "\"). Refer to https://cloud.google.com/pubsub/quotas for more "
                    + "information.");
        }
    }

    private StoredSchemaRevision newRevision(StoredSchema schema, String definition) {
        String id = revisionIds.get();
        while (revision(schema, id).isPresent()) {
            id = revisionIds.get();
        }
        return new StoredSchemaRevision(id, definition, clock.instant().truncatedTo(ChronoUnit.MILLIS).toString());
    }

    private static StoredSchema with(StoredSchema schema, StoredSchemaRevision added) {
        List<StoredSchemaRevision> revisions = new ArrayList<>(schema.getRevisions());
        revisions.add(added);
        return copy(schema, revisions);
    }

    private static StoredSchema copy(StoredSchema schema, List<StoredSchemaRevision> revisions) {
        StoredSchema copy = new StoredSchema(schema.getName(), schema.getType());
        copy.setRevisions(revisions);
        return copy;
    }

    private static Optional<StoredSchemaRevision> revision(StoredSchema schema, String revisionId) {
        return schema.getRevisions().stream()
                .filter(revision -> revision.getRevisionId().equals(revisionId)).findFirst();
    }

    private static StoredSchemaRevision newest(StoredSchema schema) {
        return schema.getRevisions().getLast();
    }

    private static Revision view(StoredSchema schema, StoredSchemaRevision revision, String name) {
        return new Revision(name, schema.getType(), revision.getRevisionId(), revision.getDefinition(),
                revision.getCreateTime());
    }

    private static String randomRevisionId() {
        return String.format("%08x", ThreadLocalRandom.current().nextInt());
    }

    private static GcpException notFound(String name) {
        return GcpException.notFound("Resource not found (resource=" + name + ").");
    }

    private static GcpException invalidArgumentNamed(String argument) {
        return GcpException.invalidArgument(
                "You have passed an invalid argument to the service (argument=" + argument + ").");
    }
}
