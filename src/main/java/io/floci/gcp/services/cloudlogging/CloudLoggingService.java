package io.floci.gcp.services.cloudlogging;

import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.PageToken;
import io.floci.gcp.core.common.ProjectRegistry;
import io.floci.gcp.core.common.ServiceDescriptor;
import io.floci.gcp.core.common.ServiceProtocol;
import io.floci.gcp.core.common.ServiceRegistry;
import io.floci.gcp.lifecycle.GrpcServerManager;
import io.floci.gcp.services.cloudlogging.model.StoredLogEntry;
import io.floci.gcp.services.iam.IamResource;
import io.floci.gcp.services.iam.authorization.IamAuthorizationService;
import io.floci.gcp.services.iam.authorization.IamPermissionCheck;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.time.Instant;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@ApplicationScoped
public class CloudLoggingService {

    private static final Logger LOG = Logger.getLogger(CloudLoggingService.class);
    private static final String PRIVATE_LOG_ENTRIES_LIST = "logging.privateLogEntries.list";
    private static final List<String> LIST_PERMISSIONS = List.of("logging.logEntries.list",
            PRIVATE_LOG_ENTRIES_LIST, "logging.views.access");
    private static final String DATA_ACCESS_LOG_ID = "cloudaudit.googleapis.com/data_access";
    private static final Pattern CONTAINER =
            Pattern.compile("(?:projects|organizations|folders|billingAccounts)/[^/]+");
    private static final Pattern VIEW = Pattern.compile(CONTAINER.pattern()
            + "/locations/[^/]+/buckets/[^/]+/views/[^/]+");
    /** entries.list pageSize: "Default is 50. If the value is negative, the request is rejected." */
    private static final int DEFAULT_PAGE_SIZE = 50;

    private final StorageBackend<String, StoredLogEntry> entryStore;
    private final AtomicLong sequence = new AtomicLong(0);

    private final ServiceRegistry serviceRegistry;
    private final EmulatorConfig config;
    private final GrpcServerManager grpcServerManager;
    private final CloudLoggingSinkService sinkService;
    private final CloudLoggingMetricService metricService;
    private final ProjectRegistry projects;
    private final Instance<IamAuthorizationService> authorization;
    private final CloudLoggingIamAuthorizationAdapter iamAdapter;

    @Inject
    public CloudLoggingService(ServiceRegistry serviceRegistry, EmulatorConfig config,
            StorageFactory storageFactory, GrpcServerManager grpcServerManager, CloudLoggingSinkService sinkService,
            CloudLoggingMetricService metricService, ProjectRegistry projects,
            Instance<IamAuthorizationService> authorization, CloudLoggingIamAuthorizationAdapter iamAdapter) {
        this.serviceRegistry = serviceRegistry;
        this.config = config;
        this.grpcServerManager = grpcServerManager;
        this.sinkService = sinkService;
        this.metricService = metricService;
        this.projects = projects;
        this.authorization = authorization;
        this.iamAdapter = iamAdapter;
        this.entryStore = storageFactory.createGlobal("cloudlogging-entries", "cloudlogging-entries.json",
                new TypeReference<Map<String, StoredLogEntry>>() {});
    }

    CloudLoggingService(StorageBackend<String, StoredLogEntry> entryStore) {
        this(entryStore, null);
    }

    CloudLoggingService(StorageBackend<String, StoredLogEntry> entryStore, ProjectRegistry projects) {
        this.entryStore = entryStore;
        this.projects = projects;
        this.serviceRegistry = null;
        this.config = null;
        this.grpcServerManager = null;
        this.sinkService = null;
        this.metricService = null;
        this.authorization = null;
        this.iamAdapter = null;
    }

    void onStart(@Observes StartupEvent ev) {
        serviceRegistry.register(ServiceDescriptor.builder("logging")
                .enabled(config.services().logging().enabled())
                .storageKey("logging")
                .protocol(ServiceProtocol.GRPC)
                .resourceClasses(CloudLoggingController.class, CloudLoggingConfigController.class,
                        CloudLoggingConfigHttpController.class, CloudLoggingMetricsController.class,
                        CloudLoggingMetricsHttpController.class)
                .api("logging.googleapis.com", "Cloud Logging API", CloudLoggingHttpController.class)
                .usageAdapter(new CloudLoggingServiceUsageAdapter())
                .build());
        grpcServerManager.bind(new CloudLoggingController(this));
        if (config.services().logging().enabled()) {
            grpcServerManager.bind(new CloudLoggingConfigController(sinkService));
            grpcServerManager.bind(new CloudLoggingMetricsController(metricService));
        }
    }

    // ── Write ────────────────────────────────────────────────────────────────

