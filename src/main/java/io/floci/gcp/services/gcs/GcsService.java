package io.floci.gcp.services.gcs;

import com.google.protobuf.ByteString;
import com.google.pubsub.v1.PubsubMessage;
import io.floci.core.json.CoreJackson;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.ProjectNumbers;
import io.floci.gcp.core.common.ServiceDescriptor;
import io.floci.gcp.core.common.ServiceProtocol;
import io.floci.gcp.core.common.ServiceRegistry;
import io.floci.gcp.lifecycle.GrpcServerManager;
import io.floci.gcp.services.credentials.GcsAuthorizationService;
import io.floci.gcp.services.gcs.model.CompletedResumableUpload;
import io.floci.gcp.services.gcs.model.GcsBucket;
import io.floci.gcp.services.gcs.model.GcsComposeSource;
import io.floci.gcp.services.gcs.model.GcsContentRange;
import io.floci.gcp.services.gcs.model.GcsMultipartUpload;
import io.floci.gcp.services.gcs.model.GcsObjectDownload;
import io.floci.gcp.services.gcs.model.GcsObjectMeta;
import io.floci.gcp.services.gcs.model.GcsObjectPreconditions;
import io.floci.gcp.services.gcs.model.GcsRewriteResult;
import io.floci.gcp.services.gcs.model.GcsRewriteSession;
import io.floci.gcp.services.gcs.model.GcsStreamingUpload;
import io.floci.gcp.services.gcs.model.ResumableChunkOutcome;
import io.floci.gcp.services.gcs.model.ResumableUpload;
import io.floci.gcp.services.gcs.model.SoftDeletedBucket;
import io.floci.gcp.services.gcs.model.StoredAcl;
import io.floci.gcp.services.gcs.model.StoredNotification;
import io.floci.gcp.services.iam.IamBucketLifecycleService;
import io.floci.gcp.services.iam.model.StoredPolicy;
import io.floci.gcp.services.pubsub.PubSubService;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.math.BigInteger;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.CRC32C;

@ApplicationScoped
public class GcsService {

    private static final Logger LOG = Logger.getLogger(GcsService.class);
    private static final int OBJECT_LOCK_COUNT = 256;
    private static final int COMPLETED_RESUMABLE_UPLOAD_HISTORY = 1024;
    private static final int UNIFORM_BUCKET_LEVEL_ACCESS_LOCK_DAYS = 90;

