package io.floci.gcp.services.kafka;

import io.floci.core.docker.ContainerTeardown;
import io.floci.core.json.CoreJackson;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.JsonNodes;
import io.floci.gcp.core.common.LocationCatalog;
import io.floci.gcp.core.common.docker.ContainerStorageHelper;
import io.floci.gcp.services.kafka.SchemaRegistryDataPlane.Scope;
import io.floci.gcp.services.kafka.model.StoredSchemaRegistry;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.StreamSupport;

/**
 * {@code google.cloud.managedkafka.schemaregistry.v1.ManagedSchemaRegistry}: registry resources
 * are floci's own; everything inside a registry is delegated to a {@link SchemaRegistryDataPlane}
 * in the Confluent API that the Google API mirrors, and mapped back to the Google shapes here.
 *
 * <p>Invariant: no data plane runs for a registry that is not stored. Create and delete hold the
 * registry's write lock; every data call holds its read lock and checks the registry exists
 * first, so a call racing a delete either finishes before the delete starts or sees NOT_FOUND,
 * and never restarts the deleted registry's container.
 */
@ApplicationScoped
public class SchemaRegistryService implements ContainerTeardown {

    /** Letters, digits and underscores, not starting with a digit, up to 63 characters (the proto). */
    private static final Pattern REGISTRY_ID = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,62}");
    private static final List<String> COMPATIBILITY_BY_NUMBER = List.of("NONE", "BACKWARD", "BACKWARD_TRANSITIVE",
            "FORWARD", "FORWARD_TRANSITIVE", "FULL", "FULL_TRANSITIVE");
    private static final List<String> MODE_BY_NUMBER = List.of("NONE", "READONLY", "READWRITE", "IMPORT");
    private static final List<String> SCHEMA_TYPE_BY_NUMBER = List.of("SCHEMA_TYPE_UNSPECIFIED", "AVRO", "JSON",
            "PROTOBUF");
    private static final String DEFAULT_CONTEXT = ".";
    private static final ObjectMapper MAPPER = CoreJackson.jsonMapper();

    /**
     * What a data call addresses: a registry, and optionally a context ({@code null} when the
     * request has no {@code contexts/{context}} segment).
     */
    public record Target(String project, String location, String registry, String context) {
        String registryName() {
            return parent(project, location) + "/schemaRegistries/" + registry;
        }
    }

    private final StorageBackend<String, StoredSchemaRegistry> registryStore;
    private final SchemaRegistryDataPlane dataPlane;
    private final EmulatorConfig config;
    private final LocationCatalog locations;
    private final Map<String, ReadWriteLock> locks = new ConcurrentHashMap<>();

    @Inject
    public SchemaRegistryService(StorageFactory storageFactory, EmulatorConfig config, LocationCatalog locations,
            RedpandaSchemaRegistryDataPlane redpanda, InMemorySchemaRegistryDataPlane inMemory) {
        this(storageFactory.createGlobal("kafka", "kafka-schema-registries.json",
                        new TypeReference<Map<String, StoredSchemaRegistry>>() {}),
                config, locations, config.services().kafka().mock() ? inMemory : redpanda);
    }

    SchemaRegistryService(StorageBackend<String, StoredSchemaRegistry> registryStore, EmulatorConfig config,
            LocationCatalog locations, SchemaRegistryDataPlane dataPlane) {
        this.registryStore = registryStore;
        this.config = config;
        this.locations = locations;
        this.dataPlane = dataPlane;
    }

    /**
     * Runs in the shutdown phase, while Docker calls still work, and again from {@code @PreDestroy} as a
     * no-op fallback.
     */
    @Override
    public void stopManagedContainers() {
        for (StoredSchemaRegistry registry : registryStore.scan(k -> true)) {
            dataPlane.stop(registry);
        }
    }

    @PreDestroy
    void shutdown() {
        stopManagedContainers();
    }

    // ── Registries ────────────────────────────────────────────────────────────

    public Map<String, Object> createRegistry(String project, String location, String registryId) {
        locations.requireLocation(location, LocationCatalog.Kind.REGION);
        if (registryId == null || registryId.isBlank()) {
            throw GcpException.invalidArgument("schema_registry_id is required");
        }
        if (!REGISTRY_ID.matcher(registryId).matches()) {
            throw GcpException.invalidArgument("schema_registry_id must not start with a digit and must contain only "
                    + "letters, digits and underscores, up to 63 characters: " + registryId);
        }
        String name = parent(project, location) + "/schemaRegistries/" + registryId;
        ReadWriteLock lock = lock(name);
        lock.writeLock().lock();
        try {
            if (registryStore.get(name).isPresent()) {
                throw GcpException.alreadyExists("SchemaRegistry already exists: " + name);
            }
            StoredSchemaRegistry registry = new StoredSchemaRegistry(name);
            registry.setVolumeId(String.format("%06x", new SecureRandom().nextInt(0xFFFFFF)));
            registry.setVolumeName(ContainerStorageHelper.resourceName(config,
                    RedpandaSchemaRegistryDataPlane.SERVICE, registry.getVolumeId(), registryId));
            registryStore.put(name, registry);
            try {
                dataPlane.ensureRunning(registry);
            } catch (RuntimeException e) {
                registryStore.delete(name);
                dataPlane.delete(registry);
                throw e;
            }
            return registryJson(registry, List.of(DEFAULT_CONTEXT));
        } finally {
            lock.writeLock().unlock();
        }
    }

    public Map<String, Object> getRegistry(String project, String location, String registryId) {
        return call(new Target(project, location, registryId, null), scope -> registryJson(scope.registry()));
    }

    public List<Map<String, Object>> listRegistries(String project, String location) {
        String prefix = parent(project, location) + "/schemaRegistries/";
        List<Map<String, Object>> result = new ArrayList<>();
        registryStore.scan(k -> k.startsWith(prefix)).stream()
                .sorted((a, b) -> a.getName().compareTo(b.getName()))
                .forEach(registry -> {
                    try {
                        result.add(getRegistry(project, location, registry.registryId()));
                    } catch (GcpException e) {
                        if (e.getHttpStatus() != 404) {
                            throw e;
                        }
                        // Deleted while listing: not part of the answer.
                    }
                });
        return result;
    }

    public void deleteRegistry(String project, String location, String registryId) {
        String name = parent(project, location) + "/schemaRegistries/" + registryId;
        ReadWriteLock lock = lock(name);
        lock.writeLock().lock();
        try {
            StoredSchemaRegistry registry = registryStore.get(name)
                    .orElseThrow(() -> GcpException.notFound("SchemaRegistry not found: " + name));
            registryStore.delete(name);
            dataPlane.delete(registry);
        } finally {
            lock.writeLock().unlock();
        }
    }

    // ── Contexts ──────────────────────────────────────────────────────────────

    public JsonNode listContexts(Target target) {
        return call(target, scope -> dataPlane.listContexts(scope.registry()));
    }

    /**
     * A context and the resource names of its subjects. A context exists once a subject has been
     * registered in it; the default context always exists.
     */
    public Map<String, Object> getContext(Target target) {
        return call(target, scope -> {
            String context = confluentContext(target.context());
            boolean exists = false;
            for (JsonNode name : dataPlane.listContexts(scope.registry())) {
                exists |= JsonNodes.text(name).equals(context);
            }
            if (!exists) {
                throw GcpException.notFound("Context not found: " + target.registryName() + "/contexts/"
                        + target.context());
            }
            List<String> subjects = new ArrayList<>();
            String contextPrefix = ":" + context + ":";
            boolean defaultContext = DEFAULT_CONTEXT.equals(context);
            for (JsonNode subject : dataPlane.listSubjects(scope, null, false)) {
                String qualified = JsonNodes.text(subject);
                // Default context subjects are listed unqualified; every other context's are qualified.
                String name = null;
                if (defaultContext && !qualified.startsWith(":")) {
                    name = qualified;
                } else if (qualified.startsWith(contextPrefix)) {
                    name = qualified.substring(contextPrefix.length());
                }
                if (name != null) {
                    subjects.add(target.registryName() + "/contexts/" + target.context() + "/subjects/" + name);
                }
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("name", target.registryName() + "/contexts/" + target.context());
            if (!subjects.isEmpty()) {
                result.put("subjects", subjects);
            }
            return result;
        });
    }

    // ── Subjects and versions ─────────────────────────────────────────────────

    public JsonNode listSubjects(Target target, String subjectPrefix, boolean deleted) {
        return call(target, scope -> dataPlane.listSubjects(scope, subjectPrefix, deleted));
    }

    public JsonNode deleteSubject(Target target, String subject, boolean permanent) {
        return call(target, scope -> dataPlane.deleteSubject(scope, subject, permanent));
    }

    public JsonNode lookupVersion(Target target, String subject, JsonNode body, Boolean normalizeParam,
            Boolean deletedParam) {
        ObjectNode schema = schemaPayload(body);
        boolean normalize = flag(normalizeParam, body, "normalize");
        boolean deleted = flag(deletedParam, body, "deleted");
        return schemaVersion(call(target, scope -> dataPlane.lookupVersion(scope, subject, schema, normalize,
                deleted)));
    }

    public JsonNode getVersion(Target target, String subject, String version, boolean deleted) {
        return schemaVersion(call(target, scope -> dataPlane.getVersion(scope, subject, version, deleted)));
    }

    public String getRawSchemaVersion(Target target, String subject, String version, boolean deleted) {
        return call(target, scope -> dataPlane.getRawSchemaVersion(scope, subject, version, deleted));
    }

    public JsonNode listVersions(Target target, String subject, boolean deleted) {
        return call(target, scope -> dataPlane.listVersions(scope, subject, deleted));
    }

    public JsonNode createVersion(Target target, String subject, JsonNode body, Boolean normalizeParam) {
        ObjectNode schema = schemaPayload(body);
        if (body.hasNonNull("version")) {
            schema.put("version", JsonNodes.asInt(body.get("version")));
        }
        if (body.hasNonNull("id")) {
            schema.put("id", JsonNodes.asInt(body.get("id")));
        }
        boolean normalize = flag(normalizeParam, body, "normalize");
        JsonNode created = call(target, scope -> dataPlane.createVersion(scope, subject, schema, normalize));
        return MAPPER.createObjectNode().put("id", JsonNodes.asInt(created.path("id")));
    }

    public JsonNode deleteVersion(Target target, String subject, String version, boolean permanent) {
        return call(target, scope -> dataPlane.deleteVersion(scope, subject, version, permanent));
    }

    public JsonNode listReferencedSchemas(Target target, String subject, String version) {
        return call(target, scope -> dataPlane.listReferencedSchemas(scope, subject, version));
    }

    // ── Schemas by id ─────────────────────────────────────────────────────────

    public JsonNode getSchema(Target target, String id, String subject) {
        int schemaId = schemaId(id);
        JsonNode schema = call(target, scope -> dataPlane.getSchema(scope, schemaId, subject));
        ObjectNode result = MAPPER.createObjectNode();
        copy(schema, result, "schemaType", "schema", "references");
        return result;
    }

    public String getRawSchema(Target target, String id, String subject) {
        int schemaId = schemaId(id);
        return call(target, scope -> dataPlane.getRawSchema(scope, schemaId, subject));
    }

    public JsonNode listSchemaVersions(Target target, String id, String subject, boolean deleted) {
        int schemaId = schemaId(id);
        return call(target, scope -> dataPlane.listSchemaVersions(scope, schemaId, subject, deleted));
    }

    public JsonNode listSubjectsBySchemaId(Target target, String id, String subject, boolean deleted) {
        int schemaId = schemaId(id);
        return call(target, scope -> dataPlane.listSubjectsBySchemaId(scope, schemaId, subject, deleted));
    }

    public JsonNode listSchemaTypes(Target target) {
        return call(target, dataPlane::listSchemaTypes);
    }

    /**
     * Checks {@code body}'s schema against one version of the subject, or, with {@code version}
     * {@code null}, against the versions the subject's compatibility level covers: every version
     * for the transitive levels, the latest otherwise.
     */
    public JsonNode checkCompatibility(Target target, String subject, String version, JsonNode body,
            Boolean verboseParam) {
        ObjectNode schema = schemaPayload(body);
        boolean verbose = flag(verboseParam, body, "verbose");
        return call(target, scope -> {
            if (version != null) {
                return compatibilityResult(dataPlane.checkCompatibility(scope, subject, version, schema, verbose));
            }
            try {
                String level = JsonNodes.text(dataPlane.getConfig(scope, subject, true).path("compatibilityLevel"));
                List<String> versions = level.endsWith("_TRANSITIVE")
                        ? toStrings(dataPlane.listVersions(scope, subject, false))
                        : List.of("latest");
                ObjectNode result = MAPPER.createObjectNode().put("is_compatible", true);
                ArrayNode messages = MAPPER.createArrayNode();
                for (String v : versions) {
                    JsonNode one = dataPlane.checkCompatibility(scope, subject, v, schema, verbose);
                    if (!JsonNodes.asBoolean(one.path("is_compatible"))) {
                        result.put("is_compatible", false);
                    }
                    one.path("messages").forEach(messages::add);
                }
                if (!messages.isEmpty()) {
                    result.set("messages", messages);
                }
                return result;
            } catch (SchemaRegistryException e) {
                if (e.errorCode() == 40401) {
                    // Nothing registered under the subject yet: nothing to be incompatible with.
                    return MAPPER.createObjectNode().put("is_compatible", true);
                }
                throw e;
            }
        });
    }

    // ── Config and mode ───────────────────────────────────────────────────────

    public JsonNode getConfig(Target target, String subject, boolean defaultToGlobal) {
        return schemaConfig(call(target, scope -> dataPlane.getConfig(scope, subject, defaultToGlobal)));
    }

    /**
     * An unset compatibility removes a subject's compatibility (the proto); for the registry it is
     * required.
     */
    public JsonNode updateConfig(Target target, String subject, JsonNode body) {
        if (JsonNodes.asBoolean(body.path("normalize"), false)) {
            throw GcpException.invalidArgument("floci-gcp does not support normalize in a schema config; "
                    + "pass normalize on CreateVersion or LookupVersion instead");
        }
        String compatibility = enumName(body.get("compatibility"), COMPATIBILITY_BY_NUMBER);
        if (compatibility == null) {
            if (subject == null) {
                throw GcpException.invalidArgument("compatibility is required for a schema registry config");
            }
            return call(target, scope -> {
                try {
                    dataPlane.deleteConfig(scope, subject);
                } catch (SchemaRegistryException e) {
                    if (e.errorCode() != 40408) {
                        throw e;
                    }
                }
                return MAPPER.createObjectNode();
            });
        }
        return schemaConfig(call(target, scope -> dataPlane.updateConfig(scope, subject, compatibility)));
    }

    public JsonNode deleteConfig(Target target, String subject) {
        return schemaConfig(call(target, scope -> dataPlane.deleteConfig(scope, subject)));
    }

    public JsonNode getMode(Target target, String subject) {
        return schemaMode(call(target, scope -> dataPlane.getMode(scope, subject)));
    }

    public JsonNode updateMode(Target target, String subject, JsonNode body) {
        String mode = enumName(body.get("mode"), MODE_BY_NUMBER);
        if (mode == null) {
            throw GcpException.invalidArgument("mode is required");
        }
        return schemaMode(call(target, scope -> dataPlane.updateMode(scope, subject, mode)));
    }

    public JsonNode deleteMode(Target target, String subject) {
        return schemaMode(call(target, scope -> dataPlane.deleteMode(scope, subject)));
    }

    // ── Internals ─────────────────────────────────────────────────────────────

    private <T> T call(Target target, Function<Scope, T> action) {
        String name = target.registryName();
        ReadWriteLock lock = lock(name);
        lock.readLock().lock();
        try {
            StoredSchemaRegistry registry = registryStore.get(name)
                    .orElseThrow(() -> GcpException.notFound("SchemaRegistry not found: " + name));
            return translate(() -> action.apply(new Scope(registry, target.context())));
        } finally {
            lock.readLock().unlock();
        }
    }

    /** Confluent errors as Google errors, keeping the Confluent message. */
    private static <T> T translate(Supplier<T> action) {
        try {
            return action.get();
        } catch (SchemaRegistryException e) {
            throw switch (e.httpStatus()) {
                case 404 -> GcpException.notFound(e.getMessage());
                case 409 -> GcpException.failedPrecondition(e.getMessage());
                case 400, 422 -> GcpException.invalidArgument(e.getMessage());
                default -> GcpException.internal(e.getMessage());
            };
        }
    }

    private ReadWriteLock lock(String name) {
        return locks.computeIfAbsent(name, k -> new ReentrantReadWriteLock());
    }

    private static String parent(String project, String location) {
        return "projects/" + project + "/locations/" + location;
    }

    /** The registry and its contexts' resource names; call with the registry's lock held. */
    private Map<String, Object> registryJson(StoredSchemaRegistry registry) {
        return registryJson(registry, toStrings(translate(() -> dataPlane.listContexts(registry))));
    }

    /**
     * A registry with the given context ids. A new registry has only the default context, so create
     * answers without another backend call that could fail after its rollback boundary.
     */
    private static Map<String, Object> registryJson(StoredSchemaRegistry registry, List<String> contextIds) {
        List<String> contexts = new ArrayList<>();
        for (String context : contextIds) {
            contexts.add(registry.getName() + "/contexts/" + context);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("name", registry.getName());
        result.put("contexts", contexts);
        return result;
    }

    /** A context id as Confluent spells it: with a leading dot, {@code "."} for the default. */
    private static String confluentContext(String context) {
        if (context == null || context.isEmpty() || DEFAULT_CONTEXT.equals(context)) {
            return DEFAULT_CONTEXT;
        }
        return context.startsWith(".") ? context : "." + context;
    }

    private static int schemaId(String id) {
        try {
            return Integer.parseInt(id);
        } catch (NumberFormatException e) {
            throw GcpException.invalidArgument("Schema id must be an integer: " + id);
        }
    }

    /** The Confluent request body for a schema: {@code schema}, {@code schemaType}, {@code references}. */
    private static ObjectNode schemaPayload(JsonNode body) {
        JsonNode schema = body.get("schema");
        if (schema == null || !schema.isString() || JsonNodes.text(schema).isEmpty()) {
            throw GcpException.invalidArgument("schema is required");
        }
        ObjectNode payload = MAPPER.createObjectNode().put("schema", JsonNodes.text(schema));
        String schemaType = enumName(body.get("schemaType"), SCHEMA_TYPE_BY_NUMBER);
        if (schemaType != null && !"SCHEMA_TYPE_UNSPECIFIED".equals(schemaType)) {
            payload.put("schemaType", schemaType);
        }
        JsonNode references = body.get("references");
        if (references != null && references.isArray() && !references.isEmpty()) {
            payload.set("references", references);
        }
        return payload;
    }

    private static ObjectNode schemaVersion(JsonNode version) {
        ObjectNode result = MAPPER.createObjectNode();
        copy(version, result, "subject", "version", "id", "schemaType", "schema", "references");
        return result;
    }

    private static ObjectNode compatibilityResult(JsonNode check) {
        ObjectNode result = MAPPER.createObjectNode();
        copy(check, result, "is_compatible", "messages");
        return result;
    }

    private static ObjectNode schemaConfig(JsonNode config) {
        ObjectNode result = MAPPER.createObjectNode();
        JsonNode level = config.hasNonNull("compatibilityLevel") ? config.get("compatibilityLevel")
                : config.get("compatibility");
        if (level != null && !level.isNull()) {
            result.set("compatibility", level);
        }
        copy(config, result, "normalize", "alias");
        return result;
    }

    private static ObjectNode schemaMode(JsonNode mode) {
        ObjectNode result = MAPPER.createObjectNode();
        copy(mode, result, "mode");
        return result;
    }

    private static void copy(JsonNode from, ObjectNode to, String... fields) {
        for (String field : fields) {
            JsonNode value = from.get(field);
            if (value != null && !value.isNull()) {
                to.set(field, value);
            }
        }
    }

    /**
     * A boolean request flag: the query parameter a Confluent client sends, else the field of the
     * Google request body.
     */
    private static boolean flag(Boolean queryParam, JsonNode body, String field) {
        return queryParam != null ? queryParam : JsonNodes.asBoolean(body.path(field), false);
    }

    /** A proto3 JSON enum value, which may be written as its name or its number. */
    private static String enumName(JsonNode value, List<String> byNumber) {
        if (value == null || value.isNull()) {
            return null;
        }
        if (value.isInt()) {
            int n = JsonNodes.asInt(value);
            if (n < 0 || n >= byNumber.size()) {
                throw GcpException.invalidArgument("Unknown enum value " + n);
            }
            return byNumber.get(n);
        }
        return JsonNodes.text(value);
    }

    private static List<String> toStrings(JsonNode array) {
        return StreamSupport.stream(array.spliterator(), false).map(JsonNodes::text).toList();
    }
}