    public void writeLogEntries(String defaultLogName, String defaultResourceType,
            Map<String, String> defaultResourceLabels, Map<String, String> defaultLabels,
            List<StoredLogEntry> entries, boolean dryRun) {
        if (entries.isEmpty()) {
            throw GcpException.invalidArgument("WriteLogEntries requires at least one entry");
        }
        for (StoredLogEntry entry : entries) {
            String logName = blankToNull(entry.getLogName()) != null ? entry.getLogName() : defaultLogName;
            if (blankToNull(logName) == null) {
                throw GcpException.invalidArgument(
                        "Log entry is missing a log_name and no default log_name was provided");
            }
            entry.setLogName(canonical(logName));

            if (entry.getResourceType() == null) {
                entry.setResourceType(defaultResourceType != null ? defaultResourceType : "global");
                if (entry.getResourceLabels() == null) {
                    entry.setResourceLabels(defaultResourceLabels);
                }
            }

            entry.setLabels(mergeLabels(defaultLabels, entry.getLabels()));

            if (blankToNull(entry.getInsertId()) == null) {
                entry.setInsertId(UUID.randomUUID().toString());
            }
            String now = Instant.now().toString();
            entry.setReceiveTimestamp(now);
            if (blankToNull(entry.getTimestamp()) == null) {
                entry.setTimestamp(now);
            }
            entry.setSequence(sequence.incrementAndGet());
        }

        if (dryRun) {
            LOG.debugf("writeLogEntries dryRun=true validated %d entries", entries.size());
            return;
        }
        for (StoredLogEntry entry : entries) {
            entryStore.put(key(entry), entry);
        }
        if (sinkService != null) {
            recordSinkErrors(sinkService.exportEntries(entries));
        }
        if (metricService != null) {
            metricService.record(entries);
        }
        LOG.debugf("writeLogEntries stored %d entries", entries.size());
    }

    /**
     * Writes one {@code logging.googleapis.com/sink_error} entry per failed delivery, shaped as the documented
     * example (https://docs.cloud.google.com/logging/docs/export/troubleshoot): a {@code logging_sink} resource, the
     * {@code LoggingSinkConfigErrorV2} labels, severity ERROR and a text payload naming the error code. They are
     * stored only, never routed again, so a failing sink cannot feed itself. A sink created under a project number
     * writes under the project's ID, as Logging names a project's logs {@code projects/[PROJECT_ID]/logs/[LOG_ID]}
     * (https://cloud.google.com/logging/docs/reference/v2/rest/v2/LogEntry).
     */
    private void recordSinkErrors(List<CloudLoggingSinkService.SinkError> errors) {
        for (CloudLoggingSinkService.SinkError error : errors) {
            if (!error.parent().startsWith("projects/")) {
                continue;
            }
            String parent = projects.canonicalProjectName(error.parent());
            String project = parent.substring("projects/".length());
            StoredLogEntry entry = new StoredLogEntry();
            entry.setLogName(parent + "/logs/logging.googleapis.com%2Fsink_error");
            entry.setResourceType("logging_sink");
            entry.setResourceLabels(Map.of("destination", error.destination(), "name", error.sinkId(),
                    "project_id", project));
            entry.setLabels(Map.of("activity_type_name", "LoggingSinkConfigErrorV2", "destination", error.destination(),
                    "error_code", error.errorCode(), "error_detail", "", "sink_id", error.sinkId()));
            entry.setSeverity("ERROR");
            entry.setTextPayload("Cloud Logging sink configuration error in " + project + ", sink " + error.sinkId()
                    + ": " + error.errorCode() + " ()");
            String now = Instant.now().toString();
            entry.setInsertId(UUID.randomUUID().toString());
            entry.setTimestamp(now);
            entry.setReceiveTimestamp(now);
            entry.setSequence(sequence.incrementAndGet());
            entryStore.put(key(entry), entry);
        }
    }

    // ── Read ─────────────────────────────────────────────────────────────────

    public PageToken.Page<StoredLogEntry> listLogEntries(List<String> resourceNames, String filter,
            String orderBy, int pageSize, String pageToken) {
        if (resourceNames == null || resourceNames.isEmpty()) {
            throw GcpException.invalidArgument("ListLogEntries requires at least one resource name");
        }
        resourceNames.forEach(CloudLoggingService::requireContainer);
        if (pageSize < 0) {
            throw GcpException.invalidArgument("pageSize must not be negative");
        }
        Predicate<StoredLogEntry> readable = authorizeList(resourceNames);
        Predicate<StoredLogEntry> filterPredicate = SinkLogEntryFilter.parse(filter);
        List<String> prefixes = resourceNames.stream().map(r -> canonical(r) + "/logs/").collect(Collectors.toList());

        // "Entries with equal timestamps are returned in order of their insertId values."
        Comparator<StoredLogEntry> comparator = Comparator
                .comparing(CloudLoggingService::entryInstant)
                .thenComparing(StoredLogEntry::getInsertId, Comparator.nullsFirst(Comparator.naturalOrder()))
                .thenComparingLong(StoredLogEntry::getSequence);
        if (orderBy != null && orderBy.toLowerCase().contains("desc")) {
            comparator = comparator.reversed();
        }

        List<StoredLogEntry> matched = entryStore.scan(k -> true).stream()
                .filter(e -> prefixes.stream().anyMatch(p -> e.getLogName().startsWith(p)))
                .filter(filterPredicate)
                .filter(readable)
                .sorted(comparator)
                .collect(Collectors.toList());

        return PageToken.paginate(matched, pageSize == 0 ? DEFAULT_PAGE_SIZE : pageSize, pageToken);
    }

