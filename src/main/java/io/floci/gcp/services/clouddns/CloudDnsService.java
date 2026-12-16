package io.floci.gcp.services.clouddns;

import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageBatch;
import io.floci.core.storage.StorageFactory;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.PageToken;
import io.floci.gcp.core.common.ServiceDescriptor;
import io.floci.gcp.core.common.ServiceProtocol;
import io.floci.gcp.core.common.ServiceRegistry;
import io.floci.gcp.services.clouddns.model.ManagedZoneRecord;
import io.floci.gcp.services.clouddns.model.RecordSet;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Cloud DNS API v1 ({@code dns.googleapis.com}): managed zones, their record sets and the changes
 * that edit them. Zones are stored, not served: floci-gcp answers no DNS queries for them.
 *
 * <p>Invariant: a record set, a change and an operation exist only under an existing zone, and every zone
 * keeps its apex SOA and NS sets. Every mutation (zone create, patch and delete, change create,
 * record set create, patch and delete) runs under the one write lock, which makes a change atomic
 * and keeps a zone delete from racing a change into an orphaned record set. Reads take the read
 * lock, so a list never sees half a change.
 */
@ApplicationScoped
public class CloudDnsService {

    private static final Logger LOG = Logger.getLogger(CloudDnsService.class);

    private static final int DEFAULT_PAGE_SIZE = 1000;

    private static final int DEFAULT_ZONE_TTL = 21600;

    private static final String SOA_TAIL = " cloud-dns-hostmaster.google.com. 1 21600 3600 259200 300";

    private static final List<String> PUBLIC_NAME_SERVERS = List.of(
            "ns-cloud-a1.googledomains.com.", "ns-cloud-a2.googledomains.com.",
            "ns-cloud-a3.googledomains.com.", "ns-cloud-a4.googledomains.com.");

    private static final List<String> PRIVATE_NAME_SERVERS = List.of("ns-gcp-private.googledomains.com.");

    /** How an error names the one record set of a {@code rrsets.create} or {@code rrsets.patch} body. */
    private static final String RRSET_FIELD = "entity.rrset";

    private static final Pattern ZONE_NAME = Pattern.compile("[a-z]([-a-z0-9]{0,61}[a-z0-9])?");

    private static final Pattern NUMERIC_ID = Pattern.compile("[0-9]+");

    private static final int MAX_DESCRIPTION_LENGTH = 1024;

    /** The fields a client sets on a zone besides its name, DNS name and visibility. */
    private static final List<String> MUTABLE_ZONE_FIELDS = List.of(
            "description", "labels", "dnssecConfig", "cloudLoggingConfig", "privateVisibilityConfig",
            "forwardingConfig", "peeringConfig", "reverseLookupConfig", "serviceDirectoryConfig");

    private static final DateTimeFormatter TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private static final Comparator<RecordSet> RECORD_SET_ORDER = Comparator
            .comparing((RecordSet set) -> reversedLabels(set.canonicalName()))
            .thenComparing(RecordSet::type);

    private final StorageBackend<String, ManagedZoneRecord> zones;
    private final StorageBackend<String, RecordSet> recordSets;
    private final StorageBackend<String, Map<String, Object>> changes;
    private final StorageBackend<String, Map<String, Object>> operations;
    private final ServiceRegistry serviceRegistry;
    private final EmulatorConfig config;
    private final ReadWriteLock lock = new ReentrantReadWriteLock();

    @Inject
    public CloudDnsService(StorageFactory storageFactory, ServiceRegistry serviceRegistry, EmulatorConfig config) {
        this(storageFactory.createGlobal("clouddns", "clouddns-zones.json",
                        new TypeReference<Map<String, ManagedZoneRecord>>() {}),
                storageFactory.createGlobal("clouddns", "clouddns-rrsets.json",
                        new TypeReference<Map<String, RecordSet>>() {}),
                storageFactory.createGlobal("clouddns", "clouddns-changes.json",
                        new TypeReference<Map<String, Map<String, Object>>>() {}),
                storageFactory.createGlobal("clouddns", "clouddns-operations.json",
                        new TypeReference<Map<String, Map<String, Object>>>() {}),
                serviceRegistry, config);
    }