    private final StorageBackend<String, GcsBucket> bucketStore;
    private final StorageBackend<String, SoftDeletedBucket> softDeletedBucketStore;
    private final StorageBackend<String, GcsObjectMeta> objectMetaStore;
    private final StorageBackend<String, byte[]> objectDataStore;
    private final StorageBackend<String, StoredAcl> aclStore;
    private final StorageBackend<String, StoredNotification> notificationStore;
    private final StorageBackend<String, GcsMultipartUpload> multipartUploadStore;
    private final Object multipartLock = new Object();
    private final ConcurrentHashMap<String, ResumableUpload> resumableUploads = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, GcsRewriteSession> rewriteSessions = new ConcurrentHashMap<>();
    private final Map<String, CompletedResumableUpload> completedResumableUploads = Collections.synchronizedMap(
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CompletedResumableUpload> eldest) {
                    return size() > COMPLETED_RESUMABLE_UPLOAD_HISTORY;
                }
            });
    private final ConcurrentHashMap<String, GcsStreamingUpload> streamingUploads = new ConcurrentHashMap<>();
    /**
     * Each bucket's default object ACL, read on every object write; filled from the ACL store on
     * first use and dropped by every change, which goes through {@link #changeDefaultObjectAcl}.
     */
    private final ConcurrentHashMap<String, List<StoredAcl>> defaultObjectAcls = new ConcurrentHashMap<>();
    private final Object[] bucketLocks = createObjectLocks();
    private final Object[] objectLocks = createObjectLocks();
    private final Object[] uploadLocks = createObjectLocks();
    private final AtomicLong generationSequence;

    private final ServiceRegistry serviceRegistry;
    private final EmulatorConfig config;
    private final String defaultProjectId;
    private final PubSubService pubSubService;
    private final GrpcServerManager grpcServerManager;
    private final GcsAuthorizationService authorizationService;
    private final GcsGrpcAuthorizationInterceptor grpcAuthorizationInterceptor;
    private final IamBucketLifecycleService bucketLifecycleService;

    @Inject
    jakarta.enterprise.inject.Instance<io.floci.gcp.services.eventarc.EventarcService> eventarcServiceInstance;

    private static final ObjectMapper MAPPER = CoreJackson.jsonMapper();
    private static final Pattern PROJECT_TEAM_ENTITY = Pattern.compile("project-(owners|editors|viewers)-(.+)");

    @Inject
    public GcsService(ServiceRegistry serviceRegistry, EmulatorConfig config,
            StorageFactory storageFactory, PubSubService pubSubService,
            GrpcServerManager grpcServerManager, GcsAuthorizationService authorizationService,
            GcsGrpcAuthorizationInterceptor grpcAuthorizationInterceptor,
            IamBucketLifecycleService bucketLifecycleService) {
        this.serviceRegistry = serviceRegistry;
        this.config = config;
        this.defaultProjectId = config.defaultProjectId();
        this.pubSubService = pubSubService;
        this.grpcServerManager = grpcServerManager;
        this.authorizationService = authorizationService;
        this.grpcAuthorizationInterceptor = grpcAuthorizationInterceptor;
        this.bucketLifecycleService = bucketLifecycleService;
        this.bucketStore = storageFactory.createGlobal("gcs-buckets", "gcs-buckets.json",
                new TypeReference<Map<String, GcsBucket>>() {});
        this.softDeletedBucketStore = storageFactory.createGlobal("gcs-soft-deleted-buckets",
                "gcs-soft-deleted-buckets.json", new TypeReference<Map<String, SoftDeletedBucket>>() {});
        this.objectMetaStore = storageFactory.createGlobal("gcs-objects", "gcs-objects.json",
                new TypeReference<Map<String, GcsObjectMeta>>() {});
        this.objectDataStore = storageFactory.createGlobal("gcs-object-data", "gcs-object-data.json",
                new TypeReference<Map<String, byte[]>>() {});
        migrateLegacyObjectKeys();
        this.generationSequence = new AtomicLong(maxGeneration());
        this.aclStore = storageFactory.createGlobal("gcs-acls", "gcs-acls.json",
                new TypeReference<Map<String, StoredAcl>>() {});
        migrateLegacyObjectAcls();
        dropAclsOfMissingBuckets();
        this.multipartUploadStore = storageFactory.createGlobal("gcs-multipart", "gcs-multipart.json",
                new TypeReference<Map<String, GcsMultipartUpload>>() {});
        this.notificationStore = storageFactory.createGlobal("gcs-notifications", "gcs-notifications.json",
                new TypeReference<Map<String, StoredNotification>>() {});
    }

    GcsService(StorageBackend<String, GcsBucket> bucketStore,
            StorageBackend<String, GcsObjectMeta> objectMetaStore,
            StorageBackend<String, StoredAcl> aclStore,
            String defaultProjectId) {
        this(bucketStore, objectMetaStore, StorageFactory.createInMemory(),
                aclStore, defaultProjectId);
    }

    GcsService(StorageBackend<String, GcsBucket> bucketStore,
            StorageBackend<String, GcsObjectMeta> objectMetaStore,
            StorageBackend<String, byte[]> objectDataStore,
            StorageBackend<String, StoredAcl> aclStore,
            String defaultProjectId) {
        this(bucketStore, objectMetaStore, objectDataStore, aclStore, defaultProjectId, null);
    }

    GcsService(StorageBackend<String, GcsBucket> bucketStore,
            StorageBackend<String, GcsObjectMeta> objectMetaStore,
            StorageBackend<String, byte[]> objectDataStore,
            StorageBackend<String, StoredAcl> aclStore,
            String defaultProjectId,
            IamBucketLifecycleService bucketLifecycleService) {
        this(bucketStore, objectMetaStore, objectDataStore, aclStore, StorageFactory.createInMemory(),
                defaultProjectId, bucketLifecycleService);
    }

    GcsService(StorageBackend<String, GcsBucket> bucketStore,
            StorageBackend<String, GcsObjectMeta> objectMetaStore,
            StorageBackend<String, byte[]> objectDataStore,
            StorageBackend<String, StoredAcl> aclStore,
            StorageBackend<String, GcsMultipartUpload> multipartUploadStore,
            String defaultProjectId) {
        this(bucketStore, objectMetaStore, objectDataStore, aclStore, multipartUploadStore,
                defaultProjectId, null);
    }

    GcsService(StorageBackend<String, GcsBucket> bucketStore,
            StorageBackend<String, GcsObjectMeta> objectMetaStore,
            StorageBackend<String, byte[]> objectDataStore,
            StorageBackend<String, StoredAcl> aclStore,
            StorageBackend<String, GcsMultipartUpload> multipartUploadStore,
            String defaultProjectId,
            IamBucketLifecycleService bucketLifecycleService) {
        this(bucketStore, StorageFactory.createInMemory(), objectMetaStore, objectDataStore, aclStore,
                multipartUploadStore, defaultProjectId, bucketLifecycleService);
    }

    GcsService(StorageBackend<String, GcsBucket> bucketStore,
            StorageBackend<String, SoftDeletedBucket> softDeletedBucketStore,
            StorageBackend<String, GcsObjectMeta> objectMetaStore,
            StorageBackend<String, byte[]> objectDataStore,
            StorageBackend<String, StoredAcl> aclStore,
            StorageBackend<String, GcsMultipartUpload> multipartUploadStore,
            String defaultProjectId,
            IamBucketLifecycleService bucketLifecycleService) {
        this.multipartUploadStore = multipartUploadStore;
        this.bucketStore = bucketStore;
        this.softDeletedBucketStore = softDeletedBucketStore;
        this.objectMetaStore = objectMetaStore;
        this.objectDataStore = objectDataStore;
        migrateLegacyObjectKeys();
        this.generationSequence = new AtomicLong(maxGeneration());
        this.aclStore = aclStore;
        migrateLegacyObjectAcls();
        dropAclsOfMissingBuckets();
        this.defaultProjectId = defaultProjectId;
        this.notificationStore = StorageFactory.createInMemory();
        this.serviceRegistry = null;
        this.config = null;
        this.pubSubService = null;
        this.grpcServerManager = null;
        this.authorizationService = null;
        this.grpcAuthorizationInterceptor = null;
        this.bucketLifecycleService = bucketLifecycleService;
    }

    void onStart(@Observes StartupEvent ev) {
        bucketLifecycleService.registerBucketResolver(this::getBucket);
        serviceRegistry.register(ServiceDescriptor.builder("gcs")
                .enabled(config.services().gcs().enabled())
                .storageKey("gcs")
                .protocol(ServiceProtocol.GRPC)
                .resourceClasses(GcsBucketController.class, GcsObjectController.class,
                        GcsUploadController.class, GcsDownloadController.class,
                        GcsXmlDownloadController.class, GcsNotificationController.class,
                        GcsBatchController.class, GcsGrpcController.class,
                        GcsProjectController.class,
                        GcsHmacKeyController.class)
                .api("storage.googleapis.com", "Cloud Storage API")
                .usageAdapter(new GcsServiceUsageAdapter(this))
                .build());
        if (config.services().gcs().enabled()) {
            grpcServerManager.bind(new GcsGrpcController(this, config, authorizationService),
                    grpcAuthorizationInterceptor);
        }
    }

    @SuppressWarnings("unchecked")
    public GcsBucket createBucket(String name, String projectId, String baseUrl,
            Map<String, Object> body) {
        return createBucket(name, projectId, baseUrl, body, null);
    }

    public GcsBucket createBucket(String name, String projectId, String baseUrl,
            Map<String, Object> body, String authorization) {
        GcsBucketNames.validate(name);
        if (bucketLifecycleService == null) {
            return createBucketUncoordinated(name, projectId, baseUrl, body);
        }
        return bucketLifecycleService.createBucket(
                name,
                authorization,
                establishPolicy -> createBucketAndPolicy(
                        name, projectId, baseUrl, body, establishPolicy));
    }

    @SuppressWarnings("unchecked")
    private GcsBucket createBucketUncoordinated(String name, String projectId, String baseUrl,
            Map<String, Object> body) {
        LOG.debugf("createBucket name=%s project=%s", name, projectId);
        // Validate before the existence check: a malformed name is a 400 regardless of
        // whether something with that name happens to exist.
        GcsBucketNames.validate(name);
        validateCustomPlacement(body);
        if (body != null) {
            // Refuse a wrong type before anything is stored: a value the bucket cannot hold would
            // otherwise be persisted and break every later read of the bucket.
            requireFieldType(body, "location", String.class, "a string");
            requireBucketFieldTypes(body);
        }
        Map<String, String> labels = body == null ? null : patchLabels(null, body.get("labels"));
        synchronized (bucketLock(name)) {
            if (bucketStore.get(name).isPresent()) {
                LOG.warnf("createBucket failed: bucket already exists name=%s", name);
                // GCS documents `conflict` as the only 409 reason, and client code branches
                // on it; the generic ALREADY_EXISTS mapping would emit `alreadyExists`.
                throw GcpException.alreadyExists(
                        "You already own this bucket. Please select another name.").withReason("conflict");
            }
            String now = nowTimestamp();
            GcsBucket bucket = new GcsBucket();
            bucket.setId(name);
            bucket.setName(name);
            bucket.setProjectId(projectId != null ? projectId : defaultProjectId);
            bucket.setProjectNumber(ProjectNumbers.of(bucket.getProjectId()));
            String location = body != null && body.containsKey("location")
                    ? (String) body.get("location") : "US";
            bucket.setLocation(location.toUpperCase());
            String storageClass = body != null && body.containsKey("storageClass")
                    ? (String) body.get("storageClass") : "STANDARD";
            bucket.setStorageClass(storageClass);
            bucket.setTimeCreated(now);
            bucket.setUpdated(now);
            bucket.setSelfLink(baseUrl + "/storage/v1/b/" + name);
            bucket.setEtag("CAE=");
            bucket.setGeneration(String.valueOf(nextGeneration()));
            if (body != null) {
                bucket.setLabels(labels);
                if (body.get("customPlacementConfig") instanceof Map<?, ?> placement) {
                    bucket.setCustomPlacementConfig(customPlacementConfig(placement));
                }
                if (body.containsKey("versioning")) {
                    bucket.setVersioning((Map<String, Object>) body.get("versioning"));
                }
                if (body.containsKey("lifecycle")) {
                    bucket.setLifecycle((Map<String, Object>) body.get("lifecycle"));
                }
                if (body.containsKey("cors")) {
                    bucket.setCors((List<Map<String, Object>>) body.get("cors"));
                }
                if (body.containsKey("retentionPolicy")) {
                    bucket.setRetentionPolicy(
                            withEffectiveTime((Map<String, Object>) body.get("retentionPolicy")));
                }
                if (body.containsKey("iamConfiguration")) {
                    bucket.setIamConfiguration(updateIamConfiguration(
                            null, (Map<String, Object>) body.get("iamConfiguration"), true));
                }
                if (body.containsKey("defaultEventBasedHold")) {
                    bucket.setDefaultEventBasedHold((Boolean) body.get("defaultEventBasedHold"));
                }
            }
            bucket.setSoftDeletePolicy(softDeletePolicy(
                    body != null && body.get("softDeletePolicy") instanceof Map<?, ?> requested
                            ? (Map<String, Object>) requested : Map.of(),
                    null));
            bucketStore.put(name, bucket);
            seedDefaultObjectAcl(bucket);
            return bucket;
        }
    }

    private GcsBucket createBucketAndPolicy(String name, String projectId, String baseUrl,
            Map<String, Object> body, Runnable establishPolicy) {
        synchronized (bucketLock(name)) {
            GcsBucket created = createBucketUncoordinated(name, projectId, baseUrl, body);
            try {
                establishPolicy.run();
                return created;
            } catch (RuntimeException | Error failure) {
                rollbackBucketCreation(name, created, failure);
                throw failure;
            }
        }
    }

    private void rollbackBucketCreation(String name, GcsBucket created, Throwable failure) {
        try {
            if (bucketStore.get(name).orElse(null) == created) {
                bucketStore.delete(name);
                bucketStore.checkpoint();
                deleteBucketAcls(name);
            }
        } catch (RuntimeException | Error rollbackFailure) {
            failure.addSuppressed(rollbackFailure);
        }
    }

    /** The project that owns a bucket, for every policy that asks; NOT_FOUND when there is no such bucket. */
    public String bucketProject(String name) {
        return getBucket(name).getProjectId();
    }

    public GcsBucket getBucket(String name) {
        LOG.debugf("getBucket name=%s", name);
        return bucketStore.get(name)
                .map(this::withProjectDefaults)
                .orElseThrow(() -> new GcsResourceException(GcsResourceException.Failure.BUCKET_NOT_FOUND,
                        GcpException.notFound("Bucket not found: " + name)));
    }

    /** The live bucket, when it is the given generation of the name; NOT_FOUND otherwise. */
    public GcsBucket getBucket(String name, String generation) {
        requireBucketGeneration(generation);
        GcsBucket bucket = getBucket(name);
        if (!generation.equals(bucket.getGeneration())) {
            throw GcpException.notFound("Bucket not found: " + name + " generation " + generation);
        }
        return bucket;
    }

    // Buckets persisted before projectId was stored belong to the default project.
    private GcsBucket withProjectDefaults(GcsBucket bucket) {
        if (bucket.getProjectId() == null) {
            bucket.setProjectId(defaultProjectId);
        }
        return bucket;
    }

    // A configurable dual-region is a pair of regions (cloud.google.com/storage/docs/locations).
    private static void validateCustomPlacement(Map<String, Object> body) {
        if (body == null || !(body.get("customPlacementConfig") instanceof Map<?, ?> placement)) {
            return;
        }
        if (!(placement.get("dataLocations") instanceof List<?> dataLocations) || dataLocations.size() != 2) {
            throw GcpException.invalidArgument(
                    "customPlacementConfig.dataLocations must list exactly two regions for a configurable dual-region.");
        }
    }

    private static Map<String, Object> customPlacementConfig(Map<?, ?> placement) {
        Map<String, Object> config = new LinkedHashMap<>();
        if (placement.get("dataLocations") instanceof List<?> dataLocations) {
            config.put("dataLocations", dataLocations.stream()
                    .map(location -> String.valueOf(location).toUpperCase(Locale.ROOT))
                    .toList());
        }
        return config;
    }

    @SuppressWarnings("unchecked")
    public GcsBucket updateBucket(String name, Map<String, Object> patch) {
        return applyBucketUpdate(name, patch, false);
    }

    /**
     * The labels after merging {@code patch} into {@code current}: a null value removes the label, and a
     * null patch removes all of them. The bucket resource types {@code labels} as an object whose values
     * are strings, so anything else is refused.
     */
    static Map<String, String> patchLabels(Map<String, String> current, Object patch) {
        if (patch == null) {
            return null;
        }
        if (!(patch instanceof Map<?, ?> changes)) {
            throw GcpException.invalidArgument("labels must be an object with string values");
        }
        Map<String, String> labels = current == null ? new LinkedHashMap<>() : new LinkedHashMap<>(current);
        changes.forEach((key, value) -> {
            if (value == null) {
                labels.remove(String.valueOf(key));
            } else if (value instanceof String label) {
                labels.put(String.valueOf(key), label);
            } else {
                throw GcpException.invalidArgument("label value for key " + key + " must be a string");
            }
        });
        return labels.isEmpty() ? null : labels;
    }

    GcsBucket updateBucketWithResolvedFields(String name, Map<String, Object> fields) {
        return applyBucketUpdate(name, fields, true);
    }

    @SuppressWarnings("unchecked")
    private GcsBucket applyBucketUpdate(String name, Map<String, Object> patch,
            boolean resolvedFields) {
        if (bucketLifecycleService == null) {
            return applyBucketUpdateUncoordinated(name, patch, resolvedFields);
        }
        return bucketLifecycleService.updateBucket(name,
                () -> applyBucketUpdateUncoordinated(name, patch, resolvedFields));
    }

    @SuppressWarnings("unchecked")
    private GcsBucket applyBucketUpdateUncoordinated(String name, Map<String, Object> patch,
            boolean resolvedFields) {
        LOG.debugf("updateBucket name=%s", name);
        synchronized (bucketLock(name)) {
            GcsBucket bucket = getBucket(name);
            // The fields below are set on the stored bucket one by one, so a wrong type has to be
            // refused before the first of them or the update would be left half applied.
            requireBucketFieldTypes(patch);
            Map<String, Object> updatedIamConfiguration = patch.containsKey("iamConfiguration")
                    ? updateIamConfiguration(
                            bucket.getCanonicalIamConfiguration(),
                            (Map<String, Object>) patch.get("iamConfiguration"),
                            resolvedFields)
                    : null;
            if (updatedIamConfiguration != null && bucketLifecycleService != null) {
                bucketLifecycleService.validateIamConfiguration(name, updatedIamConfiguration);
            } else if (patch.containsKey("iamConfiguration") && bucketLifecycleService != null) {
                bucketLifecycleService.validateIamConfiguration(name, null);
            }
            Map<String, Object> updatedSoftDeletePolicy = patch.get("softDeletePolicy") instanceof Map<?, ?> requested
                    ? softDeletePolicy((Map<String, Object>) requested, bucket.getSoftDeletePolicy())
                    : null;
            if (patch.containsKey("labels") && resolvedFields) {
                bucket.setLabels((Map<String, String>) patch.get("labels"));
            } else if (patch.containsKey(GcsGrpcMapper.LABEL_CHANGES) && resolvedFields) {
                bucket.setLabels(patchLabels(bucket.getLabels(),
                        patch.get(GcsGrpcMapper.LABEL_CHANGES)));
            } else if (patch.containsKey("labels")) {
                bucket.setLabels(patchLabels(bucket.getLabels(), patch.get("labels")));
            }
            if (patch.containsKey("versioning")) {
                bucket.setVersioning((Map<String, Object>) patch.get("versioning"));
            }
            if (patch.containsKey("lifecycle")) {
                bucket.setLifecycle((Map<String, Object>) patch.get("lifecycle"));
            }
            if (patch.containsKey("cors")) {
                bucket.setCors((List<Map<String, Object>>) patch.get("cors"));
            }
            if (patch.containsKey("retentionPolicy")) {
                bucket.setRetentionPolicy(
                        withEffectiveTime((Map<String, Object>) patch.get("retentionPolicy")));
            }
            if (patch.containsKey("softDeletePolicy")) {
                bucket.setSoftDeletePolicy(updatedSoftDeletePolicy);
            }
            if (patch.containsKey("iamConfiguration")) {
                bucket.setIamConfiguration(updatedIamConfiguration);
            }
            if (patch.containsKey("storageClass")) {
                bucket.setStorageClass((String) patch.get("storageClass"));
            }
            if (patch.containsKey("defaultEventBasedHold")) {
                bucket.setDefaultEventBasedHold((Boolean) patch.get("defaultEventBasedHold"));
            }
            long metageneration = Long.parseLong(bucket.getMetageneration());
            bucket.setMetageneration(Long.toString(metageneration + 1));
            bucket.setUpdated(nowTimestamp());
            bucketStore.put(name, bucket);
            return bucket;
        }
    }

    /**
     * Refuses a bucket field whose JSON type does not match the Bucket schema of the storage
     * discovery document, for the fields that are stored as sent and read back with a cast.
     */
    private static void requireBucketFieldTypes(Map<String, Object> fields) {
        for (String field : PATCHED_BUCKET_OBJECT_FIELDS) {
            requireFieldType(fields, field, Map.class, "an object");
        }
        requireFieldType(fields, "storageClass", String.class, "a string");
        requireFieldType(fields, "defaultEventBasedHold", Boolean.class, "a boolean");
        requireFieldType(fields, "cors", List.class, "an array of objects");
        if (fields.get("cors") instanceof List<?> rules) {
            for (int i = 0; i < rules.size(); i++) {
                if (!(rules.get(i) instanceof Map<?, ?> rule)) {
                    throw GcpException.invalidArgument("Invalid value for field 'cors': expected an array of objects");
                }
                String prefix = "cors[" + i + "].";
                for (String field : CORS_STRING_LIST_FIELDS) {
                    requireStringList(rule.get(field), prefix + field);
                }
                requireInteger(rule.get("maxAgeSeconds"), prefix + "maxAgeSeconds",
                        Integer.MIN_VALUE, Integer.MAX_VALUE, "an integer");
            }
        }
        if (fields.get("versioning") instanceof Map<?, ?> versioning) {
            Object enabled = versioning.get("enabled");
            if (enabled != null && !(enabled instanceof Boolean)) {
                throw invalidField("versioning.enabled", "a boolean");
            }
        }
        if (fields.get("retentionPolicy") instanceof Map<?, ?> retentionPolicy) {
            // int64 is a string on the wire; a JSON number is accepted as well. The buckets resource
            // bounds it: "greater than 0 seconds and less than 3,155,760,000 seconds"
            // (https://cloud.google.com/storage/docs/json_api/v1/buckets#resource).
            requireInteger(retentionPolicy.get("retentionPeriod"), "retentionPolicy.retentionPeriod",
                    1, MAX_RETENTION_PERIOD_SECONDS - 1,
                    "an integer greater than 0 and less than " + MAX_RETENTION_PERIOD_SECONDS);
        }
    }

    private static void requireStringList(Object value, String field) {
        if (value == null) {
            return;
        }
        if (!(value instanceof List<?> items) || !items.stream().allMatch(String.class::isInstance)) {
            throw invalidField(field, "an array of strings");
        }
    }

    /**
     * Accepts a JSON integer or a decimal string, as the JSON API does for integer fields,
     * from {@code min} to {@code max} inclusive.
     */
    private static void requireInteger(Object value, String field, long min, long max, String expected) {
        if (value == null) {
            return;
        }
        long parsed;
        try {
            if (value instanceof Integer || value instanceof Long || value instanceof Short) {
                parsed = ((Number) value).longValue();
            } else if (value instanceof BigInteger big) {
                parsed = big.longValueExact();
            } else if (value instanceof String text) {
                parsed = Long.parseLong(text);
            } else {
                throw invalidField(field, expected);
            }
        } catch (NumberFormatException | ArithmeticException notAnInteger) {
            throw invalidField(field, expected);
        }
        if (parsed < min || parsed > max) {
            throw invalidField(field, expected);
        }
    }

    private static GcpException invalidField(String field, String expected) {
        return GcpException.invalidArgument("Invalid value for field '" + field + "': expected " + expected);
    }

    private Map<String, Object> updateIamConfiguration(Map<String, Object> current,
            Map<String, Object> requested, boolean replace) {
        if (requested == null) {
            validateUniformBucketLevelAccessChange(current, null);
            return null;
        }
        Map<String, Object> merged = replace
                ? new LinkedHashMap<>()
                : mutableNestedMap(current);
        Map<String, Object> sanitized = mutableNestedMap(requested);
        boolean hasBucketPolicyOnly = sanitized.containsKey("bucketPolicyOnly");
        Object bucketPolicyOnly = sanitized.remove("bucketPolicyOnly");
        if (!sanitized.containsKey("uniformBucketLevelAccess") && hasBucketPolicyOnly) {
            sanitized.put("uniformBucketLevelAccess", bucketPolicyOnly);
        }
        if (sanitized.get("uniformBucketLevelAccess") instanceof Map<?, ?> requestedAccess) {
            Map<String, Object> writableAccess = mutableNestedMap(requestedAccess);
            // GCS generates lockedTime when uniform access is enabled. Client values are output-only.
            writableAccess.remove("lockedTime");
            sanitized.put("uniformBucketLevelAccess", writableAccess);
        }
        mergeNestedMap(merged, sanitized);
        validatePublicAccessPrevention(merged);
        normalizeUniformBucketLevelAccess(current, merged);
        return merged;
    }

    private static void validatePublicAccessPrevention(Map<String, Object> iamConfiguration) {
        if (!iamConfiguration.containsKey("publicAccessPrevention")) {
            return;
        }
        Object value = iamConfiguration.get("publicAccessPrevention");
        if (!(value instanceof String prevention)
                || !("inherited".equals(prevention) || "enforced".equals(prevention))) {
            throw GcpException.invalidArgument(
                    "publicAccessPrevention must be inherited or enforced");
        }
    }

    private void normalizeUniformBucketLevelAccess(Map<String, Object> current,
            Map<String, Object> updated) {
        validateUniformBucketLevelAccessChange(current, updated);
        if (!(updated.get("uniformBucketLevelAccess") instanceof Map<?, ?> access)) {
            return;
        }
        Map<String, Object> normalized = mutableNestedMap(access);
        boolean enabled = Boolean.TRUE.equals(normalized.get("enabled"));
        boolean wasEnabled = current != null
                && current.get("uniformBucketLevelAccess") instanceof Map<?, ?> currentAccess
                && Boolean.TRUE.equals(currentAccess.get("enabled"));
        if (!enabled) {
            normalized.remove("lockedTime");
        } else if (wasEnabled
                && current.get("uniformBucketLevelAccess") instanceof Map<?, ?> currentAccess
                && currentAccess.get("lockedTime") instanceof String lockedTime) {
            normalized.put("lockedTime", lockedTime);
        } else {
            normalized.put("lockedTime", Instant.parse(nowTimestamp())
                    .plus(UNIFORM_BUCKET_LEVEL_ACCESS_LOCK_DAYS, ChronoUnit.DAYS)
                    .toString());
        }
        updated.put("uniformBucketLevelAccess", normalized);
    }

    private void validateUniformBucketLevelAccessChange(Map<String, Object> current,
            Map<String, Object> updated) {
        if (current == null
                || !(current.get("uniformBucketLevelAccess") instanceof Map<?, ?> currentAccess)
                || !Boolean.TRUE.equals(currentAccess.get("enabled"))
                || !(currentAccess.get("lockedTime") instanceof String lockedTime)) {
            return;
        }
        boolean remainsEnabled = updated != null
                && updated.get("uniformBucketLevelAccess") instanceof Map<?, ?> updatedAccess
                && Boolean.TRUE.equals(updatedAccess.get("enabled"));
        if (!remainsEnabled && !Instant.parse(lockedTime).isAfter(Instant.parse(nowTimestamp()))) {
            throw GcpException.invalidArgument(
                    "Uniform bucket-level access cannot be disabled after its locked time.");
        }
    }

    private static void mergeNestedMap(Map<String, Object> target, Map<String, Object> patch) {
        for (Map.Entry<String, Object> entry : patch.entrySet()) {
            if (entry.getValue() == null) {
                target.remove(entry.getKey());
            } else if (entry.getValue() instanceof Map<?, ?> nestedPatch
                    && target.get(entry.getKey()) instanceof Map<?, ?> nestedTarget) {
                Map<String, Object> merged = mutableNestedMap(nestedTarget);
                mergeNestedMap(merged, mutableNestedMap(nestedPatch));
                target.put(entry.getKey(), merged);
            } else {
                target.put(entry.getKey(), entry.getValue());
            }
        }
    }

    private static Map<String, Object> mutableNestedMap(Map<?, ?> source) {
        Map<String, Object> copy = new LinkedHashMap<>();
        if (source != null) {
            for (Map.Entry<?, ?> entry : source.entrySet()) {
                Object value = entry.getValue() instanceof Map<?, ?> nested
                        ? mutableNestedMap(nested)
                        : entry.getValue();
                copy.put(String.valueOf(entry.getKey()), value);
            }
        }
        return copy;
    }

    public void deleteBucket(String name) {
        LOG.debugf("deleteBucket name=%s", name);
        if (!deleteBucketIfEmpty(name)) {
            LOG.warnf("deleteBucket failed: bucket not empty name=%s", name);
            throw GcpException.alreadyExists("The bucket you tried to delete is not empty.")
                    .withReason("conflict");
        }
    }

    public boolean deleteBucketIfEmpty(String name) {
        if (bucketLifecycleService != null) {
            return bucketLifecycleService.deleteBucketIfEmpty(name,
                    policy -> deleteBucketIfEmptyUncoordinated(name, policy));
        }
        return deleteBucketIfEmptyUncoordinated(name, null);
    }

    private boolean deleteBucketIfEmptyUncoordinated(String name, StoredPolicy policy) {
        return withMultipartBucketLock(name, () -> {
            GcsBucket bucket = bucketStore.get(name).orElse(null);
            if (bucket == null) {
                LOG.warnf("deleteBucket failed: bucket not found name=%s", name);
                throw GcpException.notFound("Bucket not found: " + name);
            }
            if (hasLiveOrVersionedObjects(name)) {
                return false;
            }
            for (GcsMultipartUpload upload : multipartUploadStore.scan(key -> true)) {
                if (name.equals(upload.bucket)) {
                    multipartUploadStore.delete(upload.id);
                }
            }
            multipartUploadStore.checkpoint();
            if (isSoftDeleteEnabled(name)) {
                softDeleteBucket(bucket, policy);
            } else {
                purgeObjects(name);
                deleteBucketAcls(name);
            }
            bucketStore.delete(name);
            return true;
        });
    }

    StorageBackend<String, GcsMultipartUpload> multipartUploads() {
        return multipartUploadStore;
    }

    /**
     * Bucket deletion takes the IAM policy lock first, then shares the order
     * bucket -> multipart -> object with multipart mutations.
     * An upload cannot be created or completed across deletion of its bucket; the multipart
     * monitor also prevents checkpoints from observing another upload's parts mid-mutation.
     */
    <T> T withMultipartBucketLock(String bucket, Supplier<T> action) {
        synchronized (bucketLock(bucket)) {
            synchronized (multipartLock) {
                return action.get();
            }
        }
    }

    /** Soft-deleted objects do not keep a bucket from being deleted. */
    public boolean hasLiveOrVersionedObjects(String bucket) {
        String bucketPrefix = bucket + "\0";
        return objectMetaStore.keys().stream()
                .anyMatch(key -> key.startsWith(bucketPrefix) && !isSoftDeletedObject(key));
    }

    private void purgeObjects(String bucket) {
        String bucketPrefix = bucket + "\0";
        for (String key : List.copyOf(objectMetaStore.keys())) {
            if (key.startsWith(bucketPrefix)) {
                objectMetaStore.delete(key);
                objectDataStore.delete(key);
            }
        }
    }

    public List<GcsBucket> listBuckets(String projectId) {
        LOG.debugf("listBuckets project=%s", projectId);
        requireProject(projectId);
        List<GcsBucket> buckets = bucketStore.scan(k -> true).stream()
                .map(this::withProjectDefaults)
                .filter(b -> matchesProject(b, projectId))
                .toList();
        LOG.debugf("listBuckets project=%s count=%d", projectId, buckets.size());
        return buckets;
    }

    private static void requireProject(String projectId) {
        if (projectId == null || projectId.isBlank()) {
            throw GcpException.invalidArgument("Required parameter: project").withReason("required");
        }
    }

    private static boolean matchesProject(GcsBucket bucket, String project) {
        if (!project.isEmpty() && project.chars().allMatch(Character::isDigit)) {
            return project.equals(bucket.getProjectNumber());
        }
        return project.equals(bucket.getProjectId());
    }

    public GcsObjectMeta putObject(String bucket, String objectName, String contentType, byte[] data,
            GcsCustomerEncryption customerEncryption, String baseUrl) {
        return putObject(bucket, objectName, contentType, data, customerEncryption, null,
                GcsObjectPreconditions.NONE, baseUrl);
    }

    public GcsObjectMeta putObject(String bucket, String objectName, String contentType, byte[] data,
            GcsCustomerEncryption customerEncryption, Map<String, String> userMetadata, String baseUrl) {
        return putObject(bucket, objectName, contentType, data, customerEncryption, userMetadata,
                GcsObjectPreconditions.NONE, baseUrl);
    }

    public GcsObjectMeta putObject(String bucket, String objectName, String contentType, byte[] data,
            GcsCustomerEncryption customerEncryption, GcsObjectPreconditions preconditions, String baseUrl) {
        return putObject(bucket, objectName, contentType, data, customerEncryption, null, preconditions, baseUrl);
    }

    public GcsObjectMeta putObject(String bucket, String objectName, String contentType, byte[] data,
            GcsCustomerEncryption customerEncryption, Map<String, String> userMetadata,
            GcsObjectPreconditions preconditions, String baseUrl) {
        return putObject(bucket, objectName, contentType, data, customerEncryption, userMetadata,
                null, preconditions, baseUrl);
    }

    public GcsObjectMeta putObject(String bucket, String objectName, String contentType, byte[] data,
            GcsCustomerEncryption customerEncryption, Map<String, String> userMetadata,
            GcsObjectMeta metadataTemplate, GcsObjectPreconditions preconditions, String baseUrl) {
        return putObject(bucket, objectName, contentType, data, customerEncryption, userMetadata,
                metadataTemplate, preconditions, baseUrl, null);
    }

    public GcsObjectMeta putObject(String bucket, String objectName, String contentType, byte[] data,
            GcsCustomerEncryption customerEncryption, Map<String, String> userMetadata,
            GcsObjectMeta metadataTemplate, GcsObjectPreconditions preconditions, String baseUrl,
            Runnable requireOverwritePermission) {
        synchronized (bucketLock(bucket)) {
            synchronized (objectLock(bucket, objectName)) {
                requireOverwritePermission(bucket, objectName, requireOverwritePermission);
                checkPreconditions(bucket, objectName, preconditions);
                return putObjectLocked(bucket, objectName, contentType, data, customerEncryption,
                        userMetadata, metadataTemplate, baseUrl, null, null);
            }
        }
    }

    private void requireOverwritePermission(String bucket, String objectName,
            Runnable requireOverwritePermission) {
        if (requireOverwritePermission != null && getLiveObjectMeta(bucket, objectName).isPresent()) {
            requireOverwritePermission.run();
        }
    }

    /**
     * Writes the object under the caller's locks. An XML multipart completion passes the entity
     * tag it computed from its parts as {@code xmlMultipartEtag}. Compose passes
     * {@code compositeComponentCount}.
     */
    private GcsObjectMeta putObjectLocked(String bucket, String objectName, String contentType, byte[] data,
            GcsCustomerEncryption customerEncryption, Map<String, String> userMetadata,
            GcsObjectMeta metadataTemplate, String baseUrl, String xmlMultipartEtag, Integer compositeComponentCount) {
        LOG.debugf("putObject bucket=%s name=%s contentType=%s size=%d", bucket, objectName, contentType, data.length);
        GcsBucket b = bucketStore.get(bucket).orElse(null);
        if (b == null) {
            LOG.warnf("putObject failed: bucket not found bucket=%s", bucket);
            throw new GcsResourceException(GcsResourceException.Failure.BUCKET_NOT_FOUND,
                    GcpException.notFound("Bucket not found: " + bucket));
        }
        String key = objectKey(bucket, objectName);
        String now = nowTimestamp();
        String encodedName = urlEncode(objectName);

        GcsObjectMeta existing = getLiveObjectMeta(bucket, objectName).orElse(null);
        if (existing != null && existing.getTimeDeleted() == null) {
            checkObjectMutable(existing);
        }
        long generation = nextGeneration();
        GcsObjectMeta replaced = null;
        String replacedEventType = null;

        if (isVersioningEnabled(bucket)) {
            if (existing != null) {
                String archiveKey = key + "\0" + existing.getGeneration();
                GcsObjectMeta archived = cloneMeta(existing);
                archived.setIsLatest(false);
                archived.setTimeDeleted(now);
                objectDataStore.get(key).ifPresent(oldData -> objectDataStore.put(archiveKey, oldData));
                objectMetaStore.put(archiveKey, archived);
                replaced = archived;
                replacedEventType = "OBJECT_ARCHIVE";
            }
        } else if (existing != null) {
            // Soft delete "preserves objects and buckets that get deleted or overwritten"
            // (https://cloud.google.com/storage/docs/soft-delete), so the replaced live object is
            // retained before the new generation takes its key.
            softDelete(bucket, objectName, existing);
            replaced = cloneMeta(existing);
            replaced.setTimeDeleted(now);
            replacedEventType = "OBJECT_DELETE";
        }
        if (existing == null || existing.getGeneration() == null) {
            replaced = null;
        }

        GcsObjectMeta meta = new GcsObjectMeta();
        meta.setId(bucket + "/" + objectName + "/" + generation);
        meta.setName(objectName);
        meta.setBucket(bucket);
        meta.setGeneration(String.valueOf(generation));
        meta.setSize(String.valueOf(data.length));
        meta.setContentType(contentType != null && !contentType.isBlank() ? contentType : "application/octet-stream");
        meta.setCustomerEncryption(customerEncryption.metadata());
        if (userMetadata != null && !userMetadata.isEmpty()) {
            meta.setMetadata(new LinkedHashMap<>(userMetadata));
        }
        // Objects inherit the bucket's default storage class; an explicit class on the
        // upload overrides it via the metadata template applied below.
        meta.setStorageClass(bucketStore.get(bucket)
                .map(GcsBucket::getStorageClass)
                .filter(sc -> sc != null && !sc.isBlank())
                .orElse("STANDARD"));
        applyInitialObjectMetadata(meta, metadataTemplate);
        meta.setTimeCreated(now);
        meta.setUpdated(now);
        meta.setSelfLink(baseUrl + "/storage/v1/b/" + bucket + "/o/" + encodedName);
        meta.setMediaLink(baseUrl + "/storage/v1/b/" + bucket + "/o/" + encodedName
                + "?alt=media&generation=" + generation);
        meta.setIsLatest(true);
        String crc32c = computeCrc32c(data);
        meta.setCrc32c(crc32c);
        if (xmlMultipartEtag != null) {
            meta.setEtag(xmlMultipartEtag);
        } else {
            String md5 = computeMd5(data);
            meta.setMd5Hash(md5);
            meta.setEtag(md5);
        }
        if (compositeComponentCount != null) {
            meta.setComponentCount(compositeComponentCount);
            meta.setMd5Hash(null);
        }

        String retentionExpiry = computeRetentionExpiry(bucket, now);
        if (retentionExpiry != null) {
            meta.setRetentionExpirationTime(retentionExpiry);
        }
        if (Boolean.TRUE.equals(b.getDefaultEventBasedHold())
                && (metadataTemplate == null || metadataTemplate.getEventBasedHold() == null)) {
            meta.setEventBasedHold(true);
        }

        inheritDefaultObjectAcl(bucket, objectName, meta.getGeneration());
        objectDataStore.put(key, data);
        objectMetaStore.put(key, meta);
        if (existing != null) {
            releaseObjectAcl(bucket, objectName, existing.getGeneration());
        }
        // "Replacing an existing object with a new one of the same name triggers two separate
        // events: OBJECT_FINALIZE for the new version of the object and either OBJECT_ARCHIVE or
        // OBJECT_DELETE for the replaced object"
        // (https://cloud.google.com/storage/docs/pubsub-notifications#replacing_objects).
        if (replaced != null) {
            publishObjectFinalized(bucket, objectName, meta,
                    Map.of("overwroteGeneration", replaced.getGeneration()));
            publishNotificationEvent(bucket, objectName, replaced, replacedEventType,
                    Map.of("overwrittenByGeneration", meta.getGeneration()));
        } else {
            publishObjectFinalized(bucket, objectName, meta, Map.of());
        }
        return meta;
    }

    private void publishObjectFinalized(String bucket, String objectName, GcsObjectMeta meta,
            Map<String, String> extraAttributes) {
        publishNotificationEvent(bucket, objectName, meta, "OBJECT_FINALIZE", extraAttributes);
        if (eventarcServiceInstance != null && eventarcServiceInstance.isResolvable()) {
            try {
                eventarcServiceInstance.get().onGcsEvent(bucket, objectName, meta, "google.cloud.storage.object.v1.finalized");
            } catch (Exception e) {
                LOG.warnf(e, "Eventarc GCS object finalize event dispatch failed bucket=%s object=%s", bucket, objectName);
            }
        }
    }

    private static void applyInitialObjectMetadata(GcsObjectMeta target, GcsObjectMeta template) {
        if (template == null) {
            return;
        }
        if (template.getStorageClass() != null && !template.getStorageClass().isBlank()) {
            target.setStorageClass(template.getStorageClass());
        }
        target.setContentDisposition(template.getContentDisposition());
        target.setContentEncoding(template.getContentEncoding());
        target.setContentLanguage(template.getContentLanguage());
        target.setCacheControl(template.getCacheControl());
        target.setTemporaryHold(template.getTemporaryHold());
        if (template.getEventBasedHold() != null) {
            target.setEventBasedHold(template.getEventBasedHold());
        }
        if (template.getCustomTime() != null) {
            target.setCustomTime(template.getCustomTime());
        }
    }

    public GcsObjectMeta putObject(String bucket, String objectName, String contentType, byte[] data, String baseUrl) {
        return putObject(bucket, objectName, contentType, data, GcsCustomerEncryption.none(), baseUrl);
    }

    public GcsObjectMeta putObject(String bucket, String objectName, String contentType, byte[] data,
            GcsObjectPreconditions preconditions, String baseUrl, Runnable requireOverwritePermission) {
        return putObject(bucket, objectName, contentType, data, GcsCustomerEncryption.none(), null,
                null, preconditions, baseUrl, requireOverwritePermission);
    }

    public GcsObjectMeta putXmlMultipartObject(String bucket, String objectName, String contentType,
            byte[] data, String etag, Map<String, String> metadata, String baseUrl,
            Runnable requireOverwritePermission) {
        Objects.requireNonNull(etag, "etag");
        synchronized (bucketLock(bucket)) {
            synchronized (objectLock(bucket, objectName)) {
                requireOverwritePermission(bucket, objectName, requireOverwritePermission);
                checkPreconditions(bucket, objectName, GcsObjectPreconditions.NONE);
                GcsObjectMeta result = putObjectLocked(bucket, objectName, contentType, data,
                        GcsCustomerEncryption.none(), metadata, null, baseUrl, etag, null);
                objectDataStore.checkpoint();
                objectMetaStore.checkpoint();
                return result;
            }
        }
    }

    private GcpException objectNotFound(String bucket, String message) {
        GcsResourceException.Failure failure = bucketStore.get(bucket).isEmpty()
                ? GcsResourceException.Failure.BUCKET_NOT_FOUND : GcsResourceException.Failure.OBJECT_NOT_FOUND;
        return new GcsResourceException(failure, GcpException.notFound(message));
    }

    /** Deletes an addressed object, reporting the missing resource under the existing mutation locks. */
    public void deleteObjectOrThrow(String bucket, String objectName, String generation) {
        synchronized (bucketLock(bucket)) {
            synchronized (objectLock(bucket, objectName)) {
                getBucket(bucket);
                if (generation != null && !generation.isBlank()) {
                    deleteObjectVersionLocked(bucket, objectName, generation, GcsObjectPreconditions.NONE);
                } else if (!deleteObjectLocked(bucket, objectName)) {
                    throw objectNotFound(bucket, "Object not found: " + objectName);
                }
            }
        }
    }

    public GcsObjectMeta getObjectMeta(String bucket, String objectName) {
        LOG.debugf("getObjectMeta bucket=%s name=%s", bucket, objectName);
        GcsObjectMeta meta = getLiveObjectMeta(bucket, objectName)
                .orElseThrow(() -> objectNotFound(bucket, "Object not found: " + objectName));
        return meta;
    }

    public GcsObjectMeta getObjectMeta(String bucket, String objectName, String generation) {
        LOG.debugf("getObjectMeta bucket=%s name=%s generation=%s", bucket, objectName, generation);
        String liveKey = objectKey(bucket, objectName);
        GcsObjectMeta live = objectMetaStore.get(liveKey).orElse(null);
        if (live != null && generation.equals(live.getGeneration())) {
            if (!isReadableLiveObject(liveKey, live)) {
                throw objectNotFound(bucket, "Object not found: " + objectName);
            }
            return live;
        }
        String archiveKey = liveKey + "\0" + generation;
        return objectMetaStore.get(archiveKey)
                .orElseThrow(() -> objectNotFound(bucket,
                        "Object version not found: " + objectName + "@" + generation));
    }

    public byte[] getObjectData(String bucket, String objectName, GcsCustomerEncryption customerEncryption) {
        LOG.debugf("getObjectData bucket=%s name=%s", bucket, objectName);
        String key = objectKey(bucket, objectName);
        GcsObjectMeta meta = getLiveObjectMeta(bucket, objectName)
                .orElseThrow(() -> objectNotFound(bucket, "Object not found: " + objectName));
        checkCustomerEncryption(meta, customerEncryption);
        byte[] data = objectDataStore.get(key).orElse(null);
        if (data == null) {
            LOG.warnf("getObjectData failed: object not found bucket=%s name=%s", bucket, objectName);
            throw objectNotFound(bucket, "Object not found: " + objectName);
        }
        return data;
    }

    public byte[] getObjectData(String bucket, String objectName) {
        return getObjectData(bucket, objectName, GcsCustomerEncryption.none());
    }

    public byte[] getObjectData(String bucket, String objectName, String generation,
            GcsCustomerEncryption customerEncryption) {
        LOG.debugf("getObjectData bucket=%s name=%s generation=%s", bucket, objectName, generation);
        String liveKey = objectKey(bucket, objectName);
        GcsObjectMeta live = objectMetaStore.get(liveKey).orElse(null);
        if (live != null && generation.equals(live.getGeneration())) {
            if (!isReadableLiveObject(liveKey, live)) {
                throw objectNotFound(bucket, "Object not found: " + objectName);
            }
            checkCustomerEncryption(live, customerEncryption);
            byte[] data = objectDataStore.get(liveKey).orElse(null);
            if (data != null) {
                return data;
            }
        }
        String archiveKey = liveKey + "\0" + generation;
        checkCustomerEncryption(objectMetaStore.get(archiveKey).orElse(null), customerEncryption);
        byte[] data = objectDataStore.get(archiveKey).orElse(null);
        if (data == null) {
            throw objectNotFound(bucket, "Object version not found: " + objectName + "@" + generation);
        }
        return data;
    }

    public GcsObjectDownload getObjectForDownload(String bucket, String objectName, String generation,
            GcsCustomerEncryption customerEncryption) {
        // Every mutation path holds this lock, so metadata and bytes resolved
        // under it always come from the same generation.
        synchronized (objectLock(bucket, objectName)) {
            if (generation != null) {
                return new GcsObjectDownload(getObjectMeta(bucket, objectName, generation),
                        getObjectData(bucket, objectName, generation, customerEncryption));
            }
            GcsObjectMeta meta = getObjectMeta(bucket, objectName);
            return new GcsObjectDownload(meta,
                    getObjectData(bucket, objectName, meta.getGeneration(), customerEncryption));
        }
    }

    private static void checkCustomerEncryption(GcsObjectMeta meta, GcsCustomerEncryption customerEncryption) {
        if (meta == null || meta.getCustomerEncryption() == null) {
            return;
        }
        String expected = meta.getCustomerEncryption().get("keySha256");
        if (!expected.equals(customerEncryption.keySha256())) {
            throw new GcsResourceException(customerEncryption.keySha256() == null
                    ? GcsResourceException.Failure.ENCRYPTION_KEY_MISSING
                    : GcsResourceException.Failure.ENCRYPTION_KEY_INCORRECT,
                    GcpException.permissionDenied("Missing or invalid customer-supplied encryption key"));
        }
    }

    public boolean deleteObject(String bucket, String objectName) {
        return deleteObject(bucket, objectName, GcsObjectPreconditions.NONE);
    }

    public boolean deleteObject(String bucket, String objectName, GcsObjectPreconditions preconditions) {
        synchronized (bucketLock(bucket)) {
            synchronized (objectLock(bucket, objectName)) {
                checkPreconditions(bucket, objectName, preconditions);
                return deleteObjectLocked(bucket, objectName);
            }
        }
    }

    private boolean deleteObjectLocked(String bucket, String objectName) {
        return deleteObjectLocked(bucket, objectName, true);
    }

    /**
     * Deletes the live object. {@code retainSoftDeleted} is false for an {@code objects.move}
     * source, which GCS deletes without soft delete: "Soft delete retention period is not applied"
     * (https://cloud.google.com/storage/docs/json_api/v1/objects/move).
     */
    private boolean deleteObjectLocked(String bucket, String objectName, boolean retainSoftDeleted) {
        LOG.debugf("deleteObject bucket=%s name=%s", bucket, objectName);
        RemovedLiveObject removed = removeLiveObjectLocked(bucket, objectName, retainSoftDeleted);
        if (removed == null) {
            LOG.debugf("deleteObject: object metadata not found bucket=%s name=%s", bucket, objectName);
            return false;
        }
        publishLiveObjectRemoved(bucket, objectName, removed, Map.of());
        return true;
    }

    /**
     * The live object a delete removed: {@code eventMeta} and {@code eventType} describe the
     * OBJECT_ARCHIVE or OBJECT_DELETE notification, {@code removed} is the live record as it was.
     */
    private record RemovedLiveObject(GcsObjectMeta eventMeta, String eventType, GcsObjectMeta removed) {
    }

    private RemovedLiveObject removeLiveObjectLocked(String bucket, String objectName, boolean retainSoftDeleted) {
        String key = objectKey(bucket, objectName);
        GcsObjectMeta live = getLiveObjectMeta(bucket, objectName).orElse(null);
        if (live == null) {
            return null;
        }
        if (live.getTimeDeleted() == null) {
            checkObjectMutable(live);
        }
        GcsObjectMeta eventMeta = cloneMeta(live);
        if (eventMeta.getTimeDeleted() == null) {
            eventMeta.setTimeDeleted(nowTimestamp());
        }
        // OBJECT_DELETE "does not include objects that become noncurrent (see OBJECT_ARCHIVE)"
        // (https://cloud.google.com/storage/docs/pubsub-notifications#events).
        String eventType = "OBJECT_DELETE";
        if (isVersioningEnabled(bucket)) {
            String archiveKey = key + "\0" + live.getGeneration();
            GcsObjectMeta archived = cloneMeta(live);
            archived.setIsLatest(false);
            if (archived.getTimeDeleted() == null) {
                archived.setTimeDeleted(eventMeta.getTimeDeleted());
            }
            objectDataStore.get(key).ifPresent(oldData -> objectDataStore.put(archiveKey, oldData));
            objectMetaStore.put(archiveKey, archived);
            eventMeta = archived;
            eventType = "OBJECT_ARCHIVE";
        } else if (retainSoftDeleted) {
            // Only an unversioned bucket soft-deletes here. With versioning, "The live version
            // becomes a noncurrent version and keeps the same generation number"
            // (https://cloud.google.com/storage/docs/object-versioning), and soft delete applies
            // when that noncurrent version is deleted, in deleteObjectVersionLocked.
            softDelete(bucket, objectName, live);
        }
        objectMetaStore.delete(key);
        objectDataStore.delete(key);
        releaseObjectAcl(bucket, objectName, live.getGeneration());
        return new RemovedLiveObject(eventMeta, eventType, live);
    }

    private void publishLiveObjectRemoved(String bucket, String objectName, RemovedLiveObject removed,
            Map<String, String> extraAttributes) {
        publishNotificationEvent(bucket, objectName, removed.eventMeta(), removed.eventType(), extraAttributes);
        if (eventarcServiceInstance != null && eventarcServiceInstance.isResolvable()) {
            try {
                eventarcServiceInstance.get().onGcsEvent(bucket, objectName, removed.removed(),
                        "google.cloud.storage.object.v1.deleted");
            } catch (Exception e) {
                LOG.warnf(e, "Eventarc GCS object delete event dispatch failed bucket=%s object=%s", bucket, objectName);
            }
        }
    }

    private static final int MAX_COMPOSE_SOURCES = 32;
    private static final List<String> REPLACED_ON_UPDATE = List.of("contentType", "contentDisposition",
            "contentEncoding", "contentLanguage", "cacheControl", "metadata");
    private static final List<String> PATCHED_STRING_FIELDS = List.of("contentType", "contentDisposition",
            "contentEncoding", "contentLanguage", "cacheControl", "customTime");

    private static final List<String> PATCHED_BUCKET_OBJECT_FIELDS = List.of("versioning", "lifecycle",
            "retentionPolicy", "softDeletePolicy", "iamConfiguration");

    private static final List<String> CORS_STRING_LIST_FIELDS = List.of("origin", "method", "responseHeader");

    /** The exclusive upper bound of a bucket retention period: 100 years of 365.25 days. */
    private static final long MAX_RETENTION_PERIOD_SECONDS = 3_155_760_000L;

    // ── Soft delete ──────────────────────────────────────────────────────────
    //
    // With a softDeletePolicy on the bucket, a deleted object is retained under a separate key
    // namespace instead of vanishing: it disappears from live listings, shows up under
    // ?softDeleted=true, and can be restored by generation until its hardDeleteTime. New buckets
    // get the seven-day policy real GCS applies, and GcsSoftDeleteReaper purges expired objects.

    private static final String SOFT_DELETE_MARKER = "\0softDeleted\0";
    private static final long DEFAULT_SOFT_DELETE_RETENTION_SECONDS = 604_800L;
    private static final long MIN_SOFT_DELETE_RETENTION_SECONDS = 259_200L;
    private static final long MAX_SOFT_DELETE_RETENTION_SECONDS = 7_776_000L;

    private void migrateLegacyObjectKeys() {
        List<String> pending = new ArrayList<>();
        for (String storeKey : objectMetaStore.keys()) {
            GcsObjectMeta meta = objectMetaStore.get(storeKey).orElse(null);
            if (legacyMigrationTarget(storeKey, meta) != null) {
                pending.add(storeKey);
            }
        }

        int migrated = 0;
        boolean progressed;
        do {
            progressed = false;
            for (Iterator<String> iterator = pending.iterator(); iterator.hasNext();) {
                String legacyKey = iterator.next();
                GcsObjectMeta meta = objectMetaStore.get(legacyKey).orElse(null);
                String targetKey = legacyMigrationTarget(legacyKey, meta);
                if (targetKey == null) {
                    iterator.remove();
                    continue;
                }
                GcsObjectMeta targetMeta = objectMetaStore.get(targetKey).orElse(null);
                boolean matchingTarget = targetMeta != null && sameObjectGeneration(meta, targetMeta);
                if (targetMeta != null && !matchingTarget) {
                    continue;
                }
                Optional<byte[]> legacyData = objectDataStore.get(legacyKey);
                Optional<byte[]> targetData = objectDataStore.get(targetKey);
                if (targetData.isPresent()
                        && (legacyData.isPresent() && !Arrays.equals(legacyData.get(), targetData.get())
                                || legacyData.isEmpty() && !matchingTarget)) {
                    continue;
                }
                if (targetData.isEmpty()) {
                    legacyData.ifPresent(data -> objectDataStore.put(targetKey, data));
                }
                if (targetMeta == null) {
                    objectMetaStore.put(targetKey, meta);
                }
                objectDataStore.delete(legacyKey);
                objectMetaStore.delete(legacyKey);
                iterator.remove();
                migrated++;
                progressed = true;
            }
        } while (progressed && !pending.isEmpty());

        for (String legacyKey : pending) {
            GcsObjectMeta meta = objectMetaStore.get(legacyKey).orElse(null);
            if (meta != null) {
                LOG.warnf("Cannot migrate legacy GCS object key because target is occupied"
                                + " bucket=%s name=%s generation=%s",
                        meta.getBucket(), meta.getName(), meta.getGeneration());
            }
        }
        if (migrated > 0) {
            objectDataStore.checkpoint();
            objectMetaStore.checkpoint();
            LOG.infof("Migrated %d legacy GCS object storage keys", migrated);
        }
    }

    /**
     * Object ACLs used to be stored one entry per key, {@code oacl:<bucket>\0<name>:<entity>}, with
     * no generation. Each such entry joins the ACL record of its object's live generation, read from
     * the entry's own bucket, object and entity fields because the old key cannot be split reliably;
     * an entry whose object is gone is dropped. The record is written before the old entry is
     * deleted, so a stop in between leaves the old entry to migrate again, and merging it a second
     * time changes nothing.
     */
    private void migrateLegacyObjectAcls() {
        int migrated = 0;
        for (String aclKey : List.copyOf(aclStore.keys())) {
            if (!aclKey.startsWith("oacl:")) {
                continue;
            }
            StoredAcl legacy = aclStore.get(aclKey).orElse(null);
            if (legacy == null || legacy.getEntries() != null) {
                continue;
            }
            if (legacy.getBucket() != null && legacy.getObject() != null && legacy.getEntity() != null) {
                objectMetaStore.get(objectKey(legacy.getBucket(), legacy.getObject()))
                        .filter(live -> live.getTimeDeleted() == null && live.getGeneration() != null)
                        .ifPresent(live -> {
                            List<StoredAcl> entries = objectAclEntries(
                                    legacy.getBucket(), legacy.getObject(), live.getGeneration());
                            withEntry(entries, buildObjectAcl(legacy.getBucket(), legacy.getObject(),
                                    live.getGeneration(), legacy.getEntity(), legacy.getRole()));
                            putObjectAclEntries(legacy.getBucket(), legacy.getObject(), live.getGeneration(),
                                    entries);
                        });
            }
            aclStore.delete(aclKey);
            migrated++;
        }
        if (migrated > 0) {
            aclStore.checkpoint();
            LOG.infof("Migrated %d legacy GCS object ACL entries", migrated);
        }
    }

    /**
     * Drops the ACLs of buckets that no longer exist, left by a stop between deleting a bucket and
     * its ACLs, so a bucket created again under that name starts with only its seeded default.
     */
    private void dropAclsOfMissingBuckets() {
        int dropped = 0;
        for (String aclKey : List.copyOf(aclStore.keys())) {
            String bucket = aclKeyBucket(aclKey);
            if (bucket != null && bucketStore.get(bucket).isEmpty()
                    && softDeletedBucketStore.get(bucket).isEmpty()) {
                aclStore.delete(aclKey);
                dropped++;
            }
        }
        if (dropped > 0) {
            aclStore.checkpoint();
            LOG.infof("Dropped %d GCS ACL entries of deleted buckets", dropped);
        }
    }

    private static String aclKeyBucket(String aclKey) {
        int end;
        if (aclKey.startsWith("oacl:")) {
            end = aclKey.indexOf('\0', 5);
        } else if (aclKey.startsWith("bacl:") || aclKey.startsWith("dacl:")) {
            end = aclKey.indexOf(':', 5);
        } else {
            return null;
        }
        return end < 0 ? null : aclKey.substring(5, end);
    }

    private static String legacyMigrationTarget(String storeKey, GcsObjectMeta meta) {
        if (meta == null || meta.getBucket() == null || meta.getName() == null
                || meta.getName().indexOf('\0') < 0) {
            return null;
        }
        String legacyLiveKey = legacyObjectKey(meta.getBucket(), meta.getName());
        if (storeKey.equals(legacyLiveKey)) {
            return objectKey(meta.getBucket(), meta.getName());
        }
        if (meta.getGeneration() == null) {
            return null;
        }
        if (meta.getSoftDeleteTime() != null
                && storeKey.equals(legacyLiveKey + SOFT_DELETE_MARKER + meta.getGeneration())) {
            return objectKey(meta.getBucket(), meta.getName())
                    + SOFT_DELETE_MARKER + meta.getGeneration();
        }
        if (storeKey.equals(legacyLiveKey + "\0" + meta.getGeneration())) {
            return objectKey(meta.getBucket(), meta.getName()) + "\0" + meta.getGeneration();
        }
        return null;
    }

    private static boolean sameObjectGeneration(GcsObjectMeta left, GcsObjectMeta right) {
        return java.util.Objects.equals(left.getBucket(), right.getBucket())
                && java.util.Objects.equals(left.getName(), right.getName())
                && java.util.Objects.equals(left.getGeneration(), right.getGeneration());
    }

    private String softDeleteKey(String bucket, String objectName, String generation) {
        return objectKey(bucket, objectName) + SOFT_DELETE_MARKER + generation;
    }

    private boolean isSoftDeletedObject(String storeKey) {
        return objectMetaStore.get(storeKey)
                .filter(meta -> meta.getBucket() != null && meta.getName() != null
                        && meta.getGeneration() != null && meta.getSoftDeleteTime() != null)
                .map(meta -> storeKey.equals(softDeleteKey(
                        meta.getBucket(), meta.getName(), meta.getGeneration())))
                .orElse(false);
    }

    private static boolean isLiveObjectKey(String storeKey, GcsObjectMeta meta) {
        return meta.getBucket() != null && meta.getName() != null
                && storeKey.equals(objectKey(meta.getBucket(), meta.getName()));
    }

    private static boolean isVersionedObjectKey(String storeKey, GcsObjectMeta meta) {
        return meta.getBucket() != null && meta.getName() != null && meta.getGeneration() != null
                && storeKey.equals(
                        objectKey(meta.getBucket(), meta.getName()) + "\0" + meta.getGeneration());
    }

    public boolean isSoftDeleteEnabled(String bucket) {
        return softDeleteRetentionSeconds(bucket) > 0;
    }

    private long softDeleteRetentionSeconds(String bucket) {
        return retentionSeconds(bucketStore.get(bucket).map(GcsBucket::getSoftDeletePolicy).orElse(null));
    }

    private static long retentionSeconds(Map<String, Object> policy) {
        Object duration = policy == null ? null : policy.get("retentionDurationSeconds");
        try {
            return duration == null ? 0L : Long.parseLong(String.valueOf(duration));
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    /**
     * The stored form of a requested soft delete policy. A bucket created without one gets the
     * seven-day default, {@code 0} disables soft delete, and other values must fall between 3 and
     * 90 days. {@code effectiveTime} is server-determined and moves forward when the retention
     * grows, per the storage/v1 Bucket resource.
     */
    private static Map<String, Object> softDeletePolicy(Map<String, Object> requested, Map<String, Object> current) {
        Object duration = requested.get("retentionDurationSeconds");
        long retention;
        if (duration == null) {
            retention = current != null ? retentionSeconds(current) : DEFAULT_SOFT_DELETE_RETENTION_SECONDS;
        } else {
            try {
                retention = Long.parseLong(String.valueOf(duration));
            } catch (NumberFormatException e) {
                throw invalidSoftDeleteRetention(duration);
            }
        }
        if (retention != 0
                && (retention < MIN_SOFT_DELETE_RETENTION_SECONDS || retention > MAX_SOFT_DELETE_RETENTION_SECONDS)) {
            throw invalidSoftDeleteRetention(duration);
        }
        Map<String, Object> policy = new LinkedHashMap<>();
        policy.put("retentionDurationSeconds", Long.toString(retention));
        if (retention > 0) {
            Object effectiveTime = current == null ? null : current.get("effectiveTime");
            policy.put("effectiveTime", effectiveTime == null || retention > retentionSeconds(current)
                    ? nowTimestamp() : effectiveTime);
        }
        return policy;
    }

    private static GcpException invalidSoftDeleteRetention(Object duration) {
        return GcpException.invalidArgument("Invalid softDeletePolicy.retentionDurationSeconds: " + duration
                + ". It must be 0, which disables soft delete, or between 259200 (3 days) and 7776000 (90 days).")
                .withReason("invalid");
    }

    private static boolean isPastHardDeleteTime(GcsObjectMeta meta, Instant now) {
        return isPast(meta.getHardDeleteTime(), now);
    }

    private static boolean isPastHardDeleteTime(GcsBucket bucket, Instant now) {
        return isPast(bucket.getHardDeleteTime(), now);
    }

    private static boolean isPast(String hardDeleteTime, Instant now) {
        return parseHardDeleteTime(hardDeleteTime).map(time -> !time.isAfter(now)).orElse(false);
    }

    private static Optional<Instant> parseHardDeleteTime(String hardDeleteTime) {
        if (hardDeleteTime == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(Instant.parse(hardDeleteTime));
        } catch (DateTimeParseException e) {
            LOG.warnf("Keeping soft-deleted resource with unparseable hardDeleteTime=%s", hardDeleteTime);
            return Optional.empty();
        }
    }

    /**
     * Permanently deletes soft-deleted objects whose {@code hardDeleteTime} has passed. Each one is
     * rechecked under the bucket then object locks that restore and bucket deletion also take, so
     * a generation restored or purged meanwhile is left alone.
     */
    int purgeExpiredSoftDeletedObjects(Instant now) {
        int purged = 0;
        for (String storeKey : List.copyOf(objectMetaStore.keys())) {
            GcsObjectMeta candidate = objectMetaStore.get(storeKey).orElse(null);
            if (candidate == null || !isPastHardDeleteTime(candidate, now) || !isSoftDeletedObject(storeKey)) {
                continue;
            }
            synchronized (bucketLock(candidate.getBucket())) {
                synchronized (objectLock(candidate.getBucket(), candidate.getName())) {
                    GcsObjectMeta meta = objectMetaStore.get(storeKey).orElse(null);
                    if (meta != null && isPastHardDeleteTime(meta, now) && isSoftDeletedObject(storeKey)) {
                        objectMetaStore.delete(storeKey);
                        objectDataStore.delete(storeKey);
                        releaseObjectAcl(meta.getBucket(), meta.getName(), meta.getGeneration());
                        purged++;
                    }
                }
            }
        }
        if (purged > 0) {
            objectDataStore.checkpoint();
            objectMetaStore.checkpoint();
            LOG.debugf("Purged %d soft-deleted object(s) past their hardDeleteTime", purged);
        }
        return purged;
    }

    // ── Bucket soft delete ───────────────────────────────────────────────────
    //
    // "When soft delete is enabled on a bucket, deleting the bucket or the objects within the bucket
    // causes the resources to enter a soft-deleted state" (https://cloud.google.com/storage/docs/soft-delete).
    // The name is free for a new bucket meanwhile, so everything stored under the bucket's name (its
    // objects and ACLs) moves under name#generation, the key of its soft-deleted record. No bucket
    // name contains '#', so neither a live bucket nor another generation can reach that state.

    private static String softDeletedBucketKey(String name, String generation) {
        return name + "#" + generation;
    }

    /** Runs under the bucket and multipart locks, on a bucket with only soft-deleted objects left. */
    private void softDeleteBucket(GcsBucket live, StoredPolicy policy) {
        String name = live.getName();
        if (live.getGeneration() == null) {
            // Saved before buckets had a generation. Storing it first keeps a repeated delete, after a
            // stop halfway through this one, on the same soft-deleted key.
            live.setGeneration(String.valueOf(nextGeneration()));
            bucketStore.put(name, live);
            bucketStore.checkpoint();
        }
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        // "The hard delete time is at least as long as the latest hard delete time of the bucket's
        // objects" (https://cloud.google.com/storage/docs/use-soft-deleted-buckets).
        Instant hardDeleteTime = listSoftDeletedObjects(name, null).stream()
                .flatMap(meta -> parseHardDeleteTime(meta.getHardDeleteTime()).stream())
                .reduce(now.plusSeconds(softDeleteRetentionSeconds(name)),
                        (latest, candidate) -> candidate.isAfter(latest) ? candidate : latest);
        // A copy, so an upload session opened before the delete does not match the bucket once restored.
        GcsBucket deleted = copyBucket(withProjectDefaults(live));
        deleted.setSoftDeleteTime(now.toString());
        deleted.setHardDeleteTime(hardDeleteTime.toString());
        String key = softDeletedBucketKey(name, live.getGeneration());
        softDeletedBucketStore.put(key, new SoftDeletedBucket(deleted, policy));
        softDeletedBucketStore.checkpoint();
        moveBucketObjects(name, key);
        moveBucketAcls(name, name, key);
        LOG.debugf("softDeleteBucket name=%s generation=%s hardDeleteTime=%s",
                name, live.getGeneration(), hardDeleteTime);
    }

    private static GcsBucket copyBucket(GcsBucket bucket) {
        return MAPPER.convertValue(bucket, GcsBucket.class);
    }

    private void moveBucketObjects(String from, String to) {
        String prefix = from + "\0";
        boolean moved = false;
        for (String key : List.copyOf(objectMetaStore.keys())) {
            if (!key.startsWith(prefix)) {
                continue;
            }
            String target = to + key.substring(from.length());
            objectDataStore.get(key).ifPresent(data -> objectDataStore.put(target, data));
            objectMetaStore.get(key).ifPresent(meta -> objectMetaStore.put(target, meta));
            objectMetaStore.delete(key);
            objectDataStore.delete(key);
            moved = true;
        }
        if (moved) {
            objectDataStore.checkpoint();
            objectMetaStore.checkpoint();
        }
    }

    /** Moves every ACL between a live bucket and its soft-deleted key, refreshing the live bucket's cached default. */
    private void moveBucketAcls(String liveBucket, String from, String to) {
        defaultObjectAcls.compute(liveBucket, (name, stale) -> {
            Map<String, String> prefixes = Map.of(
                    objectAclBucketPrefix(from), objectAclBucketPrefix(to),
                    bucketAclPrefix(from), bucketAclPrefix(to),
                    defaultAclPrefix(from), defaultAclPrefix(to));
            for (String key : List.copyOf(aclStore.keys())) {
                prefixes.forEach((source, target) -> {
                    if (key.startsWith(source)) {
                        aclStore.get(key).ifPresent(acl ->
                                aclStore.put(target + key.substring(source.length()), acl));
                        aclStore.delete(key);
                    }
                });
            }
            return List.copyOf(aclStore.scan(key -> key.startsWith(defaultAclPrefix(name))));
        });
        aclStore.checkpoint();
    }

    /** A project's soft-deleted buckets, "in order of bucket name and generation number" (storage v1 buckets.list). */
    public List<GcsBucket> listSoftDeletedBuckets(String projectId) {
        requireProject(projectId);
        Instant now = Instant.now();
        return softDeletedBucketStore.scan(key -> true).stream()
                .map(SoftDeletedBucket::getBucket)
                .filter(bucket -> !isPastHardDeleteTime(bucket, now))
                .filter(bucket -> matchesProject(bucket, projectId))
                .sorted(Comparator.comparing(GcsBucket::getName)
                        .thenComparingLong(bucket -> Long.parseLong(bucket.getGeneration())))
                .toList();
    }

    public GcsBucket getSoftDeletedBucket(String name, String generation) {
        return requireSoftDeletedBucket(name, generation).getBucket();
    }

    private SoftDeletedBucket requireSoftDeletedBucket(String name, String generation) {
        requireBucketGeneration(generation);
        Instant now = Instant.now();
        return softDeletedBucketStore.get(softDeletedBucketKey(name, generation))
                .filter(deleted -> !isPastHardDeleteTime(deleted.getBucket(), now))
                .orElseThrow(() -> new GcsResourceException(GcsResourceException.Failure.BUCKET_NOT_FOUND,
                        GcpException.notFound("Soft-deleted bucket not found: " + name + " generation " + generation)));
    }

    private static void requireBucketGeneration(String generation) {
        if (generation == null || generation.isBlank()) {
            throw GcpException.invalidArgument("Required parameter: generation").withReason("required");
        }
        requireInteger(generation, "generation", Long.MIN_VALUE, Long.MAX_VALUE, "an integer");
    }

    /**
     * Makes a soft-deleted generation live again with its metadata, ACLs and IAM policy. "No objects
     * are restored" (https://cloud.google.com/storage/docs/json_api/v1/buckets/restore): they stay
     * soft-deleted, and objects.restore reaches them again. The generation does not change.
     */
    public GcsBucket restoreBucket(String name, String generation) {
        if (bucketLifecycleService == null) {
            return restoreBucketUncoordinated(name, generation, policy -> { });
        }
        return bucketLifecycleService.restoreBucket(name,
                establishPolicy -> restoreBucketUncoordinated(name, generation, establishPolicy));
    }

    private GcsBucket restoreBucketUncoordinated(String name, String generation,
            Consumer<StoredPolicy> establishPolicy) {
        synchronized (bucketLock(name)) {
            // Read under the locks: a bucket restored and deleted again has a new record, with the
            // policy it had then, under the same key.
            SoftDeletedBucket record = requireSoftDeletedBucket(name, generation);
            GcsBucket deleted = record.getBucket();
            if (bucketStore.get(name).isPresent()) {
                throw GcpException.alreadyExists("Bucket " + name
                        + " cannot be restored because a live bucket with the same name exists.")
                        .withReason("conflict");
            }
            establishPolicy.accept(record.getIamPolicy());
            String key = softDeletedBucketKey(name, generation);
            // A copy, so a reader holding the soft-deleted record does not see it change.
            GcsBucket restored = copyBucket(deleted);
            restored.setSoftDeleteTime(null);
            restored.setHardDeleteTime(null);
            moveBucketObjects(key, name);
            moveBucketAcls(name, key, name);
            bucketStore.put(name, restored);
            bucketStore.checkpoint();
            softDeletedBucketStore.delete(key);
            softDeletedBucketStore.checkpoint();
            LOG.debugf("restoreBucket name=%s generation=%s", name, generation);
            return restored;
        }
    }

    /**
     * Permanently deletes soft-deleted buckets whose {@code hardDeleteTime} has passed, with their
     * objects and ACLs, rechecking each under the bucket lock that restore also takes.
     */
    int purgeExpiredSoftDeletedBuckets(Instant now) {
        int purged = 0;
        for (String key : List.copyOf(softDeletedBucketStore.keys())) {
            GcsBucket candidate = softDeletedBucketStore.get(key).map(SoftDeletedBucket::getBucket).orElse(null);
            if (candidate == null || !isPastHardDeleteTime(candidate, now)) {
                continue;
            }
            synchronized (bucketLock(candidate.getName())) {
                if (softDeletedBucketStore.get(key).isPresent()) {
                    purgeObjects(key);
                    deleteBucketAcls(key);
                    defaultObjectAcls.remove(key);
                    softDeletedBucketStore.delete(key);
                    purged++;
                }
            }
        }
        if (purged > 0) {
            objectDataStore.checkpoint();
            objectMetaStore.checkpoint();
            softDeletedBucketStore.checkpoint();
            LOG.debugf("Purged %d soft-deleted bucket(s) past their hardDeleteTime", purged);
        }
        return purged;
    }

    private void softDelete(String bucket, String objectName, GcsObjectMeta live) {
        softDelete(bucket, objectName, live, objectKey(bucket, objectName));
    }

    /**
     * Retains one version under the soft-delete namespace, reading its bytes from
     * {@code sourceKey}, the live key for a live object, the archive key for a noncurrent one.
     *
     * <p>A generation-scoped delete is retained too, not only a delete by name: "when you delete
     * a noncurrent object, it becomes soft-deleted"
     * (https://cloud.google.com/storage/docs/soft-delete). That distinction is not academic , 
     * google-cloud-storage for Python sends the loaded generation on every {@code blob.delete()},
     * so treating a generation-scoped delete as permanent would bypass soft delete entirely for
     * the SDK most likely to be relying on it.
     */
    private void softDelete(String bucket, String objectName, GcsObjectMeta version, String sourceKey) {
        long retention = softDeleteRetentionSeconds(bucket);
        if (retention <= 0 || version.getGeneration() == null) {
            return;
        }
        GcsObjectMeta archived = cloneMeta(version);
        archived.setIsLatest(false);
        String now = nowTimestamp();
        archived.setSoftDeleteTime(now);
        archived.setHardDeleteTime(
                java.time.Instant.now().plusSeconds(retention).truncatedTo(java.time.temporal.ChronoUnit.MILLIS)
                        .toString());

        String archiveKey = softDeleteKey(bucket, objectName, version.getGeneration());
        objectDataStore.get(sourceKey).ifPresent(data -> objectDataStore.put(archiveKey, data));
        objectMetaStore.put(archiveKey, archived);
        LOG.debugf("softDelete bucket=%s name=%s generation=%s", bucket, objectName, version.getGeneration());
    }

    /** Soft-deleted objects in a bucket, newest generation first, optionally filtered by prefix. */
    public List<GcsObjectMeta> listSoftDeletedObjects(String bucket, String prefix) {
        String bucketPrefix = objectKey(bucket, "");
        List<GcsObjectMeta> out = new ArrayList<>();
        for (String storeKey : objectMetaStore.keys()) {
            if (!storeKey.startsWith(bucketPrefix) || !isSoftDeletedObject(storeKey)) {
                continue;
            }
            Instant now = Instant.now();
            objectMetaStore.get(storeKey).filter(meta -> !isPastHardDeleteTime(meta, now)).ifPresent(meta -> {
                if (prefix == null || prefix.isEmpty() || meta.getName().startsWith(prefix)) {
                    out.add(meta);
                }
            });
        }
        out.sort(Comparator.comparing(GcsObjectMeta::getName)
                .thenComparing(m -> m.getGeneration() == null ? "" : m.getGeneration()));
        return out;
    }

    /** Restores a soft-deleted generation back to live, as {@code objects.restore} does. */
    public GcsObjectMeta restoreObject(String bucket, String objectName, String generation) {
        return restoreObject(bucket, objectName, generation, false, GcsObjectPreconditions.NONE, null);
    }

    /**
     * With {@code copySourceAcl}, "copies the soft-deleted object's ACL and applies it to the
     * restored object. If false or not specified, the restored object inherits the bucket's default
     * object ACL" (https://cloud.google.com/storage/docs/json_api/v1/objects/restore). The flag is
     * "Applicable only for buckets that don't have uniform bucket-level access enabled", and restore
     * needs {@code storage.objects.setIamPolicy} only "if copySourceAcl is true and the relevant
     * bucket has uniform bucket-level access disabled", so on a uniform bucket it is ignored rather
     * than refused. Callers pass {@code copySourceAcl} only once that permission has been checked
     * against the bucket as they read it; a bucket that has since turned uniform access on still gets
     * the default.
     */
    public GcsObjectMeta restoreObject(String bucket, String objectName, String generation,
            boolean copySourceAcl, GcsObjectPreconditions preconditions, Runnable requireOverwritePermission) {
        synchronized (bucketLock(bucket)) {
            synchronized (objectLock(bucket, objectName)) {
                if (generation == null || generation.isBlank()) {
                    throw GcpException.invalidArgument("generation is required to restore an object");
                }
                if (bucketStore.get(bucket).isEmpty()) {
                    throw GcpException.notFound("Bucket not found: " + bucket);
                }
                if (!isSoftDeleteEnabled(bucket)) {
                    throw GcpException.invalidArgument("Bucket " + bucket + " has no soft delete policy")
                            .withReason("SoftDeletePolicyRequired");
                }
                String key = objectKey(bucket, objectName);
                String archiveKey = softDeleteKey(bucket, objectName, generation);
                Instant now = Instant.now();
                Optional<GcsObjectMeta> archivedOpt = objectMetaStore.get(archiveKey)
                        .filter(meta -> !isPastHardDeleteTime(meta, now));
                if (archivedOpt.isEmpty()) {
                    boolean live = getLiveObjectMeta(bucket, objectName)
                            .map(meta -> generation.equals(meta.getGeneration()))
                            .orElse(false);
                    if (live || objectMetaStore.get(key + "\0" + generation).isPresent()) {
                        throw GcpException.conditionNotMet(
                                "Object " + objectName + " generation " + generation + " is not soft-deleted")
                                .withReason("objectNotSoftDeleted");
                    }
                    throw GcpException.notFound(
                            "Soft-deleted object not found: " + objectName + " generation " + generation);
                }
                GcsObjectMeta archived = archivedOpt.get();
                checkPreconditions(getLiveObjectMeta(bucket, objectName), preconditions);

                // Restoring onto a name that is live again displaces that object, so route it
                // through the ordinary delete path first: that enforces holds and retention, archives
                // it when versioning is on, and retains it under the soft delete policy otherwise.
                // Writing straight over it would destroy a live generation, which is the opposite of
                // what this feature exists to do.
                RemovedLiveObject displaced = null;
                if (getLiveObjectMeta(bucket, objectName).isPresent()) {
                    if (requireOverwritePermission != null) {
                        requireOverwritePermission.run();
                    }
                    displaced = removeLiveObjectLocked(bucket, objectName, true);
                }
                // "A new copy of that object is created", with a new generation, metageneration 1 and
                // createTime set to the restore time, while the soft-deleted version "remains in the
                // background until its retention period officially expires"
                // (https://cloud.google.com/storage/docs/json_api/v1/objects/restore,
                // https://cloud.google.com/storage/docs/soft-delete).
                String restoredGeneration = String.valueOf(nextGeneration());
                String restoreTime = nowTimestamp();
                GcsObjectMeta restored = cloneMeta(archived);
                restored.setId(bucket + "/" + objectName + "/" + restoredGeneration);
                restored.setGeneration(restoredGeneration);
                restored.setMetageneration("1");
                // Restored objects are written to Standard storage "regardless of the object's
                // original storage tier or any active Autoclass settings"
                // (https://cloud.google.com/storage/docs/soft-delete).
                restored.setStorageClass("STANDARD");
                restored.setTimeCreated(restoreTime);
                restored.setUpdated(restoreTime);
                restored.setMediaLink(restoredMediaLink(archived, restoredGeneration));
                restored.setRetentionExpirationTime(computeRetentionExpiry(bucket, restoreTime));
                restored.setSoftDeleteTime(null);
                restored.setHardDeleteTime(null);
                restored.setIsLatest(true);
                restored.setTimeDeleted(null);

                if (copySourceAcl && !getBucket(bucket).isUniformBucketLevelAccessEnabled()) {
                    copyObjectAcl(bucket, objectName, generation, restoredGeneration);
                } else {
                    inheritDefaultObjectAcl(bucket, objectName, restoredGeneration);
                }
                objectDataStore.get(archiveKey).ifPresent(data -> objectDataStore.put(key, data));
                objectMetaStore.put(key, restored);
                LOG.debugf("restoreObject bucket=%s name=%s generation=%s restoredGeneration=%s",
                        bucket, objectName, generation, restoredGeneration);
                // A restore that displaces a live object is a replace: "OBJECT_FINALIZE for the new
                // version of the object and either OBJECT_ARCHIVE or OBJECT_DELETE for the replaced
                // object" (https://cloud.google.com/storage/docs/pubsub-notifications#replacing_objects).
                if (displaced != null) {
                    publishObjectFinalized(bucket, objectName, restored,
                            Map.of("overwroteGeneration", displaced.removed().getGeneration()));
                    publishLiveObjectRemoved(bucket, objectName, displaced,
                            Map.of("overwrittenByGeneration", restoredGeneration));
                } else {
                    publishObjectFinalized(bucket, objectName, restored, Map.of());
                }
                return restored;
            }
        }
    }

    public void deleteObjectVersion(String bucket, String objectName, String generation) {
        deleteObjectVersion(bucket, objectName, generation, GcsObjectPreconditions.NONE);
    }

    public void deleteObjectVersion(String bucket, String objectName, String generation,
            GcsObjectPreconditions preconditions) {
        synchronized (bucketLock(bucket)) {
            synchronized (objectLock(bucket, objectName)) {
                deleteObjectVersionLocked(bucket, objectName, generation, preconditions);
            }
        }
    }

    private void deleteObjectVersionLocked(String bucket, String objectName, String generation,
            GcsObjectPreconditions preconditions) {
        LOG.debugf("deleteObjectVersion bucket=%s name=%s generation=%s", bucket, objectName, generation);
        String liveKey = objectKey(bucket, objectName);
        GcsObjectMeta live = objectMetaStore.get(liveKey).orElse(null);
        if (live != null && generation.equals(live.getGeneration())) {
            checkPreconditions(Optional.of(live), preconditions);
            softDelete(bucket, objectName, live, liveKey);
            objectMetaStore.delete(liveKey);
            objectDataStore.delete(liveKey);
            releaseObjectAcl(bucket, objectName, generation);
            return;
        }
        String archiveKey = liveKey + "\0" + generation;
        Optional<GcsObjectMeta> archived = objectMetaStore.get(archiveKey);
        if (archived.isEmpty()) {
            throw objectNotFound(bucket, "Object version not found: " + objectName + "@" + generation);
        }
        checkPreconditions(archived, preconditions);
        softDelete(bucket, objectName, archived.get(), archiveKey);
        objectMetaStore.delete(archiveKey);
        objectDataStore.delete(archiveKey);
        releaseObjectAcl(bucket, objectName, generation);
    }

    public GcsObjectMeta patchObject(String bucket, String objectName, Map<String, Object> patch) {
        return patchObject(bucket, objectName, patch, GcsObjectPreconditions.NONE);
    }

    /**
     * JSON {@code objects.patch}: the request's {@code metadata} keys merge into the object's custom
     * metadata, and a key set to null is removed. A {@code metadata} of null removes all of it.
     */
    public GcsObjectMeta patchObject(String bucket, String objectName, Map<String, Object> patch,
            GcsObjectPreconditions preconditions) {
        if (!(patch.get("metadata") instanceof Map<?, ?> requested)) {
            return patchObject(bucket, objectName,
                    new GcsObjectPatch(patch, Map.of(), Set.of()), preconditions);
        }
        Map<String, Object> fields = new LinkedHashMap<>(patch);
        fields.remove("metadata");
        Map<String, String> updates = new LinkedHashMap<>();
        Set<String> removals = new LinkedHashSet<>();
        requested.forEach((key, value) -> {
            if (value == null) {
                removals.add(String.valueOf(key));
            } else {
                updates.put(String.valueOf(key), GcsUserMetadata.requireString(key, value));
            }
        });
        return patchObject(bucket, objectName, new GcsObjectPatch(fields, updates, removals), preconditions);
    }

    /**
     * JSON {@code objects.update}: a full replace, so a cleared writable field the request leaves out
     * is removed and the request's {@code metadata} replaces the object's custom metadata. An empty or
     * absent {@code acl} is ignored, and once the object has a customTime the request must carry one.
     */
    public GcsObjectMeta updateObject(String bucket, String objectName, Map<String, Object> update,
            GcsObjectPreconditions preconditions) {
        if (update == null) {
            throw GcpException.invalidArgument("Request body must be a JSON object");
        }
        Map<String, Object> fields = new LinkedHashMap<>();
        REPLACED_ON_UPDATE.forEach(field -> fields.put(field, null));
        fields.putAll(update);
        if (update.get("metadata") instanceof Map<?, ?> requested) {
            Map<String, String> metadata = new LinkedHashMap<>();
            requested.forEach((key, value) -> {
                if (value != null) {
                    metadata.put(String.valueOf(key), GcsUserMetadata.requireString(key, value));
                }
            });
            fields.put("metadata", metadata.isEmpty() ? null : metadata);
        }
        return patchObject(bucket, objectName, new GcsObjectPatch(fields, Map.of(), Set.of(), true), preconditions);
    }

    GcsObjectMeta patchObject(String bucket, String objectName, GcsObjectPatch patch,
            GcsObjectPreconditions preconditions) {
        requireFieldTypes(patch.fields());
        synchronized (objectLock(bucket, objectName)) {
            checkPreconditions(bucket, objectName, preconditions);
            return patchObjectLocked(bucket, objectName, patch);
        }
    }

    /**
     * Rejects a wrongly typed field before anything is applied, so a bad update never leaves the
     * stored object half changed.
     */
    private static void requireFieldTypes(Map<String, Object> patch) {
        for (String field : PATCHED_STRING_FIELDS) {
            requireFieldType(patch, field, String.class, "a string");
        }
        requireFieldType(patch, "temporaryHold", Boolean.class, "a boolean");
        requireFieldType(patch, "eventBasedHold", Boolean.class, "a boolean");
        requireFieldType(patch, "metadata", Map.class, "an object");
    }

    private static void requireFieldType(Map<String, Object> patch, String field, Class<?> type, String expected) {
        Object value = patch.get(field);
        if (value != null && !type.isInstance(value)) {
            throw GcpException.invalidArgument("Invalid value for field '" + field + "': expected " + expected);
        }
    }

    private GcsObjectMeta patchObjectLocked(String bucket, String objectName, GcsObjectPatch objectPatch) {
        LOG.debugf("patchObject bucket=%s name=%s", bucket, objectName);
        String key = objectKey(bucket, objectName);
        GcsObjectMeta meta = getLiveObjectMeta(bucket, objectName)
                .orElseThrow(() -> objectNotFound(bucket, "Object not found: " + objectName));
        Map<String, Object> patch = objectPatch.fields();

        // GCS never removes a custom time, so a null here leaves the field alone.
        String customTime = null;
        if (patch.get("customTime") instanceof String requested) {
            customTime = GcsCustomTime.normalize(requested);
            GcsCustomTime.requireNotDecreased(meta.getCustomTime(), customTime);
        } else if (objectPatch.fullReplace()) {
            GcsCustomTime.requireKeptOnUpdate(meta.getCustomTime());
        }
        if (patch.containsKey("contentType")) {
            meta.setContentType((String) patch.get("contentType"));
        }
        if (patch.containsKey("contentDisposition")) {
            meta.setContentDisposition((String) patch.get("contentDisposition"));
        }
        if (patch.containsKey("contentEncoding")) {
            meta.setContentEncoding((String) patch.get("contentEncoding"));
        }
        if (patch.containsKey("contentLanguage")) {
            meta.setContentLanguage((String) patch.get("contentLanguage"));
        }
        if (patch.containsKey("metadata")) {
            @SuppressWarnings("unchecked")
            Map<String, String> userMeta = (Map<String, String>) patch.get("metadata");
            meta.setMetadata(userMeta);
        } else if (!objectPatch.metadataUpdates().isEmpty() || !objectPatch.metadataRemovals().isEmpty()) {
            Map<String, String> userMeta = meta.getMetadata() == null
                    ? new LinkedHashMap<>()
                    : new LinkedHashMap<>(meta.getMetadata());
            userMeta.putAll(objectPatch.metadataUpdates());
            objectPatch.metadataRemovals().forEach(userMeta::remove);
            meta.setMetadata(userMeta.isEmpty() ? null : userMeta);
        }
        if (patch.containsKey("temporaryHold")) {
            meta.setTemporaryHold((Boolean) patch.get("temporaryHold"));
        }
        if (patch.containsKey("eventBasedHold")) {
            meta.setEventBasedHold((Boolean) patch.get("eventBasedHold"));
        }
        if (patch.containsKey("cacheControl")) {
            meta.setCacheControl((String) patch.get("cacheControl"));
        }
        if (customTime != null) {
            meta.setCustomTime(customTime);
        }
        meta.setUpdated(nowTimestamp());
        long mg = Long.parseLong(meta.getMetageneration() != null ? meta.getMetageneration() : "1");
        meta.setMetageneration(String.valueOf(mg + 1));
        objectMetaStore.put(key, meta);
        publishNotificationEvent(bucket, objectName, meta, "OBJECT_METADATA_UPDATE");
        return meta;
    }

    public GcsObjectMeta composeObject(String bucket, String destObject,
            List<String> sourceNames, String contentType, String baseUrl) {
        return composeObject(bucket, destObject, sourceNames, contentType, GcsObjectPreconditions.NONE, baseUrl);
    }

    public GcsObjectMeta composeObject(String bucket, String destObject,
            List<String> sourceNames, String contentType, GcsObjectPreconditions preconditions, String baseUrl) {
        return composeObject(bucket, destObject, sourceNames, contentType, null, preconditions, baseUrl);
    }

    public GcsObjectMeta composeObject(String bucket, String destObject,
            List<String> sourceNames, String contentType, GcsObjectPreconditions preconditions, String baseUrl,
            Runnable requireOverwritePermission) {
        return composeObjectSources(bucket, destObject,
                sourceNames.stream().map(name -> new GcsComposeSource(name, null, null)).toList(),
                contentType, null, preconditions, baseUrl, requireOverwritePermission);
    }

    public GcsObjectMeta composeObject(String bucket, String destObject,
            List<String> sourceNames, String contentType, GcsObjectMeta metadataTemplate,
            GcsObjectPreconditions preconditions, String baseUrl) {
        return composeObjectSources(bucket, destObject,
                sourceNames.stream().map(name -> new GcsComposeSource(name, null, null)).toList(),
                contentType, metadataTemplate, preconditions, baseUrl);
    }

    public GcsObjectMeta composeObjectSources(String bucket, String destObject,
            List<GcsComposeSource> sources, String contentType, GcsObjectMeta metadataTemplate,
            GcsObjectPreconditions preconditions, String baseUrl) {
        return composeObjectSources(bucket, destObject, sources, contentType, metadataTemplate,
                preconditions, baseUrl, null);
    }

    private GcsObjectMeta composeObjectSources(String bucket, String destObject,
            List<GcsComposeSource> sources, String contentType, GcsObjectMeta metadataTemplate,
            GcsObjectPreconditions preconditions, String baseUrl, Runnable requireOverwritePermission) {
        LOG.debugf("composeObject bucket=%s dest=%s sources=%d", bucket, destObject, sources.size());
        // GCS caps a single compose at 32 sources and requires at least one. Accepting
        // more here would let a client build a composite locally that production rejects.
        if (sources.isEmpty()) {
            throw GcpException.invalidArgument("compose requires at least one source object");
        }
        if (sources.size() > MAX_COMPOSE_SOURCES) {
            throw GcpException.invalidArgument(
                    "compose accepts at most " + MAX_COMPOSE_SOURCES + " source objects, got " + sources.size());
        }
        if (bucketStore.get(bucket).isEmpty()) {
            throw GcpException.notFound("Bucket not found: " + bucket);
        }
        byte[] composed = new byte[0];
        GcsObjectMeta firstSourceMeta = null;
        int componentCount = 0;
        for (GcsComposeSource src : sources) {
            GcsObjectDownload source = getObjectForDownload(bucket, src.name(), src.generation(), GcsCustomerEncryption.none());
            if (src.ifGenerationMatch() != null
                    && Long.parseLong(source.meta().getGeneration()) != src.ifGenerationMatch()) {
                throw GcpException.conditionNotMet("Source generation condition not met: " + src.name());
            }
            if (firstSourceMeta == null) {
                firstSourceMeta = source.meta();
            }
            Integer sourceComponents = source.meta().getComponentCount();
            componentCount += sourceComponents != null ? sourceComponents : 1;
            byte[] data = source.data();
            byte[] merged = new byte[composed.length + data.length];
            System.arraycopy(composed, 0, merged, 0, composed.length);
            System.arraycopy(data, 0, merged, composed.length, data.length);
            composed = merged;
        }
        String resolvedType = contentType;
        if (resolvedType == null && firstSourceMeta != null) {
            resolvedType = firstSourceMeta.getContentType();
        }
        synchronized (bucketLock(bucket)) {
            synchronized (objectLock(bucket, destObject)) {
                requireOverwritePermission(bucket, destObject, requireOverwritePermission);
                checkPreconditions(bucket, destObject, preconditions);
                // Real GCS composite objects report a componentCount and no md5Hash, and
                // composing an already composite source adds its component count.
                return putObjectLocked(bucket, destObject,
                        resolvedType != null ? resolvedType : "application/octet-stream",
                        composed, GcsCustomerEncryption.none(),
                        metadataTemplate != null ? metadataTemplate.getMetadata() : null,
                        metadataTemplate, baseUrl, null, componentCount);
            }
        }
    }

    private void checkPreconditions(String bucket, String objectName,
            GcsObjectPreconditions preconditions) {
        checkPreconditions(getLiveObjectMeta(bucket, objectName), preconditions);
    }

    private void checkPreconditions(Optional<GcsObjectMeta> metaOpt, GcsObjectPreconditions preconditions) {
        if (preconditions.isEmpty()) {
            return;
        }
        Long ifGenerationMatch = preconditions.ifGenerationMatch();
        Long ifGenerationNotMatch = preconditions.ifGenerationNotMatch();
        Long ifMetagenerationMatch = preconditions.ifMetagenerationMatch();
        Long ifMetagenerationNotMatch = preconditions.ifMetagenerationNotMatch();
        if (metaOpt.isEmpty()) {
            if (ifGenerationMatch != null && ifGenerationMatch != 0) {
                throw GcpException.conditionNotMet("ifGenerationMatch: object does not exist");
            }
            if (ifGenerationNotMatch != null) {
                throw GcpException.conditionNotMet("ifGenerationNotMatch: object does not exist");
            }
            if (ifMetagenerationMatch != null) {
                throw GcpException.conditionNotMet("ifMetagenerationMatch: object does not exist");
            }
            if (ifMetagenerationNotMatch != null) {
                throw GcpException.conditionNotMet("ifMetagenerationNotMatch: object does not exist");
            }
            return;
        }
        GcsObjectMeta meta = metaOpt.get();
        long gen = meta.getGeneration() != null ? Long.parseLong(meta.getGeneration()) : 0;
        long mg = meta.getMetageneration() != null ? Long.parseLong(meta.getMetageneration()) : 1;
        if (ifGenerationMatch != null && gen != ifGenerationMatch) {
            throw GcpException.conditionNotMet("ifGenerationMatch: " + gen + " != " + ifGenerationMatch);
        }
        if (ifGenerationNotMatch != null && gen == ifGenerationNotMatch) {
            throw GcpException.conditionNotMet("ifGenerationNotMatch: " + gen + " == " + ifGenerationNotMatch);
        }
        if (ifMetagenerationMatch != null && mg != ifMetagenerationMatch) {
            throw GcpException.conditionNotMet("ifMetagenerationMatch: " + mg + " != " + ifMetagenerationMatch);
        }
        if (ifMetagenerationNotMatch != null && mg == ifMetagenerationNotMatch) {
            throw GcpException.conditionNotMet("ifMetagenerationNotMatch: " + mg + " == " + ifMetagenerationNotMatch);
        }
    }

    /**
     * One call of {@code objects.rewrite}.
     *
     * <p>Without {@code maxBytesRewrittenPerCall}, or when the object fits inside it, the rewrite
     * completes immediately. Otherwise it returns {@code done: false} plus a {@code rewriteToken}
     * the client passes back until the copy finishes, exactly as GCS does for large or
     * class-changing copies. The destination is written only on the completing call, so a partially
     * rewritten object is never visible.
     */
    public GcsRewriteResult rewriteObject(String srcBucket, String srcObject, String dstBucket, String dstObject,
            Long maxBytesPerCall, String rewriteToken, String destinationStorageClass,
            GcsObjectPreconditions preconditions, String baseUrl) {
        return rewriteObject(srcBucket, srcObject, null, dstBucket, dstObject, maxBytesPerCall, rewriteToken,
                destinationStorageClass, preconditions, baseUrl, null);
    }

    public GcsRewriteResult rewriteObject(String srcBucket, String srcObject, String dstBucket, String dstObject,
            Long maxBytesPerCall, String rewriteToken, String destinationStorageClass,
            GcsObjectPreconditions preconditions, String baseUrl, Runnable requireOverwritePermission) {
        return rewriteObject(srcBucket, srcObject, null, dstBucket, dstObject, maxBytesPerCall, rewriteToken,
                destinationStorageClass, preconditions, baseUrl, requireOverwritePermission);
    }

    public GcsRewriteResult rewriteObject(String srcBucket, String srcObject, String srcGeneration,
            String dstBucket, String dstObject, Long maxBytesPerCall, String rewriteToken,
            String destinationStorageClass, GcsObjectPreconditions preconditions, String baseUrl,
            Runnable requireOverwritePermission) {
        if (maxBytesPerCall != null && (maxBytesPerCall <= 0 || maxBytesPerCall % ONE_MIB != 0)) {
            throw GcpException.invalidArgument(
                    "maxBytesRewrittenPerCall must be an integral multiple of 1 MiB (1048576), got: " + maxBytesPerCall);
        }

        GcsRewriteSession session;
        GcsObjectMeta source;
        long objectSize;
        if (rewriteToken != null && !rewriteToken.isBlank()) {
            session = rewriteSessions.get(rewriteToken);
            if (session == null) {
                throw GcpException.invalidArgument("Invalid rewriteToken: " + rewriteToken);
            }
            if (!session.matches(srcBucket, srcObject, dstBucket, dstObject)) {
                // GCS ties the token to the exact source/destination pair.
                throw GcpException.invalidArgument(
                        "rewriteToken does not match the requested source and destination");
            }
            if (srcGeneration != null && !srcGeneration.isBlank()
                    && !session.sourceGenerationUnchanged(srcGeneration)) {
                throw GcpException.invalidArgument(
                        "Invalid rewriteToken: sourceGeneration must not change across rewrite calls");
            }
            source = session.explicitSourceGeneration()
                    ? getObjectMeta(srcBucket, srcObject, session.srcGeneration())
                    : getObjectMeta(srcBucket, srcObject);
            if (!session.sourceGenerationUnchanged(source.getGeneration())) {
                throw GcpException.invalidArgument(
                        "rewriteToken refers to a source generation that has since been replaced");
            }
            if (maxBytesPerCall != null && !maxBytesPerCall.equals(session.maxBytesPerCall())) {
                // "this value must not change across rewrite calls else you'll get an error that
                // the rewriteToken is invalid" (storage/v1 discovery, objects.rewrite).
                throw GcpException.invalidArgument(
                        "Invalid rewriteToken: maxBytesRewrittenPerCall must not change across rewrite calls");
            }
            // Later calls may omit the request fields; the first call's values stand.
            destinationStorageClass = session.destinationStorageClass();
            objectSize = session.objectSize();
        } else {
            boolean explicitSourceGeneration = srcGeneration != null && !srcGeneration.isBlank();
            source = explicitSourceGeneration
                    ? getObjectMeta(srcBucket, srcObject, srcGeneration)
                    : getObjectMeta(srcBucket, srcObject);
            objectSize = source.getSize() != null ? Long.parseLong(source.getSize()) : 0L;
            session = new GcsRewriteSession(srcBucket, srcObject, source.getGeneration(),
                    explicitSourceGeneration, dstBucket, dstObject, destinationStorageClass,
                    objectSize, 0L, maxBytesPerCall, preconditions);
        }

        // The per-call limit "only applies to requests where the source and destination span
        // locations and/or storage classes" (storage/v1 discovery, objects.rewrite). A copy within
        // one location and class finishes in a single call whatever limit the client sent.
        long limit = session.maxBytesPerCall() != null
                && spansLocationOrStorageClass(srcBucket, source, dstBucket, destinationStorageClass)
                ? session.maxBytesPerCall()
                : objectSize;
        session = session.advancedBy(Math.max(limit, 1L));

        if (!session.complete()) {
            String token = rewriteToken != null && !rewriteToken.isBlank()
                    ? rewriteToken
                    : UUID.randomUUID().toString().replace("-", "");
            rewriteSessions.put(token, session);
            return new GcsRewriteResult(false, token, session.bytesRewritten(), objectSize, null);
        }

        GcsObjectMeta destinationTemplate = null;
        if (destinationStorageClass != null && !destinationStorageClass.isBlank()) {
            destinationTemplate = new GcsObjectMeta();
            destinationTemplate.setStorageClass(destinationStorageClass);
        }
        // Pinned to the generation the token was bound to, not whatever is live now.
        GcsObjectMeta meta = copyObject(srcBucket, srcObject, session.srcGeneration(),
                dstBucket, dstObject, destinationTemplate, session.preconditions(), baseUrl,
                requireOverwritePermission);
        // Only once the copy has actually succeeded: retiring the token first would turn a failed
        // destination precondition into an unretryable rewrite, since the client's token would
        // already be gone.
        if (rewriteToken != null && !rewriteToken.isBlank()) {
            rewriteSessions.remove(rewriteToken);
        }
        return new GcsRewriteResult(true, null, objectSize, objectSize, meta);
    }

    public GcsObjectMeta copyObject(String srcBucket, String srcObject, String dstBucket, String dstObject, String baseUrl) {
        return copyObject(srcBucket, srcObject, dstBucket, dstObject, GcsObjectPreconditions.NONE, baseUrl);
    }

    public GcsObjectMeta copyObject(String srcBucket, String srcObject, String dstBucket, String dstObject,
            GcsObjectPreconditions preconditions, String baseUrl) {
        return copyObject(srcBucket, srcObject, null, dstBucket, dstObject, preconditions, baseUrl);
    }

    public GcsObjectMeta copyObject(String srcBucket, String srcObject, String dstBucket, String dstObject,
            GcsObjectPreconditions preconditions, String baseUrl, Runnable requireOverwritePermission) {
        return copyObject(srcBucket, srcObject, null, dstBucket, dstObject, null, preconditions, baseUrl,
                requireOverwritePermission);
    }

    /**
     * Copies a specific source generation when one is given. A completing chunked rewrite passes
     * the generation its token was bound to, so an overwrite between the token check and the copy
     * cannot substitute newer bytes for the ones the rewrite measured its progress against.
     */
    public GcsObjectMeta copyObject(String srcBucket, String srcObject, String srcGeneration,
            String dstBucket, String dstObject, GcsObjectPreconditions preconditions, String baseUrl) {
        return copyObject(srcBucket, srcObject, srcGeneration, dstBucket, dstObject, null, preconditions, baseUrl);
    }

    public GcsObjectMeta copyObject(String srcBucket, String srcObject, String srcGeneration,
            String dstBucket, String dstObject, GcsObjectPreconditions preconditions, String baseUrl,
            Runnable requireOverwritePermission) {
        String normalizedGeneration = srcGeneration != null && !srcGeneration.isBlank() ? srcGeneration : null;
        return copyObject(srcBucket, srcObject, normalizedGeneration, dstBucket, dstObject, null, preconditions,
                baseUrl, requireOverwritePermission);
    }

    /**
     * Copies with a destination template, currently the {@code storageClass} a rewrite request
     * names for the destination. Fields the template leaves unset fall back to the source object
     * and the destination bucket exactly as a plain copy does.
     */
    public GcsObjectMeta copyObject(String srcBucket, String srcObject, String srcGeneration,
            String dstBucket, String dstObject, GcsObjectMeta destinationTemplate,
            GcsObjectPreconditions preconditions, String baseUrl) {
        return copyObject(srcBucket, srcObject, srcGeneration, dstBucket, dstObject, destinationTemplate,
                preconditions, baseUrl, null);
    }

    private GcsObjectMeta copyObject(String srcBucket, String srcObject, String srcGeneration,
            String dstBucket, String dstObject, GcsObjectMeta destinationTemplate,
            GcsObjectPreconditions preconditions, String baseUrl, Runnable requireOverwritePermission) {
        LOG.debugf("copyObject src=%s/%s dst=%s/%s", srcBucket, srcObject, dstBucket, dstObject);
        // Read the source before taking the destination locks. Nesting two
        // stripe locks could deadlock with a copy running in the other direction.
        GcsObjectDownload src = getObjectForDownload(srcBucket, srcObject, srcGeneration, GcsCustomerEncryption.none());
        synchronized (bucketLock(dstBucket)) {
            synchronized (objectLock(dstBucket, dstObject)) {
                requireOverwritePermission(dstBucket, dstObject, requireOverwritePermission);
                checkPreconditions(dstBucket, dstObject, preconditions);
                return copyObjectLocked(src, dstBucket, dstObject, destinationTemplate, baseUrl);
            }
        }
    }

    private static final long ONE_MIB = 1024L * 1024L;

    // "Span locations and/or storage classes": the bucket location on each side, and the source
    // object's class against the class the destination will land with (the class the request
    // names, else the destination bucket's default, else STANDARD, which is what putObjectLocked
    // applies).
    private boolean spansLocationOrStorageClass(String srcBucket, GcsObjectMeta source, String dstBucket,
            String requestedStorageClass) {
        GcsBucket src = bucketStore.get(srcBucket).orElse(null);
        GcsBucket dst = bucketStore.get(dstBucket).orElse(null);
        String srcLocation = src != null && src.getLocation() != null ? src.getLocation() : "US";
        String dstLocation = dst != null && dst.getLocation() != null ? dst.getLocation() : "US";
        if (!srcLocation.equalsIgnoreCase(dstLocation)) {
            return true;
        }
        String srcClass = source.getStorageClass() != null && !source.getStorageClass().isBlank()
                ? source.getStorageClass() : "STANDARD";
        String dstClass;
        if (requestedStorageClass != null && !requestedStorageClass.isBlank()) {
            dstClass = requestedStorageClass;
        } else if (dst != null && dst.getStorageClass() != null && !dst.getStorageClass().isBlank()) {
            dstClass = dst.getStorageClass();
        } else {
            dstClass = "STANDARD";
        }
        return !srcClass.equalsIgnoreCase(dstClass);
    }

    private GcsObjectMeta copyObjectLocked(GcsObjectDownload src, String dstBucket, String dstObject, String baseUrl) {
        return copyObjectLocked(src, dstBucket, dstObject, null, baseUrl);
    }

    private GcsObjectMeta copyObjectLocked(GcsObjectDownload src, String dstBucket, String dstObject,
            GcsObjectMeta destinationTemplate, String baseUrl) {
        GcsObjectMeta srcMeta = src.meta();
        GcsObjectMeta dstMeta = putObjectLocked(dstBucket, dstObject, srcMeta.getContentType(), src.data(),
                GcsCustomerEncryption.none(), null, destinationTemplate, baseUrl, null, null);
        if (srcMeta.getMetadata() != null) {
            dstMeta.setMetadata(new LinkedHashMap<>(srcMeta.getMetadata()));
        }
        dstMeta.setContentDisposition(srcMeta.getContentDisposition());
        dstMeta.setContentEncoding(srcMeta.getContentEncoding());
        dstMeta.setContentLanguage(srcMeta.getContentLanguage());
        objectMetaStore.put(objectKey(dstBucket, dstObject), dstMeta);
        return dstMeta;
    }

    public GcsObjectMeta moveObject(String bucket, String srcObject, String dstObject,
            GcsObjectPreconditions sourcePreconditions, GcsObjectPreconditions destinationPreconditions,
            String baseUrl) {
        return moveObject(bucket, srcObject, dstObject, sourcePreconditions, destinationPreconditions,
                baseUrl, null);
    }

    public GcsObjectMeta moveObject(String bucket, String srcObject, String dstObject,
            GcsObjectPreconditions sourcePreconditions, GcsObjectPreconditions destinationPreconditions,
            String baseUrl, Runnable requireOverwritePermission) {
        LOG.debugf("moveObject bucket=%s src=%s dst=%s", bucket, srcObject, dstObject);
        if (srcObject.equals(dstObject)) {
            throw GcpException.invalidArgument("Source and destination object names must be different.");
        }

        synchronized (bucketLock(bucket)) {
            int sourceLockIndex = objectLockIndex(bucket, srcObject);
            int destinationLockIndex = objectLockIndex(bucket, dstObject);
            // Lock stripes in a stable order so opposite-direction moves cannot deadlock.
            synchronized (objectLocks[Math.min(sourceLockIndex, destinationLockIndex)]) {
                synchronized (objectLocks[Math.max(sourceLockIndex, destinationLockIndex)]) {
                    GcsObjectDownload source = getObjectForDownload(bucket, srcObject, null, GcsCustomerEncryption.none());
                    checkPreconditions(Optional.of(source.meta()), sourcePreconditions);
                    checkObjectMutable(source.meta());
                    requireOverwritePermission(bucket, dstObject, requireOverwritePermission);
                    checkPreconditions(bucket, dstObject, destinationPreconditions);

                    GcsObjectMeta moved = copyObjectLocked(source, bucket, dstObject, baseUrl);
                    deleteObjectLocked(bucket, srcObject, false);
                    return moved;
                }
            }
        }
    }

    public List<GcsObjectMeta> listObjects(String bucket) {
        LOG.debugf("listObjects bucket=%s", bucket);
        if (bucketStore.get(bucket).isEmpty()) {
            LOG.warnf("listObjects failed: bucket not found bucket=%s", bucket);
            throw new GcsResourceException(GcsResourceException.Failure.BUCKET_NOT_FOUND,
                    GcpException.notFound("Bucket not found: " + bucket));
        }
        String prefix = bucket + "\0";
        List<GcsObjectMeta> objects = new ArrayList<>();
        for (String key : objectMetaStore.keys()) {
            if (!key.startsWith(prefix)) {
                continue;
            }
            objectMetaStore.get(key)
                    .filter(meta -> isLiveObjectKey(key, meta))
                    .filter(meta -> isReadableLiveObject(key, meta))
                    .ifPresent(objects::add);
        }
        LOG.debugf("listObjects bucket=%s count=%d", bucket, objects.size());
        return objects;
    }

    public List<GcsObjectMeta> listObjectVersions(String bucket, String prefix) {
        LOG.debugf("listObjectVersions bucket=%s prefix=%s", bucket, prefix);
        if (bucketStore.get(bucket).isEmpty()) {
            throw GcpException.notFound("Bucket not found: " + bucket);
        }
        String bucketPrefix = bucket + "\0";
        List<GcsObjectMeta> result = objectMetaStore.keys().stream()
                .filter(key -> key.startsWith(bucketPrefix))
                .flatMap(key -> objectMetaStore.get(key).stream()
                        .filter(meta -> isLiveObjectKey(key, meta) || isVersionedObjectKey(key, meta)))
                .filter(m -> prefix == null || prefix.isEmpty() || m.getName() != null && m.getName().startsWith(prefix))
                .toList();
        LOG.debugf("listObjectVersions bucket=%s count=%d", bucket, result.size());
        return result;
    }

    // ── ACLs ───────────────────────────────────────────────────────────────────

    /**
     * Object ACLs belong to one generation: every {@code objectAccessControls} method takes a
     * {@code generation} parameter, "If present, selects a specific revision of this object (as
     * opposed to the latest version, the default)", and the resource carries "The content
     * generation of the object, if applied to an object". A noncurrent generation keeps its own ACL.
     */
    public List<StoredAcl> listObjectAcls(String bucket, String objectName, String generation) {
        requireAclsAllowed(bucket);
        return objectAclEntries(bucket, objectName, aclGeneration(bucket, objectName, generation));
    }

    public StoredAcl upsertObjectAcl(String bucket, String objectName, String generation, String entity,
            String role) {
        requireEntity(entity);
        requireAclsAllowed(bucket);
        synchronized (objectLock(bucket, objectName)) {
            String target = aclGeneration(bucket, objectName, generation);
            StoredAcl acl = buildObjectAcl(bucket, objectName, target, entity, role);
            List<StoredAcl> entries = objectAclEntries(bucket, objectName, target);
            withEntry(entries, acl);
            putObjectAclEntries(bucket, objectName, target, entries);
            return acl;
        }
    }

    public StoredAcl getObjectAcl(String bucket, String objectName, String generation, String entity) {
        requireAclsAllowed(bucket);
        String target = aclGeneration(bucket, objectName, generation);
        return objectAclEntries(bucket, objectName, target).stream()
                .filter(acl -> entity.equals(acl.getEntity()))
                .findFirst()
                .orElseThrow(() -> GcpException.notFound("ACL not found: " + entity));
    }

    public void deleteObjectAcl(String bucket, String objectName, String generation, String entity) {
        requireAclsAllowed(bucket);
        synchronized (objectLock(bucket, objectName)) {
            String target = aclGeneration(bucket, objectName, generation);
            List<StoredAcl> entries = objectAclEntries(bucket, objectName, target);
            if (entries.removeIf(acl -> entity.equals(acl.getEntity()))) {
                putObjectAclEntries(bucket, objectName, target, entries);
            }
        }
    }

    /** The generation an ACL call addresses: the live one by default; NOT_FOUND when it does not exist. */
    private String aclGeneration(String bucket, String objectName, String generation) {
        if (generation == null || generation.isBlank()) {
            return getObjectMeta(bucket, objectName).getGeneration();
        }
        return getObjectMeta(bucket, objectName, generation).getGeneration();
    }

    /**
     * A generation's ACL is one record, keyed by the base64url name so no name can be a prefix of
     * another's, and by generation so each generation's ACL is separate and is dropped with one delete.
     */
    private static String objectAclKey(String bucket, String objectName, String generation) {
        return objectAclBucketPrefix(bucket)
                + Base64.getUrlEncoder().withoutPadding().encodeToString(objectName.getBytes(StandardCharsets.UTF_8))
                + "\0" + generation;
    }

    private static String objectAclBucketPrefix(String bucket) {
        return "oacl:" + bucket + "\0";
    }

    private List<StoredAcl> objectAclEntries(String bucket, String objectName, String generation) {
        return aclStore.get(objectAclKey(bucket, objectName, generation))
                .map(StoredAcl::getEntries)
                .<List<StoredAcl>>map(ArrayList::new)
                .orElseGet(ArrayList::new);
    }

    private void putObjectAclEntries(String bucket, String objectName, String generation, List<StoredAcl> entries) {
        StoredAcl record = new StoredAcl();
        record.setBucket(bucket);
        record.setObject(objectName);
        record.setGeneration(generation);
        record.setEntries(new ArrayList<>(entries));
        aclStore.put(objectAclKey(bucket, objectName, generation), record);
    }

    // The discovery document marks entity required on objectAccessControls.insert,
    // bucketAccessControls.insert and defaultObjectAccessControls.insert.
    private static void requireEntity(String entity) {
        if (entity == null || entity.isBlank()) {
            throw GcpException.invalidArgument("Required parameter: entity").withReason("required");
        }
    }

    /** Puts {@code acl} in place of the entry for the same entity, or at the end. */
    private static List<StoredAcl> withEntry(List<StoredAcl> entries, StoredAcl acl) {
        for (int i = 0; i < entries.size(); i++) {
            if (acl.getEntity().equals(entries.get(i).getEntity())) {
                entries.set(i, acl);
                return entries;
            }
        }
        entries.add(acl);
        return entries;
    }

    // "If you don't specify an ACL, Cloud Storage applies the bucket's default object ACL to the
    // object" (https://cloud.google.com/storage/docs/access-control/lists). That holds on a bucket
    // with uniform bucket-level access too, so the ACL is there if uniform access is turned off again.
    private void inheritDefaultObjectAcl(String bucket, String objectName, String generation) {
        putObjectAclEntries(bucket, objectName, generation, defaultObjectAcl(bucket).stream()
                .map(acl -> buildObjectAcl(bucket, objectName, generation, acl.getEntity(), acl.getRole()))
                .toList());
    }

    private void copyObjectAcl(String bucket, String objectName, String fromGeneration, String toGeneration) {
        putObjectAclEntries(bucket, objectName, toGeneration, objectAclEntries(bucket, objectName, fromGeneration)
                .stream()
                .map(acl -> buildObjectAcl(bucket, objectName, toGeneration, acl.getEntity(), acl.getRole()))
                .toList());
    }

    /**
     * Drops a generation's ACL once nothing holds that generation any more: not the live object,
     * not a noncurrent version, not a soft-deleted copy.
     */
    private void releaseObjectAcl(String bucket, String objectName, String generation) {
        if (bucket == null || objectName == null || generation == null) {
            return;
        }
        String key = objectKey(bucket, objectName);
        boolean retained = objectMetaStore.get(key).map(meta -> generation.equals(meta.getGeneration())).orElse(false)
                || objectMetaStore.get(key + "\0" + generation).isPresent()
                || objectMetaStore.get(softDeleteKey(bucket, objectName, generation)).isPresent();
        if (!retained) {
            aclStore.delete(objectAclKey(bucket, objectName, generation));
        }
    }

    /** Runs when a bucket is deleted (or its creation is rolled back); the one ACL path that scans. */
    private void deleteBucketAcls(String bucket) {
        String objectPrefix = objectAclBucketPrefix(bucket);
        String bucketPrefix = bucketAclPrefix(bucket);
        changeDefaultObjectAcl(bucket, current -> {
            String defaultPrefix = defaultAclPrefix(bucket);
            List.copyOf(aclStore.keys()).stream()
                    .filter(k -> k.startsWith(objectPrefix) || k.startsWith(bucketPrefix) || k.startsWith(defaultPrefix))
                    .forEach(aclStore::delete);
            return List.of();
        });
    }

    private List<StoredAcl> defaultObjectAcl(String bucket) {
        return defaultObjectAcls.computeIfAbsent(bucket,
                key -> List.copyOf(aclStore.scan(k -> k.startsWith(defaultAclPrefix(key)))));
    }

    /**
     * Changes a bucket's stored default object ACL and its cached copy together: {@code change}
     * writes the store and returns the new list, given the current one.
     */
    private void changeDefaultObjectAcl(String bucket, UnaryOperator<List<StoredAcl>> change) {
        defaultObjectAcls.compute(bucket, (key, cached) -> List.copyOf(change.apply(cached != null
                ? cached : aclStore.scan(k -> k.startsWith(defaultAclPrefix(key))))));
    }

    private static String bucketAclPrefix(String bucket) {
        return "bacl:" + bucket + ":";
    }

    private static String defaultAclPrefix(String bucket) {
        return "dacl:" + bucket + ":";
    }

    // "The initial value for the default object ACL of every bucket is projectPrivate", which gives
    // project owners and editors OWNER and project viewers READER
    // (https://cloud.google.com/storage/docs/access-control/lists#default).
    private void seedDefaultObjectAcl(GcsBucket bucket) {
        String name = bucket.getName();
        String projectNumber = bucket.getProjectNumber();
        Map<String, String> teamRoles = new LinkedHashMap<>();
        teamRoles.put("owners", "OWNER");
        teamRoles.put("editors", "OWNER");
        teamRoles.put("viewers", "READER");
        defaultObjectAcls.compute(name, (key, stale) -> {
            if (stale != null) {
                stale.forEach(acl -> aclStore.delete(defaultAclPrefix(name) + acl.getEntity()));
            }
            List<StoredAcl> seeded = new ArrayList<>();
            teamRoles.forEach((team, role) -> {
                String entity = "project-" + team + "-" + projectNumber;
                StoredAcl acl = buildAcl("storage#objectAccessControl", name, null, entity, role);
                aclStore.put(defaultAclPrefix(name) + entity, acl);
                seeded.add(acl);
            });
            return List.copyOf(seeded);
        });
    }

    public List<StoredAcl> listBucketAcls(String bucket) {
        requireAclsAllowed(bucket);
        return aclStore.scan(k -> k.startsWith(bucketAclPrefix(bucket)));
    }

    /**
     * Bucket and default object ACL writes hold the bucket lock and check the bucket inside it, so a
     * write cannot land after the bucket's ACLs are dropped and survive into a bucket created again
     * under that name.
     */
    public StoredAcl upsertBucketAcl(String bucket, String entity, String role) {
        requireEntity(entity);
        synchronized (bucketLock(bucket)) {
            requireAclsAllowed(bucket);
            StoredAcl acl = buildAcl("storage#bucketAccessControl", bucket, null, entity, role);
            aclStore.put(bucketAclPrefix(bucket) + entity, acl);
            return acl;
        }
    }

    public StoredAcl getBucketAcl(String bucket, String entity) {
        requireAclsAllowed(bucket);
        return aclStore.get(bucketAclPrefix(bucket) + entity)
                .orElseThrow(() -> GcpException.notFound("ACL not found: " + entity));
    }

    public void deleteBucketAcl(String bucket, String entity) {
        synchronized (bucketLock(bucket)) {
            requireAclsAllowed(bucket);
            aclStore.delete(bucketAclPrefix(bucket) + entity);
        }
    }

    public List<StoredAcl> listDefaultAcls(String bucket) {
        requireAclsAllowed(bucket);
        return new ArrayList<>(defaultObjectAcl(bucket));
    }

    public StoredAcl upsertDefaultAcl(String bucket, String entity, String role) {
        requireEntity(entity);
        synchronized (bucketLock(bucket)) {
            requireAclsAllowed(bucket);
            StoredAcl acl = buildAcl("storage#objectAccessControl", bucket, null, entity, role);
            changeDefaultObjectAcl(bucket, current -> {
                aclStore.put(defaultAclPrefix(bucket) + entity, acl);
                return withEntry(new ArrayList<>(current), acl);
            });
            return acl;
        }
    }

    public StoredAcl getDefaultAcl(String bucket, String entity) {
        requireAclsAllowed(bucket);
        return aclStore.get(defaultAclPrefix(bucket) + entity)
                .orElseThrow(() -> GcpException.notFound("Default ACL not found: " + entity));
    }

    public void deleteDefaultAcl(String bucket, String entity) {
        synchronized (bucketLock(bucket)) {
            requireAclsAllowed(bucket);
            changeDefaultObjectAcl(bucket, current -> {
                aclStore.delete(defaultAclPrefix(bucket) + entity);
                return current.stream().filter(acl -> !entity.equals(acl.getEntity())).toList();
            });
        }
    }

    /**
     * Refuses an objects.patch or objects.update that sets ACLs on a bucket with uniform bucket-level
     * access: a non-empty {@code acl} in the body or a {@code predefinedAcl} parameter. An empty or
     * absent {@code acl} is accepted, and both stay ignored on other buckets.
     */
    public void requireNoObjectAclsOnUniformBucket(String bucket, Map<String, Object> body, String predefinedAcl) {
        boolean setsAcl = body != null && body.get("acl") instanceof List<?> acl && !acl.isEmpty();
        if (setsAcl || predefinedAcl != null) {
            requireAclsAllowed(bucket);
        }
    }

    // "Requests to set, read, or modify bucket and object ACLs fail with 400 Bad Request errors"
    // once uniform bucket-level access is on (https://cloud.google.com/storage/docs/uniform-bucket-level-access);
    // the status codes page lists it under badRequest: "you cannot set ACLs if the requested bucket has
    // uniform bucket-level access enabled."
    private void requireAclsAllowed(String bucket) {
        if (getBucket(bucket).isUniformBucketLevelAccessEnabled()) {
            throw GcpException.invalidArgument("Cannot use ACLs on bucket " + bucket
                    + " because uniform bucket-level access is enabled").withReason("badRequest");
        }
    }

    private static StoredAcl buildObjectAcl(String bucket, String objectName, String generation,
            String entity, String role) {
        StoredAcl acl = buildAcl("storage#objectAccessControl", bucket, objectName, entity, role);
        acl.setGeneration(generation);
        acl.setId(bucket + "/" + objectName + "/" + generation + "/" + entity);
        return acl;
    }

    private static StoredAcl buildAcl(String kind, String bucket, String objectName,
            String entity, String role) {
        StoredAcl acl = new StoredAcl();
        acl.setKind(kind);
        acl.setBucket(bucket);
        acl.setObject(objectName);
        acl.setEntity(entity);
        acl.setRole(role != null ? role : "READER");
        acl.setEtag("CAE=");
        if (entity != null && entity.startsWith("user:")) {
            acl.setEmail(entity.substring("user:".length()));
        }
        if (entity != null) {
            Matcher projectTeam = PROJECT_TEAM_ENTITY.matcher(entity);
            if (projectTeam.matches()) {
                acl.setProjectTeam(Map.of("projectNumber", projectTeam.group(2), "team", projectTeam.group(1)));
            }
        }
        acl.setId(bucket + (objectName != null ? "/" + objectName : "") + "/" + entity);
        return acl;
    }

    public String startStreamingUpload(GcsObjectMeta object, GcsObjectPreconditions preconditions,
            Long expectedSize, Integer expectedCrc32c, byte[] expectedMd5) {
        if (bucketStore.get(object.getBucket()).isEmpty()) {
            throw GcpException.notFound("Bucket not found: " + object.getBucket());
        }
        String uploadId = UUID.randomUUID().toString();
        streamingUploads.put(uploadId, new GcsStreamingUpload(
                object, preconditions, expectedSize, expectedCrc32c, expectedMd5));
        return uploadId;
    }

    public GcsStreamingUpload getStreamingUpload(String uploadId) {
        GcsStreamingUpload upload = streamingUploads.get(uploadId);
        if (upload == null) {
            throw GcpException.notFound("Streaming upload not found: " + uploadId);
        }
        return upload;
    }

    void abortStreamingUpload(String uploadId) {
        streamingUploads.remove(uploadId);
    }

    // Held under the session's own monitor, the one append, finalizeStreamingUpload and the idle
    // sweep take, so a cancel and a finalization cannot both win, and a writer that looked the
    // session up before the cancel fails when it takes the monitor. A finalized session is dropped
    // too and its object stays, as the storage testbench's CancelResumableWrite does.
    public void cancelStreamingUpload(String uploadId) {
        GcsStreamingUpload upload = getStreamingUpload(uploadId);
        synchronized (upload) {
            if (upload.isEvicted() || upload.isCancelled()) {
                throw GcpException.notFound("Streaming upload not found: " + uploadId);
            }
            upload.markCancelled();
            streamingUploads.remove(uploadId, upload);
            LOG.debugf("cancelStreamingUpload uploadId=%s", uploadId);
        }
    }

    int streamingUploadCount() {
        return streamingUploads.size();
    }

    // Both upload maps are keyed by upload id and, before this, were only ever cleared by an
    // explicit terminal event: a finalize, an abort, or (for non-resumable gRPC streams) a
    // stream close. A client that starts an upload and disappears left its buffered bytes
    // resident for the lifetime of the process, on either transport. Sweeping the two together
    // keeps REST and gRPC from diverging again.
    //
    // `nowMillis` is a parameter rather than a clock read so the sweep is directly testable.
    //
    // Both loops take the same monitor the matching write path holds, but that alone is not
    // enough for the streaming case: GcsGrpcController looks a session up and only then
    // synchronizes on it, so the sweep can remove the map entry in between and leave the writer
    // holding a live reference to an orphaned session. Marking the session evicted under its own
    // monitor closes that window, because the writer has to take the same monitor to append. The
    // resumable path needs no equivalent, since applyResumableChunk reads the map inside the
    // lock and so simply sees the session gone. Returns the number of sessions dropped.
    int evictExpiredUploadSessions(long nowMillis, long idleTimeoutMillis) {
        if (idleTimeoutMillis <= 0) {
            return 0;
        }
        long cutoff = nowMillis - idleTimeoutMillis;
        int evicted = 0;

        for (String uploadId : List.copyOf(resumableUploads.keySet())) {
            synchronized (uploadLock(uploadId)) {
                ResumableUpload upload = resumableUploads.get(uploadId);
                if (upload != null && upload.lastTouchedMillis() < cutoff) {
                    resumableUploads.remove(uploadId);
                    evicted++;
                }
            }
        }

        for (Map.Entry<String, GcsStreamingUpload> entry : streamingUploads.entrySet()) {
            GcsStreamingUpload upload = entry.getValue();
            synchronized (upload) {
                if (upload.lastTouchedMillis() < cutoff) {
                    upload.markEvicted();
                    streamingUploads.remove(entry.getKey(), upload);
                    evicted++;
                }
            }
        }

        if (evicted > 0) {
            LOG.debugf("Evicted %d idle upload session(s) idle longer than %dms", evicted, idleTimeoutMillis);
        }
        return evicted;
    }

    public GcsObjectMeta finalizeStreamingUpload(String uploadId, String baseUrl) {
        GcsStreamingUpload upload = getStreamingUpload(uploadId);
        synchronized (upload) {
            if (upload.isEvicted() || upload.isCancelled()) {
                throw GcpException.notFound("Streaming upload not found: " + uploadId);
            }
            if (upload.finalizedObject() != null) {
                return upload.finalizedObject();
            }
            byte[] data = upload.data();
            if (upload.expectedSize() != null && upload.expectedSize() != data.length) {
                throw GcpException.outOfRange("Uploaded size does not match object_size: " + data.length);
            }
            GcsObjectMeta input = upload.object();
            GcsObjectMeta stored = putObject(input.getBucket(), input.getName(), input.getContentType(), data,
                    GcsCustomerEncryption.none(), input.getMetadata(), input, upload.preconditions(), baseUrl);
            upload.finalizeWith(stored);
            return stored;
        }
    }

    public String startResumableUpload(String bucket, String objectName, String contentType,
            GcsCustomerEncryption customerEncryption, Map<String, String> metadata) {
        return startResumableUpload(bucket, objectName, contentType, customerEncryption, metadata,
                GcsObjectPreconditions.NONE);
    }

    public String startResumableUpload(String bucket, String objectName, String contentType,
            GcsCustomerEncryption customerEncryption, GcsObjectPreconditions preconditions) {
        return startResumableUpload(bucket, objectName, contentType, customerEncryption, null, preconditions);
    }

    public String startResumableUpload(String bucket, String objectName, String contentType,
            GcsCustomerEncryption customerEncryption, Map<String, String> metadata,
            GcsObjectPreconditions preconditions) {
        return startResumableUpload(bucket, objectName, contentType, customerEncryption, metadata, null,
                preconditions);
    }

    public String startResumableUpload(String bucket, String objectName, String contentType,
            GcsCustomerEncryption customerEncryption, Map<String, String> metadata,
            GcsObjectMeta systemMetadata, GcsObjectPreconditions preconditions) {
        return startResumableUpload(bucket, objectName, contentType, customerEncryption, metadata,
                systemMetadata, preconditions, true);
    }

    public String startResumableUpload(String bucket, String objectName, String contentType,
            GcsCustomerEncryption customerEncryption, Map<String, String> metadata,
            GcsObjectMeta systemMetadata, GcsObjectPreconditions preconditions,
            boolean overwriteAuthorized) {
        synchronized (objectLock(bucket, objectName)) {
            if (getLiveObjectMeta(bucket, objectName).isPresent()) {
                requireResumableOverwritePermission(overwriteAuthorized);
            }
            return startResumableUploadLocked(bucket, objectName, contentType, customerEncryption, metadata,
                    systemMetadata, preconditions, overwriteAuthorized);
        }
    }

    private String startResumableUploadLocked(String bucket, String objectName, String contentType,
            GcsCustomerEncryption customerEncryption, Map<String, String> metadata,
            GcsObjectMeta systemMetadata, GcsObjectPreconditions preconditions,
            boolean overwriteAuthorized) {
        LOG.debugf("startResumableUpload bucket=%s name=%s contentType=%s", bucket, objectName, contentType);
        GcsBucket bucketInstance = bucketStore.get(bucket).orElse(null);
        if (bucketInstance == null) {
            LOG.warnf("startResumableUpload failed: bucket not found bucket=%s", bucket);
            throw GcpException.notFound("Bucket not found: " + bucket);
        }
        String uploadId = UUID.randomUUID().toString();
        resumableUploads.put(uploadId, new ResumableUpload(bucket, objectName, contentType,
                customerEncryption.metadata(), metadata, systemMetadata, preconditions, bucketInstance,
                new byte[0], null, System.currentTimeMillis(), overwriteAuthorized));
        LOG.debugf("startResumableUpload uploadId=%s", uploadId);
        return uploadId;
    }

	public ResumableUpload findResumableUpload(String uploadId) {
		return resumableUploads.get(uploadId);
	}

    // Every chunk of one session is handled under the same lock, so a retry that overlaps
    // finalization waits and then replays the stored metadata instead of uploading twice.
    public ResumableChunkOutcome applyResumableChunk(String uploadId, GcsContentRange range, byte[] data,
            String baseUrl) {
        synchronized (uploadLock(uploadId)) {
            CompletedResumableUpload completed = completedResumableUploads.get(uploadId);
            if (completed != null) {
                return ResumableChunkOutcome.completed(completed.meta());
            }
            ResumableUpload upload = resumableUploads.get(uploadId);
            if (upload == null) {
                LOG.warnf("applyResumableChunk failed: upload not found uploadId=%s", uploadId);
                throw GcpException.notFound("Resumable upload not found: " + uploadId);
            }
            requireActiveResumableBucket(uploadId, upload);
            if (range == null) {
                byte[] combined = appendChunk(upload, upload.data().length, data);
                validateResumableTotalSize(upload, (long) combined.length);
                return ResumableChunkOutcome.completed(
                        finishResumableUpload(uploadId, upload, combined, baseUrl));
            }
            if (range.statusQuery()) {
                validateResumableTotalSize(upload, range.totalSize());
                byte[] received = upload.data();
                if (range.totalSize() != null && received.length == range.totalSize()) {
                    return ResumableChunkOutcome.completed(
                            finishResumableUpload(uploadId, upload, received, baseUrl));
                }
                return ResumableChunkOutcome.incomplete(received.length);
            }
            validateResumableTotalSize(upload, range.totalSize());
            byte[] combined = appendChunk(upload, range.start(), data);
            if (range.totalSize() == null || range.end() + 1 < range.totalSize()) {
                resumableUploads.put(uploadId, new ResumableUpload(
                        upload.bucket(), upload.objectName(), upload.contentType(), upload.customerEncryption(),
                        upload.metadata(), upload.systemMetadata(), upload.preconditions(),
                        upload.bucketInstance(), combined,
                        upload.totalSize() != null ? upload.totalSize() : range.totalSize(),
                        System.currentTimeMillis(), upload.overwriteAuthorized()));
                return ResumableChunkOutcome.incomplete(combined.length);
            }
            if (combined.length != range.totalSize()) {
                throw GcpException.invalidArgument(
                        "Content-Range total size does not match uploaded bytes: " + range.totalSize());
            }
            return ResumableChunkOutcome.completed(
                    finishResumableUpload(uploadId, upload, combined, baseUrl));
        }
    }

    // Held under the same session lock as applyResumableChunk and the idle sweep, so a cancel
    // and a final chunk cannot both win: whichever runs second finds the session gone. A
    // completed session is no longer active and is left to replay its object.
    public void cancelResumableUpload(String uploadId) {
        synchronized (uploadLock(uploadId)) {
            ResumableUpload upload = resumableUploads.get(uploadId);
            if (upload == null) {
                throw GcpException.notFound("Resumable upload not found: " + uploadId);
            }
            requireActiveResumableBucket(uploadId, upload);
            resumableUploads.remove(uploadId, upload);
            LOG.debugf("cancelResumableUpload uploadId=%s", uploadId);
        }
    }

    private void requireActiveResumableBucket(String uploadId, ResumableUpload upload) {
        synchronized (bucketLock(upload.bucket())) {
            if (bucketStore.get(upload.bucket()).orElse(null) != upload.bucketInstance()) {
                resumableUploads.remove(uploadId, upload);
                throw GcpException.notFound("Resumable upload not found: " + uploadId);
            }
        }
    }

    // A session belongs to the bucket it was started for, so a session URI rewritten to name
    // another bucket is answered like an unknown session. The bucket never changes for an
    // upload id, and a finished session is recorded before the active one is dropped, so
    // reading the active map first needs no lock.
    public void requireResumableUploadBucket(String bucket, String uploadId) {
        ResumableUpload upload = resumableUploads.get(uploadId);
        CompletedResumableUpload completed = upload == null ? completedResumableUploads.get(uploadId) : null;
        String sessionBucket = upload != null ? upload.bucket() : completed != null ? completed.bucket() : null;
        if (sessionBucket != null && !sessionBucket.equals(bucket)) {
            LOG.debugf("resumable upload request names bucket %s, not the session's bucket", bucket);
            throw GcpException.notFound("Resumable upload not found: " + uploadId);
        }
    }

    CompletedResumableUpload completedResumableUpload(String uploadId) {
        return completedResumableUploads.get(uploadId);
    }

    // The completed session is recorded before the active one is dropped. Callers rely on
    // that order: a miss on the active map means the completed entry is already visible.
    private GcsObjectMeta finishResumableUpload(String uploadId, ResumableUpload upload, byte[] data,
            String baseUrl) {
        Runnable sessionOverwritePermission = () -> requireResumableOverwritePermission(
                upload.overwriteAuthorized());
        GcsObjectMeta meta;
        synchronized (bucketLock(upload.bucket())) {
            if (bucketStore.get(upload.bucket()).orElse(null) != upload.bucketInstance()) {
                resumableUploads.remove(uploadId, upload);
                throw GcpException.notFound("Resumable upload not found: " + uploadId);
            }
            meta = putObject(upload.bucket(), upload.objectName(), upload.contentType(), data,
                    GcsCustomerEncryption.fromMetadata(upload.customerEncryption()), upload.metadata(),
                    upload.systemMetadata(), upload.preconditions(), baseUrl, sessionOverwritePermission);
        }
        completedResumableUploads.put(uploadId,
                new CompletedResumableUpload(upload.bucket(), upload.objectName(), meta));
        resumableUploads.remove(uploadId);
        LOG.debugf("finishResumableUpload uploadId=%s size=%d", uploadId, data.length);
        return meta;
    }

    private static void requireResumableOverwritePermission(boolean overwriteAuthorized) {
        if (!overwriteAuthorized) {
            throw GcpException.permissionDenied(
                    "Resumable upload session is not authorized to replace an existing object");
        }
    }

    // GCS stamps effectiveTime when a retention policy is applied, not only when it is
    // locked. Clients display it, and a lock compares against it.
    private Map<String, Object> withEffectiveTime(Map<String, Object> retentionPolicy) {
        if (retentionPolicy == null) {
            return null;
        }
        Map<String, Object> copy = new java.util.LinkedHashMap<>(retentionPolicy);
        // Server-determined per the storage/v1 discovery document, so a client-supplied
        // value is replaced rather than preserved.
        copy.put("effectiveTime", nowTimestamp());
        return copy;
    }

    private static void validateResumableTotalSize(ResumableUpload upload, Long totalSize) {
        if (upload.totalSize() != null && totalSize != null && !upload.totalSize().equals(totalSize)) {
            throw GcpException.invalidArgument(
                    "Content-Range total size does not match previous chunks: " + totalSize);
        }
    }

    private static byte[] appendChunk(ResumableUpload upload, long start, byte[] data) {
        byte[] existing = upload.data();
        if (start > existing.length) {
            // Real GCS serves this one as text/plain. The Java SDK sniffs that content type to
            // recognize the offset gap (JsonResumableSessionPutTask) and fails fast, so a JSON
            // body would make it spend its whole retry budget on an error that never clears.
            // The double space after "Invalid request." is what the live service sends.
            throw GcpException.unavailable("Invalid request.  According to the Content-Range header, the upload offset is "
                    + start + " byte(s), which exceeds already uploaded size of " + existing.length + " byte(s).")
                    .asPlainText();
        }
        if (start + data.length <= existing.length) {
            return existing;
        }
        if (start != existing.length) {
            throw GcpException.invalidArgument("Content-Range start does not match uploaded bytes: " + start);
        }
        byte[] combined = new byte[existing.length + data.length];
        System.arraycopy(existing, 0, combined, 0, existing.length);
        System.arraycopy(data, 0, combined, existing.length, data.length);
        return combined;
    }

    // ── Notifications ──────────────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    public StoredNotification createNotification(String bucket, Map<String, Object> body) {
        LOG.infof("createNotification bucket=%s", bucket);
        getBucket(bucket);
        String prefix = bucket + ":";
        int nextId = (int) notificationStore.scan(k -> k.startsWith(prefix)).size() + 1;
        String id = String.valueOf(nextId);

        StoredNotification notif = new StoredNotification();
        notif.setId(id);
        notif.setTopic((String) body.get("topic"));
        String fmt = (String) body.get("payload_format");
        if (fmt != null) notif.setPayloadFormat(fmt);
        if (body.containsKey("event_types")) {
            notif.setEventTypes((List<String>) body.get("event_types"));
        }
        if (body.containsKey("custom_attributes")) {
            notif.setCustomAttributes((Map<String, String>) body.get("custom_attributes"));
        }
        if (body.containsKey("object_name_prefix")) {
            notif.setObjectNamePrefix((String) body.get("object_name_prefix"));
        }
        notif.setSelfLink(config != null
                ? config.baseUrl() + "/storage/v1/b/" + bucket + "/notificationConfigs/" + id
                : "/storage/v1/b/" + bucket + "/notificationConfigs/" + id);
        notificationStore.put(prefix + id, notif);
        return notif;
    }

    public StoredNotification getNotification(String bucket, String notificationId) {
        LOG.debugf("getNotification bucket=%s id=%s", bucket, notificationId);
        return notificationStore.get(bucket + ":" + notificationId)
                .orElseThrow(() -> GcpException.notFound(
                        "Notification not found: " + notificationId));
    }

    public List<StoredNotification> listNotifications(String bucket) {
        LOG.debugf("listNotifications bucket=%s", bucket);
        String prefix = bucket + ":";
        return notificationStore.scan(k -> k.startsWith(prefix));
    }

    public void deleteNotification(String bucket, String notificationId) {
        LOG.infof("deleteNotification bucket=%s id=%s", bucket, notificationId);
        String key = bucket + ":" + notificationId;
        if (notificationStore.get(key).isEmpty()) {
            throw GcpException.notFound("Notification not found: " + notificationId);
        }
        notificationStore.delete(key);
    }

    private void publishNotificationEvent(String bucket, String objectName,
            GcsObjectMeta meta, String eventType) {
        publishNotificationEvent(bucket, objectName, meta, eventType, Map.of());
    }

    /**
     * Publishes one event to each matching notification config with the attributes "contained in
     * all notifications" (https://cloud.google.com/storage/docs/pubsub-notifications#attributes),
     * the config's custom attributes, and the replacement attributes in {@code extraAttributes}.
     */
    private void publishNotificationEvent(String bucket, String objectName,
            GcsObjectMeta meta, String eventType, Map<String, String> extraAttributes) {
        if (pubSubService == null) return;
        String prefix = bucket + ":";
        List<StoredNotification> notifications = notificationStore.scan(k -> k.startsWith(prefix));
        if (notifications.isEmpty()) return;
        String eventTime = nowTimestamp();

        for (StoredNotification notif : notifications) {
            // event_types: "If empty, sent notifications for all event types." (storage v1 discovery)
            if (notif.getEventTypes() != null && !notif.getEventTypes().isEmpty()
                    && !notif.getEventTypes().contains(eventType)) {
                continue;
            }
            String namePrefix = notif.getObjectNamePrefix();
            if (namePrefix != null && !namePrefix.isBlank() && !objectName.startsWith(namePrefix)) {
                continue;
            }
            try {
                PubsubMessage.Builder msg = PubsubMessage.newBuilder();
                if (notif.getCustomAttributes() != null) {
                    msg.putAllAttributes(notif.getCustomAttributes());
                }
                msg.putAttributes("notificationConfig",
                                "projects/_/buckets/" + bucket + "/notificationConfigs/" + notif.getId())
                        .putAttributes("eventType", eventType)
                        .putAttributes("payloadFormat", notif.getPayloadFormat() != null
                                ? notif.getPayloadFormat() : "JSON_API_V1")
                        .putAttributes("bucketId", bucket)
                        .putAttributes("objectId", objectName)
                        .putAttributes("objectGeneration",
                                meta.getGeneration() != null ? meta.getGeneration() : "0")
                        .putAttributes("eventTime", eventTime)
                        .putAllAttributes(extraAttributes);

                if ("JSON_API_V1".equals(notif.getPayloadFormat()) || notif.getPayloadFormat() == null) {
                    byte[] payload = MAPPER.writeValueAsBytes(meta);
                    msg.setData(ByteString.copyFrom(payload));
                }

                String topic = notif.getTopic();
                if (topic.startsWith("//pubsub.googleapis.com/")) {
                    topic = topic.substring("//pubsub.googleapis.com/".length());
                }
                pubSubService.publish(topic, List.of(msg.build()));
            } catch (Exception e) {
                LOG.warnf("Failed to publish GCS notification event bucket=%s object=%s topic=%s: %s",
                        bucket, objectName, notif.getTopic(), e.getMessage());
            }
        }
    }

    public Optional<GcsBucket> findBucket(String name) {
        return bucketStore.get(name).map(this::withProjectDefaults);
    }

    public GcsBucket lockRetentionPolicy(String bucket, Long ifMetagenerationMatch) {
        LOG.debugf("lockRetentionPolicy bucket=%s", bucket);
        synchronized (bucketLock(bucket)) {
            GcsBucket b = getBucket(bucket);
            long current = b.getMetageneration() != null ? Long.parseLong(b.getMetageneration()) : 1;
            if (ifMetagenerationMatch != null && current != ifMetagenerationMatch) {
                throw GcpException.conditionNotMet(
                        "ifMetagenerationMatch: " + current + " != " + ifMetagenerationMatch);
            }
            Map<String, Object> rp = b.getRetentionPolicy();
            if (rp == null) {
                rp = new java.util.LinkedHashMap<>();
            }
            rp.put("isLocked", true);
            if (!rp.containsKey("effectiveTime")) {
                rp.put("effectiveTime", nowTimestamp());
            }
            b.setRetentionPolicy(rp);
            b.setMetageneration(String.valueOf(current + 1));
            b.setUpdated(nowTimestamp());
            bucketStore.put(bucket, b);
            return b;
        }
    }

    private void checkObjectMutable(GcsObjectMeta meta) {
        if (Boolean.TRUE.equals(meta.getTemporaryHold())) {
            throw new GcsResourceException(GcsResourceException.Failure.OBJECT_HELD, GcpException.permissionDenied(
                    "Object '" + meta.getName() + "' is under a temporary hold."));
        }
        if (Boolean.TRUE.equals(meta.getEventBasedHold())) {
            throw new GcsResourceException(GcsResourceException.Failure.OBJECT_HELD, GcpException.permissionDenied(
                    "Object '" + meta.getName() + "' is under an event-based hold."));
        }
        if (meta.getRetentionExpirationTime() != null) {
            Instant expiry = Instant.parse(meta.getRetentionExpirationTime());
            if (Instant.now().isBefore(expiry)) {
                throw new GcsResourceException(GcsResourceException.Failure.RETENTION_POLICY, GcpException.permissionDenied(
                        "Object '" + meta.getName() + "' is subject to the bucket's retention policy "
                        + "and cannot be deleted or overwritten until "
                        + meta.getRetentionExpirationTime()));
            }
        }
    }

    private String computeRetentionExpiry(String bucket, String timeCreated) {
        return bucketStore.get(bucket).map(b -> {
            if (b.getRetentionPolicy() == null) {
                return null;
            }
            Object period = b.getRetentionPolicy().get("retentionPeriod");
            if (period == null) {
                return null;
            }
            long seconds = period instanceof Number n ? n.longValue() : Long.parseLong(period.toString());
            return Instant.parse(timeCreated).plusSeconds(seconds)
                    .truncatedTo(ChronoUnit.MICROS).toString();
        }).orElse(null);
    }

    /**
     * Current time as an RFC 3339 string with at most microsecond precision.
     * GCS timestamps are microsecond-resolution; emitting nanoseconds makes
     * clients (e.g. the gcloud CLI) warn and truncate.
     */
    private static String nowTimestamp() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS).toString();
    }

    private boolean isVersioningEnabled(String bucketName) {
        return bucketStore.get(bucketName)
                .map(b -> {
                    if (b.getVersioning() == null) {
                        return false;
                    }
                    Object enabled = b.getVersioning().get("enabled");
                    return Boolean.TRUE.equals(enabled);
                })
                .orElse(false);
    }

    private Optional<GcsObjectMeta> getLiveObjectMeta(String bucket, String objectName) {
        String key = objectKey(bucket, objectName);
        return objectMetaStore.get(key)
                .filter(meta -> isReadableLiveObject(key, meta));
    }

    public boolean objectExists(String bucket, String objectName) {
        return getLiveObjectMeta(bucket, objectName).isPresent();
    }

    private boolean isReadableLiveObject(String key, GcsObjectMeta meta) {
        if (meta.getTimeDeleted() != null) {
            return false;
        }
        if (objectDataStore.get(key).isPresent()) {
            return true;
        }
        LOG.warnf("Removing stale GCS object metadata without data bucket=%s name=%s generation=%s",
                meta.getBucket(), meta.getName(), meta.getGeneration());
        objectMetaStore.delete(key);
        releaseObjectAcl(meta.getBucket(), meta.getName(), meta.getGeneration());
        return false;
    }

    /**
     * Keeps the archived download URL's host and encoded path and names the restored generation.
     * Object names are percent-encoded in links, so the first {@code ?} starts the query. Records
     * without a {@code mediaLink} fall back to the {@code selfLink}.
     */
    private static String restoredMediaLink(GcsObjectMeta archived, String restoredGeneration) {
        String base;
        String mediaLink = archived.getMediaLink();
        if (mediaLink != null && !mediaLink.isBlank()) {
            int query = mediaLink.indexOf('?');
            base = query >= 0 ? mediaLink.substring(0, query) : mediaLink;
        } else {
            base = archived.getSelfLink();
        }
        if (base == null) {
            return null;
        }
        return base + "?alt=media&generation=" + restoredGeneration;
    }

    private static GcsObjectMeta cloneMeta(GcsObjectMeta src) {
        GcsObjectMeta copy = new GcsObjectMeta();
        copy.setKind(src.getKind());
        copy.setId(src.getId());
        copy.setName(src.getName());
        copy.setBucket(src.getBucket());
        copy.setGeneration(src.getGeneration());
        copy.setMetageneration(src.getMetageneration());
        copy.setContentType(src.getContentType());
        copy.setStorageClass(src.getStorageClass());
        copy.setSize(src.getSize());
        copy.setTimeCreated(src.getTimeCreated());
        copy.setUpdated(src.getUpdated());
        copy.setCrc32c(src.getCrc32c());
        copy.setMd5Hash(src.getMd5Hash());
        copy.setComponentCount(src.getComponentCount());
        copy.setMediaLink(src.getMediaLink());
        copy.setSelfLink(src.getSelfLink());
        copy.setEtag(src.getEtag());
        copy.setContentDisposition(src.getContentDisposition());
        copy.setContentEncoding(src.getContentEncoding());
        copy.setContentLanguage(src.getContentLanguage());
        copy.setCacheControl(src.getCacheControl());
        copy.setMetadata(src.getMetadata());
        copy.setCustomerEncryption(src.getCustomerEncryption());
        copy.setTimeDeleted(src.getTimeDeleted());
        copy.setIsLatest(src.getIsLatest());
        copy.setTemporaryHold(src.getTemporaryHold());
        copy.setEventBasedHold(src.getEventBasedHold());
        copy.setRetentionExpirationTime(src.getRetentionExpirationTime());
        copy.setCustomTime(src.getCustomTime());
        copy.setSoftDeleteTime(src.getSoftDeleteTime());
        copy.setHardDeleteTime(src.getHardDeleteTime());
        return copy;
    }

    private static Object[] createObjectLocks() {
        Object[] locks = new Object[OBJECT_LOCK_COUNT];
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new Object();
        }
        return locks;
    }

    private Object uploadLock(String uploadId) {
        return uploadLocks[Math.floorMod(uploadId.hashCode(), uploadLocks.length)];
    }

    private Object objectLock(String bucket, String objectName) {
        return objectLocks[objectLockIndex(bucket, objectName)];
    }

    private Object bucketLock(String bucket) {
        return bucketLocks[Math.floorMod(bucket.hashCode(), bucketLocks.length)];
    }

    private int objectLockIndex(String bucket, String objectName) {
        return Math.floorMod(objectKey(bucket, objectName).hashCode(), objectLocks.length);
    }

    private long maxGeneration() {
        Stream<String> objects = objectMetaStore.scan(key -> true).stream().map(GcsObjectMeta::getGeneration);
        Stream<String> buckets = bucketStore.scan(key -> true).stream().map(GcsBucket::getGeneration);
        Stream<String> softDeletedBuckets = softDeletedBucketStore.scan(key -> true).stream()
                .map(deleted -> deleted.getBucket().getGeneration());
        return Stream.of(objects, buckets, softDeletedBuckets)
                .flatMap(generations -> generations)
                .filter(generation -> generation != null)
                .mapToLong(Long::parseLong)
                .max()
                .orElse(0);
    }

    private long nextGeneration() {
        return generationSequence.updateAndGet(previous -> Math.max(previous + 1, System.currentTimeMillis()));
    }

    private static String objectKey(String bucket, String objectName) {
        if (objectName.indexOf('\0') >= 0) {
            String encodedName = Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(objectName.getBytes(StandardCharsets.UTF_8));
            return bucket + "\0\0" + encodedName;
        }
        return bucket + "\0" + objectName;
    }

    private static String legacyObjectKey(String bucket, String objectName) {
        return bucket + "\0" + objectName;
    }

    private static String urlEncode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    static String computeCrc32c(byte[] data) {
        CRC32C crc = new CRC32C();
        crc.update(data);
        ByteBuffer buf = ByteBuffer.allocate(4);
        buf.putInt((int) crc.getValue());
        return Base64.getEncoder().encodeToString(buf.array());
    }

    static String computeMd5(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            return Base64.getEncoder().encodeToString(md.digest(data));
        } catch (NoSuchAlgorithmException e) {
            return "";
        }
    }
}