    /**
     * entries.list reads from "resource containers or specific LogViews"
     * (https://docs.cloud.google.com/logging/docs/reference/v2/rest/v2/entries/list). A view shows the entries its
     * filter selects from its log bucket (https://docs.cloud.google.com/logging/docs/logs-views), and the emulator has
     * no log buckets: a view name is refused rather than answered with an empty page.
     */
    private static void requireContainer(String resourceName) {
        if (resourceName != null && CONTAINER.matcher(resourceName).matches()) {
            return;
        }
        if (resourceName != null && VIEW.matcher(resourceName).matches()) {
            throw GcpException.unimplemented("Listing log entries through a log view is not supported: "
                    + resourceName);
        }
        throw GcpException.invalidArgument("Invalid resource name: " + resourceName);
    }

    /**
     * In enforce mode, entries.list needs "one or more of the following IAM permissions on the specified resource
     * resourceNames: logging.logEntries.list, logging.privateLogEntries.list, logging.views.access"
     * (https://docs.cloud.google.com/logging/docs/reference/v2/rest/v2/entries/list); a caller without one of them
     * on one of the resources is refused. Data Access audit entries are private logs: Logs Viewer "lets a principal
     * access all log data stored in the _Required and _Default log buckets, except for data access logs", which
     * need the Private Logs Viewer role (https://docs.cloud.google.com/logging/docs/access-control), so they are
     * left out for a caller without logging.privateLogEntries.list on their resource. Returns the entries the
     * caller may read.
     */
    private Predicate<StoredLogEntry> authorizeList(List<String> resourceNames) {
        if (authorization == null || !authorization.isResolvable() || !authorization.get().enabled()) {
            return entry -> true;
        }
        Set<String> privateParents = new HashSet<>();
        for (String resourceName : resourceNames) {
            IamResource target = iamAdapter.entriesResource(canonical(resourceName));
            List<String> granted = authorization.get().testCurrentPermissions(iamAdapter, target, LIST_PERMISSIONS);
            if (granted.isEmpty()) {
                throw iamAdapter.permissionDenied(new IamPermissionCheck(LIST_PERMISSIONS.getFirst(), target));
            }
            if (granted.contains(PRIVATE_LOG_ENTRIES_LIST)) {
                privateParents.add(target.name() + "/logs/");
            }
        }
        return entry -> !DATA_ACCESS_LOG_ID.equals(SinkLogEntryFilter.decodedLogId(entry.getLogName()))
                || privateParents.stream().anyMatch(parent -> entry.getLogName().startsWith(parent));
    }

    public List<String> listLogs(String parent) {
        String prefix = parent + "/logs/";
        return entryStore.scan(k -> true).stream()
                .map(StoredLogEntry::getLogName)
                .filter(name -> name.startsWith(prefix))
                .distinct()
                .sorted()
                .collect(Collectors.toList());
    }

    public void deleteLog(String logName) {
        List<StoredLogEntry> entries = entryStore.scan(k -> true).stream()
                .filter(e -> logName.equals(e.getLogName()))
                .collect(Collectors.toList());
        if (entries.isEmpty()) {
            throw GcpException.notFound("Log not found: " + logName);
        }
        entries.forEach(e -> entryStore.delete(key(e)));
        LOG.debugf("deleteLog removed %d entries for %s", entries.size(), logName);
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private String canonical(String resource) {
        return projects == null ? resource : projects.canonicalResourceName(resource);
    }

    private static String key(StoredLogEntry entry) {
        return entry.getLogName() + "#" + entry.getSequence();
    }

    private static Instant entryInstant(StoredLogEntry entry) {
        try {
            return Instant.parse(entry.getTimestamp());
        } catch (Exception e) {
            return Instant.EPOCH;
        }
    }

    private static Map<String, String> mergeLabels(Map<String, String> defaults, Map<String, String> entryLabels) {
        if ((defaults == null || defaults.isEmpty()) && (entryLabels == null || entryLabels.isEmpty())) {
            return entryLabels;
        }
        Map<String, String> merged = new LinkedHashMap<>();
        if (defaults != null) {
            merged.putAll(defaults);
        }
        if (entryLabels != null) {
            merged.putAll(entryLabels); // entry labels win over request defaults
        }
        return merged;
    }

    private static String blankToNull(String s) {
        return (s == null || s.isBlank()) ? null : s;
    }
}
