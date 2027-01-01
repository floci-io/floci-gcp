package io.floci.gcp.services.pubsub;

import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.services.iam.IamService;
import io.floci.gcp.services.pubsub.model.StoredSchema;
import io.floci.gcp.services.pubsub.model.StoredSchemaRevision;
import io.floci.gcp.services.pubsub.model.StoredSchemaSettings;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.apache.avro.Schema;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
    // What each message of a topic with a schema has.
    static final String NAME_ATTRIBUTE = "googclient_schemaname";
    static final String ENCODING_ATTRIBUTE = "googclient_schemaencoding";
    static final String REVISION_ATTRIBUTE = "googclient_schemarevisionid";

    private static final String INVALID_ARGUMENT = "Request contains an invalid argument.";
    private static final String SCHEMA_DOCS =
            " Refer to https://cloud.google.com/pubsub/docs/schemas for more information.";
    private static final List<String> METADATA_FIELDS =
            List.of("subscription_name", "message_id", "publish_time", "attributes");
    private static final String DELETED_SCHEMA = "_deleted-schema_";
    private static final String DELETED_REVISION = "_deleted-schema-revision_";

    private final StorageBackend<String, StoredSchema> store;
    private final Clock clock;
    private final IamService iamService;
    private final Supplier<String> revisionIds;
    // Held for every read, change and write of a schema record, so two changes never start from the same record.
    // Nothing else is locked while it is held. A change writes a new record and leaves the stored one as it was,
    // so a reader without the lock sees the record before the change or after it.
    private final Object changes = new Object();
    // The place of the newest revision of any schema. Read and written with the lock held, negative until first used.
    private long lastOrder = -1;

    /** One revision of a schema under the name a response gives it. */
    public record Revision(String name, String type, String revisionId, String definition, String createTime) {}

    @Inject
    public PubSubSchemaService(StorageFactory storageFactory, IamService iamService) {
        this(storageFactory.createGlobal("pubsub-schemas", "pubsub-schemas.json",
                new TypeReference<Map<String, StoredSchema>>() {}), Clock.systemUTC(), iamService,
                PubSubSchemaService::randomRevisionId);
    }

    PubSubSchemaService(StorageBackend<String, StoredSchema> store, Clock clock, IamService iamService) {
        this(store, clock, iamService, PubSubSchemaService::randomRevisionId);
    }

    PubSubSchemaService(StorageBackend<String, StoredSchema> store, Clock clock, IamService iamService,
            Supplier<String> revisionIds) {
        this.store = store;
        this.clock = clock;
        this.iamService = iamService;
        this.revisionIds = revisionIds;
    }

    public Revision create(String parent, String schemaId, String type, String definition) {
        SchemaName name = SchemaName.parseWithoutRevision(parent + "/schemas/" + schemaId);
        PubSubResourceName.SCHEMA.requireValid(name.schema());
        LOG.infof("createSchema name=%s", name.schema());
        parsed(type, definition);
        synchronized (changes) {
            if (store.get(name.schema()).isPresent()) {
                throw GcpException.alreadyExists(
                        "Resource already exists in the project (resource=" + name.schema() + ").");
            }
            StoredSchema schema = new StoredSchema(name.schema(), type);
            schema.setUid(randomUid());
            StoredSchemaRevision revision = newRevision(schema, definition);
            store.put(name.schema(), with(schema, revision));
            return view(schema, revision, name.schema());
        }
    }

    /** Returns the newest revision, or the one the name ends with. */
    public Revision get(String name) {
        SchemaName parsed = requireName(SchemaName.parse(name));
        StoredSchema schema = find(parsed.schema()).orElseThrow(() -> notFound(name));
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
        SchemaName parsed = requireName(SchemaName.parse(name));
        StoredSchema schema = find(parsed.schema()).orElseThrow(() -> notFound(name));
        return schema.getRevisions().reversed().stream()
                .map(revision -> view(schema, revision, parsed.at(revision.getRevisionId())))
                .toList();
    }

    /**
     * Adds a revision to the schema that {@code schemaName} names. Pub/Sub reads the target from the schema in the
     * request and uses the name of the request only to report a schema that does not exist.
     */
    public Revision commit(String requestName, String schemaName, String type, String definition) {
        SchemaName target = requireName(SchemaName.parse(schemaName));
        LOG.infof("commitSchema name=%s", target.schema());
        Schema next = parsed(type, definition);
        synchronized (changes) {
            StoredSchema schema = find(target.schema()).orElseThrow(() -> notFound(requestName));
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
        SchemaName parsed = requireName(SchemaName.parse(name));
        LOG.infof("rollbackSchema name=%s", parsed.schema());
        synchronized (changes) {
            StoredSchema schema = find(parsed.schema()).orElseThrow(() -> notFound(name));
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
        SchemaName parsed = requireName(SchemaName.parse(name));
        LOG.infof("deleteSchemaRevision name=%s", parsed.schema());
        synchronized (changes) {
            StoredSchema schema = find(parsed.schema()).orElseThrow(() -> notFound(name));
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
        SchemaName parsed = requireName(SchemaName.parseWithoutRevision(name));
        LOG.infof("deleteSchema name=%s", parsed.schema());
        synchronized (changes) {
            if (store.get(parsed.schema()).isEmpty()) {
                throw notFound(name);
            }
            iamService.deleteResourceAndPolicy(parsed.schema(), () -> store.delete(parsed.schema()));
        }
    }

    /** Refuses a name that is not one of a schema that exists. A name with a revision has no policy. */
    public void requireForPolicy(String name) {
        SchemaName parsed = requireName(SchemaName.parseWithoutRevision(name));
        if (find(parsed.schema()).isEmpty()) {
            throw notFound(name);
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

    /**
     * Returns what a topic stores for the schema settings it is asked to have. {@code current} is what the topic
     * stores now, or null. A request that names the schema binds the topic to the schema of that name. Without
     * that the topic stays with the schema it has, deleted or not. A revision the request names must be in the
     * schema, unless the topic names it already. A revision the request does not name stays as it is, also when
     * the topic gets another schema.
     */
    public StoredSchemaSettings bind(String topicName, StoredSchemaSettings current,
            TopicSchemaSettings.Values wanted, TopicSchemaSettings.Named named) {
        if (wanted.schema().isEmpty() || wanted.encoding().isEmpty()) {
            throw GcpException.invalidArgument("Schema settings for the topic " + topicName
                    + " must include both the name and the encoding.");
        }
        StoredSchemaSettings bound = new StoredSchemaSettings();
        bound.setEncoding(wanted.encoding());
        StoredSchema schema;
        if (named.schema()) {
            SchemaName name = requireName(SchemaName.parse(wanted.schema()));
            if (name.pinned()) {
                throw GcpException.invalidArgument(INVALID_ARGUMENT);
            }
            schema = find(name.schema()).orElseThrow(() -> notFound(wanted.schema()));
            bound.setSchema(name.schema());
            bound.setSchemaUid(schema.getUid());
        } else {
            schema = boundSchema(current).orElse(null);
            bound.setSchema(current.getSchema());
            bound.setSchemaUid(current.getSchemaUid());
        }
        StoredSchemaSettings kept = sameSchema(current, bound) ? current : null;
        if (!wanted.firstRevisionId().isEmpty()) {
            bound.setFirstRevisionId(wanted.firstRevisionId());
            bound.setFirstRevisionOrder(named.firstRevision()
                    ? order(schema, bound.getSchemaUid(), kept, wanted.firstRevisionId())
                    : current.getFirstRevisionOrder());
        }
        if (!wanted.lastRevisionId().isEmpty()) {
            bound.setLastRevisionId(wanted.lastRevisionId());
            bound.setLastRevisionOrder(named.lastRevision()
                    ? order(schema, bound.getSchemaUid(), kept, wanted.lastRevisionId())
                    : current.getLastRevisionOrder());
        }
        if (bound.getFirstRevisionOrder() != null && bound.getLastRevisionOrder() != null
                && bound.getLastRevisionOrder() < bound.getFirstRevisionOrder()) {
            // Pub/Sub prints the revisions as the request names them, and no space after the last one.
            throw invalidArgumentNamed("Last revision: " + (named.lastRevision() ? bound.getLastRevisionId() : "")
                    + "is older than first revision: " + (named.firstRevision() ? bound.getFirstRevisionId() : ""));
        }
        return bound;
    }

    /** Returns the settings of a topic as a response shows them. A deleted schema or revision shows a marker. */
    public TopicSchemaSettings.Values shown(StoredSchemaSettings settings) {
        StoredSchema schema = boundSchema(settings).orElse(null);
        return new TopicSchemaSettings.Values(schema == null ? DELETED_SCHEMA : settings.getSchema(),
                settings.getEncoding(), shownRevision(schema, settings.getFirstRevisionId()),
                shownRevision(schema, settings.getLastRevisionId()));
    }

    /**
     * Checks messages published to a topic with these settings, and returns for each one the newest revision in
     * the range of the topic that it fits. One message that fits no revision refuses them all.
     */
    public List<String> revisionsFor(StoredSchemaSettings settings, List<byte[]> messages) {
        StoredSchema schema = boundSchema(settings).orElseThrow(
                () -> GcpException.notFound("The schema associated with the topic has been deleted."));
        AvroMessages.Encoding encoding = AvroMessages.Encoding.valueOf(settings.getEncoding());
        List<StoredSchemaRevision> newestFirst = schema.getRevisions().reversed().stream()
                .filter(revision -> inRange(settings, revision))
                .toList();
        List<Schema> parsed = new ArrayList<>();
        List<String> revisionIds = new ArrayList<>();
        for (byte[] message : messages) {
            String fitting = null;
            for (int i = 0; i < newestFirst.size() && fitting == null; i++) {
                if (i == parsed.size()) {
                    parsed.add(AvroDefinition.parse(newestFirst.get(i).getDefinition()));
                }
                if (AvroMessages.fits(parsed.get(i), encoding, message)) {
                    fitting = newestFirst.get(i).getRevisionId();
                }
            }
            if (fitting == null) {
                throw AvroMessages.refused("Message failed schema validation");
            }
            revisionIds.add(fitting);
        }
        return revisionIds;
    }

    /**
     * Refuses the schema of a topic when a Cloud Storage subscription can use no revision of it in its Avro files. With
     * metadata the schema gets the metadata as more fields, so it must be a record without fields of these names.
     */
    public void requireUsableInFiles(StoredSchemaSettings settings, boolean withMetadata) {
        if (AvroMessages.Encoding.valueOf(settings.getEncoding()) == AvroMessages.Encoding.JSON) {
            throw GcpException.invalidArgument("Cloud Storage subscriptions with Avro output format and"
                    + " use_topic_schema enabled cannot have JSON topic message encoding. The message encoding must"
                    + " be BINARY.");
        }
        boolean usable = boundSchema(settings).stream()
                .flatMap(schema -> schema.getRevisions().stream())
                .filter(revision -> inRange(settings, revision))
                .anyMatch(revision -> !withMetadata
                        || hasRoomForMetadata(AvroDefinition.parse(revision.getDefinition())));
        if (!usable) {
            throw GcpException.invalidArgument(INVALID_ARGUMENT);
        }
    }

    /**
     * The Avro file format for a message of a topic with a schema, or empty when its schema is gone or the message fits
     * in no such file. A message that was published without a schema gets the format without one.
     */
    Optional<CloudStorageFileFormat> fileFormat(Map<String, String> attributes, boolean withMetadata) {
        String revisionId = attributes.get(REVISION_ATTRIBUTE);
        if (revisionId == null) {
            return Optional.of(withMetadata ? CloudStorageFileFormat.AVRO_WITH_METADATA : CloudStorageFileFormat.AVRO);
        }
        if (!AvroMessages.Encoding.BINARY.name().equals(attributes.get(ENCODING_ATTRIBUTE))) {
            return Optional.empty();
        }
        return Optional.ofNullable(attributes.get(NAME_ATTRIBUTE))
                .flatMap(this::find)
                .flatMap(schema -> revision(schema, revisionId))
                .map(StoredSchemaRevision::getDefinition)
                .filter(definition -> !withMetadata || hasRoomForMetadata(AvroDefinition.parse(definition)))
                .map(definition -> CloudStorageFileFormat.ofTopicSchema(definition, withMetadata));
    }

    private static boolean hasRoomForMetadata(Schema schema) {
        return schema.getType() == Schema.Type.RECORD
                && METADATA_FIELDS.stream().allMatch(name -> schema.getField(name) == null);
    }

    // The schema a topic is bound to. Empty once it is deleted, also when another schema has its name now.
    private Optional<StoredSchema> boundSchema(StoredSchemaSettings settings) {
        return find(settings.getSchema()).filter(schema -> Objects.equals(schema.getUid(), settings.getSchemaUid()));
    }

    private static boolean sameSchema(StoredSchemaSettings current, StoredSchemaSettings bound) {
        return current != null && current.getSchema().equals(bound.getSchema())
                && Objects.equals(current.getSchemaUid(), bound.getSchemaUid());
    }

    private static Long order(StoredSchema schema, String schemaUid, StoredSchemaSettings kept, String revisionId) {
        if (kept != null && revisionId.equals(kept.getFirstRevisionId())) {
            return kept.getFirstRevisionOrder();
        }
        if (kept != null && revisionId.equals(kept.getLastRevisionId())) {
            return kept.getLastRevisionOrder();
        }
        Optional<StoredSchemaRevision> found = schema == null ? Optional.empty() : revision(schema, revisionId);
        // Pub/Sub names the schema by a number of its own here, without a space before the revision.
        return found.orElseThrow(() -> notFound("schema_id: " + (schemaUid == null ? "0" : schemaUid)
                + "revision_id: " + revisionId)).getOrder();
    }

    private static String shownRevision(StoredSchema schema, String revisionId) {
        if (revisionId == null) {
            return "";
        }
        return schema != null && revision(schema, revisionId).isPresent() ? revisionId : DELETED_REVISION;
    }

    private static boolean inRange(StoredSchemaSettings settings, StoredSchemaRevision revision) {
        return (settings.getFirstRevisionOrder() == null || revision.getOrder() >= settings.getFirstRevisionOrder())
                && (settings.getLastRevisionOrder() == null || revision.getOrder() <= settings.getLastRevisionOrder());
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
        Instant now = clock.instant();
        StoredSchemaRevision revision = new StoredSchemaRevision(id, definition,
                now.truncatedTo(ChronoUnit.MILLIS).toString());
        revision.setOrder(nextOrder(now));
        return revision;
    }

    // Called with the lock held. The time keeps a new revision after every older one when a deleted revision had
    // the largest number before a restart. The stored numbers do the same when the clock stands still or goes back.
    private long nextOrder(Instant now) {
        if (lastOrder < 0) {
            lastOrder = store.scan(key -> true).stream()
                    .flatMap(schema -> numbered(schema).getRevisions().stream())
                    .mapToLong(StoredSchemaRevision::getOrder).max().orElse(0);
        }
        lastOrder = Math.max(lastOrder + 1, ChronoUnit.MICROS.between(Instant.EPOCH, now));
        return lastOrder;
    }

    private static StoredSchema with(StoredSchema schema, StoredSchemaRevision added) {
        List<StoredSchemaRevision> revisions = new ArrayList<>(schema.getRevisions());
        revisions.add(added);
        return copy(schema, revisions);
    }

    private static StoredSchema copy(StoredSchema schema, List<StoredSchemaRevision> revisions) {
        StoredSchema copy = new StoredSchema(schema.getName(), schema.getType());
        copy.setUid(schema.getUid());
        copy.setRevisions(revisions);
        return copy;
    }

    // Release 0.17.0 refused goog only in lower case. A schema saved under another spelling stays usable.
    private SchemaName requireName(SchemaName name) {
        if (!PubSubResourceName.SCHEMA.matches(name.schema()) && find(name.schema()).isEmpty()) {
            throw SchemaName.invalid(name.given());
        }
        return name;
    }

    private Optional<StoredSchema> find(String name) {
        return store.get(name).map(PubSubSchemaService::numbered);
    }

    // A record stored before revisions were numbered gets small numbers in the order of its revisions, so they
    // sort before every revision made since. Every change starts from this copy, so the numbers are stored with
    // the next one.
    private static StoredSchema numbered(StoredSchema schema) {
        if (schema.getRevisions().stream().allMatch(revision -> revision.getOrder() != null)) {
            return schema;
        }
        List<StoredSchemaRevision> revisions = new ArrayList<>();
        for (StoredSchemaRevision revision : schema.getRevisions()) {
            StoredSchemaRevision numbered = new StoredSchemaRevision(revision.getRevisionId(),
                    revision.getDefinition(), revision.getCreateTime());
            numbered.setOrder(revisions.size() + 1L);
            revisions.add(numbered);
        }
        return copy(schema, revisions);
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

    // A number, like the schema id that Pub/Sub prints when a topic names a revision the schema does not have.
    private static String randomUid() {
        return String.valueOf(ThreadLocalRandom.current().nextInt(100_000_000, 1_000_000_000));
    }

    private static GcpException notFound(String name) {
        return GcpException.notFound("Resource not found (resource=" + name + ").");
    }

    private static GcpException invalidArgumentNamed(String argument) {
        return GcpException.invalidArgument(
                "You have passed an invalid argument to the service (argument=" + argument + ").");
    }
}