    CloudDnsService(StorageBackend<String, ManagedZoneRecord> zones, StorageBackend<String, RecordSet> recordSets,
                    StorageBackend<String, Map<String, Object>> changes,
                    StorageBackend<String, Map<String, Object>> operations, ServiceRegistry serviceRegistry,
                    EmulatorConfig config) {
        this.zones = zones;
        this.recordSets = recordSets;
        this.changes = changes;
        this.operations = operations;
        this.serviceRegistry = serviceRegistry;
        this.config = config;
    }

    void onStart(@Observes StartupEvent ev) {
        serviceRegistry.register(ServiceDescriptor.builder("clouddns")
                .enabled(config.services().clouddns().enabled())
                .storageKey("clouddns")
                .protocol(ServiceProtocol.REST)
                .resourceClasses(CloudDnsManagedZonesController.class, CloudDnsChangesController.class,
                        CloudDnsRecordSetsController.class, CloudDnsManagedZoneOperationsController.class)
                .api("dns.googleapis.com", "Cloud DNS API")
                .build());
    }

    public Map<String, Object> createZone(String project, Map<String, Object> body) {
        Map<String, Object> request = body != null ? body : Map.of();
        String name = requireString(request, "name", "entity.managedZone.name");
        if (!ZONE_NAME.matcher(name).matches()) {
            throw CloudDnsErrors.invalid("entity.managedZone.name", name);
        }
        String dnsName = requireString(request, "dnsName", "entity.managedZone.dnsName");
        if (!RecordSetRules.isDnsName(dnsName)) {
            throw CloudDnsErrors.invalid("entity.managedZone.dnsName", dnsName);
        }
        if (!(request.get("description") instanceof String description)) {
            throw CloudDnsErrors.required("entity.managedZone.description");
        }
        if (description.length() > MAX_DESCRIPTION_LENGTH) {
            throw CloudDnsErrors.invalid("entity.managedZone.description", description);
        }
        Object requestedVisibility = hasValue(request.get("visibility")) ? request.get("visibility") : "public";
        if (!(requestedVisibility instanceof String visibility)
                || !visibility.equals("public") && !visibility.equals("private")) {
            throw CloudDnsErrors.invalid("entity.managedZone.visibility", requestedVisibility);
        }
        List<String> nameServers = visibility.equals("public") ? PUBLIC_NAME_SERVERS : PRIVATE_NAME_SERVERS;

        Map<String, Object> zone = new LinkedHashMap<>();
        zone.put("kind", "dns#managedZone");
        zone.put("name", name);
        zone.put("dnsName", dnsName);
        zone.put("description", description);
        zone.put("id", Long.toString(ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE)));
        zone.put("nameServers", nameServers);
        zone.put("creationTime", now());
        zone.put("visibility", visibility);
        Map<String, Object> logging = new LinkedHashMap<>();
        logging.put("kind", "dns#managedZoneCloudLoggingConfig");
        zone.put("cloudLoggingConfig", logging);
        for (String field : MUTABLE_ZONE_FIELDS) {
            if (!field.equals("description") && isSent(field, request.get(field))) {
                zone.put(field, request.get(field));
            }
        }
        if (request.get("nameServerSet") instanceof String set && !set.isEmpty()) {
            zone.put("nameServerSet", set);
        }

        String zoneKey = zoneKey(project, name);
        return write(() -> {
            if (zones.get(zoneKey).isPresent()) {
                throw CloudDnsErrors.alreadyExists("entity.managedZone", name);
            }
            List<RecordSet> defaults = List.of(
                    new RecordSet(dnsName, "NS", DEFAULT_ZONE_TTL, nameServers, null),
                    new RecordSet(dnsName, "SOA", DEFAULT_ZONE_TTL, List.of(nameServers.getFirst() + SOA_TAIL),
                            null));
            for (RecordSet set : defaults) {
                recordSets.put(recordSetKey(zoneKey, set.type(), set.canonicalName()), set);
            }
            changes.put(changeKey(zoneKey, "0"), change("0", defaults, List.of()));
            zones.put(zoneKey, new ManagedZoneRecord(zone, 1));
            LOG.infof("create managed zone %s", zoneKey);
            return zone;
        });
    }

    public Map<String, Object> getZone(String project, String zoneRef) {
        return read(() -> requireZone(project, zoneRef).getZone());
    }

    public Map<String, Object> listZones(String project, Integer maxResults, String pageToken, String dnsName) {
        if (dnsName != null && !dnsName.isEmpty() && !RecordSetRules.isDnsName(dnsName)) {
            throw CloudDnsErrors.invalid("parameters.dnsName", dnsName);
        }
        String prefix = zoneKey(project, "");
        List<Map<String, Object>> matching = read(() -> {
            List<Map<String, Object>> found = new ArrayList<>();
            for (ManagedZoneRecord stored : zones.scan(key -> key.startsWith(prefix))) {
                if (dnsName == null || dnsName.isEmpty()
                        || dnsName.equalsIgnoreCase((String) stored.getZone().get("dnsName"))) {
                    found.add(stored.getZone());
                }
            }
            return found;
        });
        matching.sort(Comparator.comparing(zone -> (String) zone.get("name")));
        return page("dns#managedZonesListResponse", "managedZones", matching, maxResults, pageToken);
    }

    public void deleteZone(String project, String zoneRef) {
        write(() -> {
            ManagedZoneRecord stored = requireZone(project, zoneRef);
            String name = (String) stored.getZone().get("name");
            String apex = ((String) stored.getZone().get("dnsName")).toLowerCase(Locale.ROOT);
            String zoneKey = zoneKey(project, name);
            String recordPrefix = zoneKey + "/rrsets/";
            Set<String> defaults = Set.of(recordSetKey(zoneKey, "NS", apex), recordSetKey(zoneKey, "SOA", apex));
            Set<String> recordKeys = prefixedKeys(recordSets, recordPrefix);
            if (!defaults.containsAll(recordKeys)) {
                throw CloudDnsErrors.zoneNotEmpty(name);
            }
            recordKeys.forEach(recordSets::delete);
            prefixedKeys(changes, zoneKey + "/changes/").forEach(changes::delete);
            prefixedKeys(operations, zoneKey + "/operations/").forEach(operations::delete);
            zones.delete(zoneKey);
            LOG.infof("delete managed zone %s", zoneKey);
            return null;
        });
    }

    /** {@code patch} keeps the fields the request leaves out; {@code update} clears them. */
    public Map<String, Object> updateZone(String project, String zoneRef, Map<String, Object> body,
                                          boolean replace) {
        Map<String, Object> request = body != null ? body : Map.of();
        return write(() -> {
            ManagedZoneRecord stored = requireZone(project, zoneRef);
            Map<String, Object> before = stored.getZone();
            Map<String, Object> after = new LinkedHashMap<>(before);
            for (String field : MUTABLE_ZONE_FIELDS) {
                Object value = request.get(field);
                if (isSent(field, value)) {
                    after.put(field, value);
                } else if (request.containsKey(field) || replace) {
                    after.remove(field);
                }
            }
            if (!(after.get("description") instanceof String description)) {
                throw CloudDnsErrors.required("entity.managedZone.description");
            } else if (description.length() > MAX_DESCRIPTION_LENGTH) {
                throw CloudDnsErrors.invalid("entity.managedZone.description", description);
            }
            if (!after.containsKey("cloudLoggingConfig")) {
                after.put("cloudLoggingConfig", before.get("cloudLoggingConfig"));
            }
            String zoneKey = zoneKey(project, (String) before.get("name"));
            zones.put(zoneKey, new ManagedZoneRecord(after, stored.getNextChangeId()));

            Map<String, Object> context = new LinkedHashMap<>();
            context.put("kind", "dns#operationManagedZoneContext");
            context.put("oldValue", before);
            context.put("newValue", after);
            Map<String, Object> operation = new LinkedHashMap<>();
            operation.put("kind", "dns#operation");
            operation.put("id", UUID.randomUUID().toString());
            operation.put("startTime", now());
            operation.put("status", "done");
            operation.put("type", "update");
            operation.put("zoneContext", context);
            operations.put(zoneKey + "/operations/" + operation.get("id"), operation);
            LOG.infof("update managed zone %s", zoneKey);
            return operation;
        });
    }

    public Map<String, Object> getOperation(String project, String zoneRef, String operationId) {
        return read(() -> {
            String zoneKey = requireZoneKey(project, zoneRef);
            return operations.get(zoneKey + "/operations/" + operationId)
                    .orElseThrow(() -> CloudDnsErrors.notFound("parameters.operation", operationId));
        });
    }

    public Map<String, Object> listOperations(String project, String zoneRef, Integer maxResults,
                                              String pageToken, String sortBy) {
        boolean byId = "id".equalsIgnoreCase(sortBy);
        if (sortBy != null && !sortBy.isEmpty() && !byId && !sortBy.equalsIgnoreCase("startTime")) {
            throw CloudDnsErrors.invalid("parameters.sortBy", sortBy);
        }
        List<Map<String, Object>> found = read(() -> {
            String zoneKey = requireZoneKey(project, zoneRef);
            String prefix = zoneKey + "/operations/";
            return operations.scan(key -> key.startsWith(prefix));
        });
        Comparator<Map<String, Object>> byIdOrder = Comparator.comparing(operation -> (String) operation.get("id"));
        Comparator<Map<String, Object>> byStart =
                Comparator.comparing(operation -> (String) operation.get("startTime"));
        found.sort(byId ? byIdOrder : byStart.thenComparing(byIdOrder));
        return page("dns#managedZoneOperationsListResponse", "operations", found, maxResults, pageToken);
    }

    public Map<String, Object> createChange(String project, String zoneRef, Map<String, Object> body) {
        Map<String, Object> request = body != null ? body : Map.of();
        List<?> rawDeletions = asList(request.get("deletions"), "entity.change.deletions");
        List<?> rawAdditions = asList(request.get("additions"), "entity.change.additions");
        if (rawDeletions.isEmpty() && rawAdditions.isEmpty()) {
            throw CloudDnsErrors.required("entity.change");
        }
        return write(() -> {
            ManagedZoneRecord stored = requireZone(project, zoneRef);
            Map<String, Object> zone = stored.getZone();
            String zoneKey = zoneKey(project, (String) zone.get("name"));
            List<RecordSet> deletions = new ArrayList<>();
            for (Object rawDeletion : rawDeletions) {
                deletions.add(parseRecordSet(rawDeletion, "entity.change.deletions", zone, false));
            }
            List<RecordSet> additions = new ArrayList<>();
            for (Object rawAddition : rawAdditions) {
                additions.add(parseRecordSet(rawAddition, "entity.change.additions", zone, true));
            }
            applyChange(zoneKey, zone, deletions, set -> listField("entity.change.deletions", set),
                    additions, set -> listField("entity.change.additions", set));

            String id = Long.toString(stored.getNextChangeId());
            Map<String, Object> change = change(id, additions, deletions);
            changes.put(changeKey(zoneKey, id), change);
            zones.put(zoneKey, new ManagedZoneRecord(zone, stored.getNextChangeId() + 1));
            LOG.infof("change %s on %s: %d additions, %d deletions", id, zoneKey, additions.size(),
                    deletions.size());
            Map<String, Object> pending = new LinkedHashMap<>(change);
            pending.put("status", "pending");
            return pending;
        });
    }

    public Map<String, Object> getChange(String project, String zoneRef, String changeId) {
        return read(() -> {
            String zoneKey = requireZoneKey(project, zoneRef);
            return changes.get(changeKey(zoneKey, changeId))
                    .orElseThrow(() -> CloudDnsErrors.notFound("parameters.changeId", changeId));
        });
    }

    public Map<String, Object> listChanges(String project, String zoneRef, Integer maxResults, String pageToken,
                                           String sortBy, String sortOrder) {
        if (sortBy != null && !sortBy.isEmpty() && !sortBy.equalsIgnoreCase("changeSequence")) {
            throw CloudDnsErrors.invalid("parameters.sortBy", sortBy);
        }
        boolean descending = sortOrder != null && sortOrder.toLowerCase(Locale.ROOT).startsWith("desc");
        if (sortOrder != null && !sortOrder.isEmpty() && !descending
                && !sortOrder.toLowerCase(Locale.ROOT).startsWith("asc")) {
            throw CloudDnsErrors.invalid("parameters.sortOrder", sortOrder);
        }
        List<Map<String, Object>> found = read(() -> {
            String zoneKey = requireZoneKey(project, zoneRef);
            String prefix = zoneKey + "/changes/";
            return changes.scan(key -> key.startsWith(prefix));
        });
        Comparator<Map<String, Object>> bySequence =
                Comparator.comparingLong(change -> Long.parseLong((String) change.get("id")));
        found.sort(descending ? bySequence.reversed() : bySequence);
        return page("dns#changesListResponse", "changes", found, maxResults, pageToken);
    }

    public Map<String, Object> listRecordSets(String project, String zoneRef, Integer maxResults, String pageToken,
                                              String name, String type) {
        boolean byName = name != null && !name.isEmpty();
        boolean byType = type != null && !type.isEmpty();
        if (byType && !byName) {
            throw CloudDnsErrors.invalid("parameters.name", "");
        }
        List<RecordSet> found = read(() -> {
            String zoneKey = requireZoneKey(project, zoneRef);
            String prefix = zoneKey + "/rrsets/";
            return recordSets.scan(key -> key.startsWith(prefix));
        });
        found.removeIf(set -> byName && !set.canonicalName().equals(name.toLowerCase(Locale.ROOT))
                || byType && !set.type().equals(type));
        found.sort(RECORD_SET_ORDER);
        List<Map<String, Object>> wire = new ArrayList<>();
        for (RecordSet set : found) {
            wire.add(set.toWire());
        }
        return page("dns#resourceRecordSetsListResponse", "rrsets", wire, maxResults, pageToken);
    }

    public Map<String, Object> createRecordSet(String project, String zoneRef, Map<String, Object> body) {
        return write(() -> {
            Map<String, Object> zone = requireZone(project, zoneRef).getZone();
            RecordSet added = parseRecordSet(body, null, zone, true);
            applyChange(zoneKey(project, (String) zone.get("name")), zone, List.of(), set -> RRSET_FIELD,
                    List.of(added), set -> RRSET_FIELD);
            return added.toWire();
        });
    }

    public Map<String, Object> getRecordSet(String project, String zoneRef, String name, String type) {
        return read(() -> {
            Map<String, Object> zone = requireZone(project, zoneRef).getZone();
            return requireRecordSet(zoneKey(project, (String) zone.get("name")), name, type).toWire();
        });
    }

    public Map<String, Object> patchRecordSet(String project, String zoneRef, String name, String type,
                                              Map<String, Object> body) {
        return write(() -> {
            Map<String, Object> zone = requireZone(project, zoneRef).getZone();
            String zoneKey = zoneKey(project, (String) zone.get("name"));
            RecordSet existing = requireRecordSet(zoneKey, name, type);
            Map<String, Object> merged = new LinkedHashMap<>(existing.toWire());
            if (body != null) {
                body.forEach((field, value) -> {
                    if (value != null) {
                        merged.put(field, value);
                    }
                });
            }
            merged.put("name", existing.name());
            merged.put("type", existing.type());
            RecordSet replacement = parseRecordSet(merged, null, zone, true);
            applyChange(zoneKey, zone, List.of(existing), set -> RRSET_FIELD,
                    List.of(replacement), set -> RRSET_FIELD);
            return replacement.toWire();
        });
    }

    public void deleteRecordSet(String project, String zoneRef, String name, String type) {
        write(() -> {
            Map<String, Object> zone = requireZone(project, zoneRef).getZone();
            String zoneKey = zoneKey(project, (String) zone.get("name"));
            RecordSet existing = requireRecordSet(zoneKey, name, type);
            applyChange(zoneKey, zone, List.of(existing), set -> "parameters.name", List.of(), set -> RRSET_FIELD);
            return null;
        });
    }

    /**
     * Checks the whole change against the stored sets, then applies it as one batch: deletions
     * before additions, so one change can replace a set. Every check runs before the write, so a
     * refused change leaves the stored sets as they were, and a batch that cannot be saved throws
     * without applying any of it. Caller holds the write lock and records the change only after
     * this returns.
     */
    private void applyChange(String zoneKey, Map<String, Object> zone,
                             List<RecordSet> deletions, Function<RecordSet, String> deletionField,
                             List<RecordSet> additions, Function<RecordSet, String> additionField) {
        Map<String, RecordSet> removed = new LinkedHashMap<>();
        for (RecordSet deletion : deletions) {
            String key = recordSetKey(zoneKey, deletion.type(), deletion.canonicalName());
            Optional<RecordSet> existing = findRecordSet(zoneKey, deletion.type(), deletion.canonicalName());
            if (existing.isEmpty() || removed.putIfAbsent(key, deletion) != null) {
                throw CloudDnsErrors.notFound(deletionField.apply(deletion), describe(deletion));
            }
            if (!existing.get().sameDataAs(deletion)) {
                throw CloudDnsErrors.preconditionNotMet(deletionField.apply(deletion));
            }
        }
        Map<String, RecordSet> added = new LinkedHashMap<>();
        for (RecordSet addition : additions) {
            String key = recordSetKey(zoneKey, addition.type(), addition.canonicalName());
            boolean stored = recordSets.get(key).isPresent() && !removed.containsKey(key);
            if (stored || added.put(key, addition) != null) {
                throw CloudDnsErrors.alreadyExists(additionField.apply(addition), describe(addition));
            }
        }
        for (RecordSet addition : added.values()) {
            if (conflictsWithCname(zoneKey, addition, removed.keySet(), added)) {
                throw CloudDnsErrors.cnameConflict(additionField.apply(addition), addition.name());
            }
        }
        String apex = ((String) zone.get("dnsName")).toLowerCase(Locale.ROOT);
        for (String type : List.of("SOA", "NS")) {
            String key = recordSetKey(zoneKey, type, apex);
            if (removed.containsKey(key) && !added.containsKey(key)) {
                throw GcpException.invalidArgument("The resource record set '"
                        + deletionField.apply(removed.get(key))
                        + "' is invalid because a zone must contain exactly one resource record set of type '"
                        + type + "' at the apex.").withReason("invalidZoneApex");
            }
        }
        recordSets.apply(StorageBatch.of(added, removed.keySet()));
    }

    /** A name holds either one CNAME set or sets of other types, as DNS requires and Cloud DNS enforces. */
    private boolean conflictsWithCname(String zoneKey, RecordSet addition, Set<String> removed,
                                       Map<String, RecordSet> added) {
        for (String type : RecordSetRules.SUPPORTED_TYPES) {
            if (type.equals(addition.type())) {
                continue;
            }
            boolean eitherIsCname = type.equals("CNAME") || addition.type().equals("CNAME");
            String key = recordSetKey(zoneKey, type, addition.canonicalName());
            boolean present = added.containsKey(key) || recordSets.get(key).isPresent() && !removed.contains(key);
            if (eitherIsCname && present) {
                return true;
            }
        }
        return false;
    }

    /** {@code list} is the change list the set came in, or null for the per-record API's single set. */
    private static RecordSet parseRecordSet(Object raw, String list, Map<String, Object> zone, boolean validate) {
        String entity = list != null ? list : RRSET_FIELD;
        if (!(raw instanceof Map<?, ?> map)) {
            throw CloudDnsErrors.required(entity);
        }
        if (!(map.get("name") instanceof String name) || name.isEmpty()) {
            throw CloudDnsErrors.required(entity + ".name");
        }
        if (!(map.get("type") instanceof String type) || type.isEmpty()) {
            throw CloudDnsErrors.required(entity + ".type");
        }
        String field = list != null ? list + "[" + name + "][" + type + "]" : RRSET_FIELD;
        int ttl = switch (map.get("ttl")) {
            case null -> 0;
            case Integer seconds -> seconds;
            case Long seconds when seconds == seconds.intValue() -> seconds.intValue();
            case Object other -> throw CloudDnsErrors.invalid(field + ".ttl", other);
        };
        List<String> rrdatas = new ArrayList<>();
        for (Object rrdata : asList(map.get("rrdatas"), field + ".rrdata")) {
            if (!(rrdata instanceof String text)) {
                throw CloudDnsErrors.invalid(field + ".rrdata", rrdata);
            }
            rrdatas.add(text);
        }
        Map<String, Object> routingPolicy = null;
        if (map.get("routingPolicy") instanceof Map<?, ?> policy && !policy.isEmpty()) {
            routingPolicy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : policy.entrySet()) {
                routingPolicy.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        RecordSet set = new RecordSet(name, type, ttl, rrdatas, routingPolicy);
        if (validate) {
            RecordSetRules.validate(set, field, (String) zone.get("dnsName"));
        }
        return RecordSetRules.normalize(set);
    }

    private static String listField(String list, RecordSet set) {
        return list + "[" + set.name() + "][" + set.type() + "]";
    }

    private RecordSet requireRecordSet(String zoneKey, String name, String type) {
        return findRecordSet(zoneKey, type, name.toLowerCase(Locale.ROOT))
                .orElseThrow(() -> CloudDnsErrors.notFound("parameters.name", name));
    }

    /** A lookup names any type it likes; only a supported one is turned into a storage key. */
    private Optional<RecordSet> findRecordSet(String zoneKey, String type, String canonicalName) {
        return RecordSetRules.SUPPORTED_TYPES.contains(type)
                ? recordSets.get(recordSetKey(zoneKey, type, canonicalName))
                : Optional.empty();
    }

    private static String describe(RecordSet set) {
        return set.name() + " (" + set.type() + ")";
    }

    private static Map<String, Object> change(String id, List<RecordSet> additions, List<RecordSet> deletions) {
        Map<String, Object> change = new LinkedHashMap<>();
        change.put("kind", "dns#change");
        change.put("additions", additions.stream().sorted(RECORD_SET_ORDER).map(RecordSet::toWire).toList());
        change.put("deletions", deletions.stream().sorted(RECORD_SET_ORDER).map(RecordSet::toWire).toList());
        change.put("startTime", now());
        change.put("id", id);
        change.put("status", "done");
        return change;
    }

    /** {@code zoneRef} is the zone's name or its numeric id; Cloud DNS takes either in every path. */
    private ManagedZoneRecord requireZone(String project, String zoneRef) {
        Optional<ManagedZoneRecord> byName = zones.get(zoneKey(project, zoneRef));
        if (byName.isPresent()) {
            return byName.get();
        }
        if (NUMERIC_ID.matcher(zoneRef).matches()) {
            String prefix = zoneKey(project, "");
            for (ManagedZoneRecord stored : zones.scan(key -> key.startsWith(prefix))) {
                if (zoneRef.equals(stored.getZone().get("id"))) {
                    return stored;
                }
            }
        }
        throw CloudDnsErrors.notFound("parameters.managedZone", zoneRef);
    }

    private String requireZoneKey(String project, String zoneRef) {
        return zoneKey(project, (String) requireZone(project, zoneRef).getZone().get("name"));
    }

    private static String zoneKey(String project, String zoneName) {
        return "projects/" + project + "/managedZones/" + zoneName;
    }

    /**
     * The type comes before the name because a supported type holds no slash, so the name is
     * always everything after the type segment, whatever a lookup sends as a name.
     */
    private static String recordSetKey(String zoneKey, String type, String canonicalName) {
        return zoneKey + "/rrsets/" + type + "/" + canonicalName;
    }

    private static String changeKey(String zoneKey, String changeId) {
        return zoneKey + "/changes/" + changeId;
    }

    private static <V> Set<String> prefixedKeys(StorageBackend<String, V> store, String prefix) {
        Set<String> keys = new HashSet<>();
        for (String key : store.keys()) {
            if (key.startsWith(prefix)) {
                keys.add(key);
            }
        }
        return keys;
    }

    private static Map<String, Object> page(String kind, String field, List<Map<String, Object>> all,
                                            Integer maxResults, String pageToken) {
        if (maxResults != null && maxResults <= 0) {
            throw CloudDnsErrors.invalid("parameters.maxResults", maxResults);
        }
        int size = maxResults != null ? Math.min(maxResults, DEFAULT_PAGE_SIZE) : DEFAULT_PAGE_SIZE;
        PageToken.Page<Map<String, Object>> page = PageToken.paginate(all, size, pageToken);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("kind", kind);
        response.put(field, page.items());
        if (page.nextPageToken() != null) {
            response.put("nextPageToken", page.nextPageToken());
        }
        return response;
    }

    /** Sort key that lists a zone from its apex down: labels reversed, joined by a character below any label's. */
    private static String reversedLabels(String name) {
        return String.join(" ", Arrays.asList(name.split("\\.")).reversed());
    }

    private static String requireString(Map<String, Object> request, String key, String field) {
        if (request.get(key) instanceof String text && !text.isEmpty()) {
            return text;
        }
        throw CloudDnsErrors.required(field);
    }

    private static List<?> asList(Object raw, String field) {
        if (raw == null) {
            return List.of();
        }
        if (raw instanceof List<?> list) {
            return list;
        }
        throw CloudDnsErrors.invalid(field, raw);
    }

    /**
     * False for what Cloud DNS leaves out of a zone: an empty string, list or message, and a
     * message holding only those, such as the {@code privateVisibilityConfig} with no networks
     * that Terraform sends for a public zone.
     */
    private static boolean hasValue(Object value) {
        return switch (value) {
            case null -> false;
            case String text -> !text.isEmpty();
            case List<?> list -> !list.isEmpty();
            case Map<?, ?> map -> map.values().stream().anyMatch(CloudDnsService::hasValue);
            default -> true;
        };
    }

    /** A description may be empty and a label may have an empty value; other fields follow {@link #hasValue}. */
    private static boolean isSent(String field, Object value) {
        return switch (field) {
            case "description" -> value instanceof String;
            case "labels" -> value instanceof Map<?, ?> labels && !labels.isEmpty();
            default -> hasValue(value);
        };
    }

    private static String now() {
        return TIMESTAMP.format(Instant.now());
    }

    private <T> T read(Supplier<T> action) {
        return locked(lock.readLock(), action);
    }

    private <T> T write(Supplier<T> action) {
        return locked(lock.writeLock(), action);
    }

    private static <T> T locked(Lock held, Supplier<T> action) {
        held.lock();
        try {
            return action.get();
        } finally {
            held.unlock();
        }
    }
}
