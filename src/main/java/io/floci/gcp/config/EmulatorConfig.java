package io.floci.gcp.config;

import io.floci.core.config.CoreDnsConfig;
import io.floci.core.config.CoreDockerConfig;
import io.floci.core.config.CoreInitHooksConfig;
import io.floci.core.config.CoreStorageConfig;
import io.floci.core.config.CoreTlsConfig;
import io.floci.core.config.FlociCoreConfig;
import io.quarkus.runtime.configuration.DurationConverter;
import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithConverter;
import io.smallrye.config.WithDefault;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

@ConfigMapping(prefix = "floci-gcp")
public interface EmulatorConfig extends FlociCoreConfig {

    @Override
    @WithDefault("4588")
    int port();

    @Override
    @WithDefault("http://localhost:4588")
    String baseUrl();

    @Override
    Optional<String> hostname();

    @WithDefault("floci-local")
    String defaultProjectId();

    @WithDefault("/etc/floci-gcp/startup.yaml")
    String startupConfigPath();

    @WithDefault("512")
    int maxRequestSize();

    /** The largest gRPC request message, in bytes; the default covers Pub/Sub's 10 MB publish requests. */
    @WithDefault("10485760")
    int maxGrpcMessageSize();

    default String effectiveBaseUrl() {
        return hostname()
                .map(h -> baseUrl().replaceFirst("://[^:/]+(:\\d+)?", "://" + h + "$1"))
                .orElse(baseUrl());
    }

    /**
     * TLS settings. When {@code tls().enabled()} is true the TlsProxyServer serves HTTP and
     * HTTPS on the same public {@link #port()}.
     */
    @Override
    TlsConfig tls();

    @Override
    DnsConfig dns();

    @Override
    StorageConfig storage();

    ProjectsConfig projects();

    ServicesConfig services();

    @Override
    DockerConfig docker();

    @Override
    InitHooksConfig initHooks();

    LocationsConfig locations();

    interface LocationsConfig {
        /**
         * When true, reject locations that are not in the bundled GCP location catalog on regional
         * create/list calls, and location combinations that cannot exist (such as a Cloud SQL zone
         * outside the instance region), with INVALID_ARGUMENT. Env: FLOCI_GCP_LOCATIONS_STRICT
         */
        @WithDefault("false")
        boolean strict();
    }

    /**
     * Core's TLS keys. {@code tls.https-port} (default 443) is the additional port the TLS proxy binds for HTTPS,
     * alongside the public port: GCP SDKs and gcloud default to {@code https://} on 443. Set it to {@code 0} to
     * disable the extra binding. Env: FLOCI_GCP_TLS_HTTPS_PORT
     */
    interface TlsConfig extends CoreTlsConfig {
    }

    /**
     * Core's DNS keys. When {@code dns.container-fallback-enabled} is true (default), the
     * {@code dns.container-fallback-servers} are appended after floci-gcp's embedded DNS to every spawned container's
     * {@code HostConfig.Dns}, so public hostnames still resolve if the embedded forwarder cannot answer. Disable it in
     * offline networks where the public resolvers are unreachable.
     */
    interface DnsConfig extends CoreDnsConfig {
    }

    /** Core's storage keys, with floci-gcp's default host path. */
    interface StorageConfig extends CoreStorageConfig {
        /** The path on the host machine where data is stored. Useful for Docker-in-Docker. */
        @Override
        @WithDefault("./data")
        String hostPersistentPath();

        StorageServicesConfig services();
    }

    /** Per-service overrides of the storage mode and hybrid flush interval. */
    interface StorageServicesConfig {
        ServiceStorageConfig bigtable();
    }

    interface ServiceStorageConfig {
        /**
         * Storage mode of the service's stores; empty follows {@code floci-gcp.storage.mode}.
         * Supported modes: memory, persistent, hybrid, wal
         */
        Optional<String> mode();

        /**
         * Flush interval of the service's hybrid stores, as a duration ({@code PT5S}, {@code 5s}, {@code 500ms});
         * empty uses {@code floci-gcp.storage.hybrid.flush-interval}.
         */
        @WithConverter(DurationConverter.class)
        Optional<Duration> flushInterval();
    }

    interface ComputeServiceConfig {
        @WithDefault("true")
        boolean enabled();
        @WithDefault("50")
        long operationDelayMs();
        /**
         * Optional allow-list of Compute regions. Absent or empty serves the full bundled
         * location catalog. Env: FLOCI_GCP_SERVICES_COMPUTE_REGIONS
         */
        Optional<List<String>> regions();
        /**
         * Keeps instances in memory without Docker containers. Containers are opt-in while the runtime matures.
         * Env: FLOCI_GCP_SERVICES_COMPUTE_MOCK
         */
        @WithDefault("true")
        boolean mock();
        /**
         * Boot instance containers with systemd, as a VM does. Off, or on a Docker host that cannot, instances run
         * the bare image with an idle process. Env: FLOCI_GCP_SERVICES_COMPUTE_SYSTEMD
         */
        @WithDefault("true")
        boolean systemd();
        /** Docker image for boot images the catalog does not map. Env: FLOCI_GCP_SERVICES_COMPUTE_DEFAULT_IMAGE */
        @WithDefault("debian:12")
        String defaultImage();
        /** JSON file that replaces the bundled image catalog. Env: FLOCI_GCP_SERVICES_COMPUTE_IMAGE_CATALOG_PATH */
        Optional<String> imageCatalogPath();
        /** Docker network for instance containers; falls back to floci-gcp.docker.network. */
        Optional<String> dockerNetwork();
        /** Bounds each instance container by its machine type's vCPUs and memory. */
        @WithDefault("true")
        boolean instanceResourceLimits();
        /**
         * Honours {@code securityContext.privileged} in a {@code gce-container-declaration}, and installs Docker in
         * instances whose boot image ships it, as Container-Optimized OS does. Off by default: root in either is
         * effectively root on the Docker host, not only in the emulated VM.
         * Env: FLOCI_GCP_SERVICES_COMPUTE_ALLOW_PRIVILEGED_CONTAINERS
         */
        @WithDefault("false")
        boolean allowPrivilegedContainers();
        /**
         * At startup, restarts containers of RUNNING instances, stops running containers of TERMINATED instances
         * and removes those of deleted instances.
         */
        @WithDefault("true")
        boolean reconcileContainersOnStartup();
        /** Longest an operation waits for its container before the instance continues without one. */
        @WithDefault("5m")
        Duration launchTimeout();
        /** Longest a startup script may run before it is reported as timed out and left running. */
        @WithDefault("30m")
        Duration startupScriptTimeout();
        /** Longest stop and delete wait for the shutdown scripts before stopping the container. */
        @WithDefault("90s")
        Duration shutdownScriptTimeout();
        MetadataServerConfig metadataServer();

        interface MetadataServerConfig {
            /**
             * Serves the GCE metadata server under /computeMetadata/v1 on the main port, and points instance
             * containers at it with GCE_METADATA_HOST. Also serves the pods of GKE clusters with a workload
             * identity pool. Env: FLOCI_GCP_SERVICES_COMPUTE_METADATA_SERVER_ENABLED
             */
            @WithDefault("true")
            boolean enabled();
            /** Longest a wait_for_change request blocks when it names no timeout_sec. */
            @WithDefault("300s")
            Duration defaultWaitTimeout();
        }
    }

    interface ServicesConfig {

        ComputeServiceConfig compute();

        GcsServiceConfig gcs();

        PubSubServiceConfig pubsub();

        FirestoreServiceConfig firestore();

        DatastoreServiceConfig datastore();

        BigtableServiceConfig bigtable();

        IamServiceConfig iam();

        IamCredentialsServiceConfig iamcredentials();

		StsServiceConfig sts();

        SecretManagerServiceConfig secretmanager();

        LoggingServiceConfig logging();

        CloudKmsServiceConfig kms();

        KafkaServiceConfig kafka();

        CloudSqlServiceConfig cloudsql();

        CloudTasksServiceConfig cloudtasks();

        CloudRunServiceConfig cloudrun();

        CloudFunctionsServiceConfig cloudfunctions();

        MonitoringServiceConfig monitoring();

        SchedulerServiceConfig scheduler();

        EventarcServiceConfig eventarc();

        GkeServiceConfig gke();

        ServiceUsageServiceConfig serviceusage();

        ResourceManagerServiceConfig resourcemanager();

        CloudBillingServiceConfig cloudbilling();

        BillingBudgetsServiceConfig billingbudgets();

        ServiceNetworkingServiceConfig servicenetworking();

        CloudDnsServiceConfig clouddns();

        CloudFtpServiceConfig cloudftp();

        ArtifactRegistryServiceConfig artifactregistry();

        FirebaseAuthServiceConfig firebaseauth();

        BigQueryServiceConfig bigquery();
    }

    interface ServiceUsageServiceConfig {
        @WithDefault("true")
        boolean enabled();

        @WithDefault("false")
        boolean enforcementEnabled();

        @WithDefault("analyticshub.googleapis.com,apptopology.googleapis.com,bigquery.googleapis.com,"
                + "bigqueryconnection.googleapis.com,bigquerydatapolicy.googleapis.com,"
                + "bigquerydatatransfer.googleapis.com,bigquerymigration.googleapis.com,"
                + "bigqueryreservation.googleapis.com,bigquerystorage.googleapis.com,cloudapis.googleapis.com,"
                + "cloudtrace.googleapis.com,dataform.googleapis.com,dataplex.googleapis.com,"
                + "datastore.googleapis.com,logging.googleapis.com,monitoring.googleapis.com,"
                + "servicemanagement.googleapis.com,serviceusage.googleapis.com,sql-component.googleapis.com,"
                + "storage-api.googleapis.com,storage-component.googleapis.com,storage.googleapis.com,"
                + "telemetry.googleapis.com")
        List<String> defaultEnabled();
    }

    interface FirebaseAuthServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface BigQueryServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /** When true, queries run on the built-in SQL subset instead of the DuckDB sidecar. */
        @WithDefault("false")
        boolean mock();

        /**
         * Idle time after which an unfinished resumable media upload for a load job is dropped
         * along with its buffered bytes. Defaults to the seven-day window of Google's resumable
         * upload protocol; lower it on long-lived instances to reclaim abandoned uploads sooner.
         */
        @WithDefault("604800")
        long uploadSessionIdleTimeoutSeconds();

        /** Interval between sweeps for expired upload sessions. Zero or less disables the sweeper. */
        @WithDefault("3600")
        long uploadSessionSweepIntervalSeconds();

        BigQueryDuckConfig duck();
    }

    interface BigQueryDuckConfig {
        /** Pre-running floci-duck endpoint; when set, no container is started. */
        Optional<String> url();

        /**
         * Base URL the sidecar uses to read staged rows back from floci-gcp. Only needed when
         * {@link #url()} points at a sidecar that cannot reach this process through the resolved
         * docker host, such as one on another machine or on a network without a host alias.
         */
        Optional<String> callbackUrl();

        /**
         * Bearer token for floci-duck's SQL endpoints. A managed container gets it as
         * {@code FLOCI_DUCK_TOKEN}; with {@link #url()}, set the same token on that sidecar. Empty
         * sends none, which a sidecar without a token expects. Visible ASCII only, no spaces. The token
         * travels over plain HTTP, so a floci-duck at a remote {@link #url()} belongs behind TLS or on a
         * trusted network.
         */
        Optional<String> token();

        @WithDefault("floci/floci-duck:1.2.0")
        String defaultImage();
    }

    interface ResourceManagerServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface CloudBillingServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface ServiceNetworkingServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface BillingBudgetsServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface CloudDnsServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface CloudFtpServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface ArtifactRegistryServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /** When true, no registry container is started and Docker images can be neither pushed nor pulled. */
        @WithDefault("false")
        boolean mock();

        /** The registry image. Env: FLOCI_GCP_SERVICES_ARTIFACTREGISTRY_DEFAULT_IMAGE */
        @WithDefault("registry:2")
        String defaultImage();
    }

    interface ProjectsConfig {
        /**
         * When true, only the default project and projects created through Resource Manager
         * exist; REST requests for any other project return 403 PERMISSION_DENIED.
         */
        @WithDefault("false")
        boolean strict();
    }

    interface GkeServiceConfig {
        @WithDefault("true")
        boolean enabled();

        @WithDefault("false")
        boolean mock();

        @WithDefault("rancher/k3s:v1.37.2-k3s1")
        String defaultImage();

        /**
         * Runs a k3s agent container for every node of a node pool. Off, a cluster is its server container alone,
         * whatever its pools ask for.
         */
        @WithDefault("false")
        boolean nodeAgents();

        @WithDefault("6550")
        int apiServerBasePort();

        @WithDefault("6599")
        int apiServerMaxPort();

        @WithDefault("false")
        boolean keepRunningOnShutdown();

        @WithDefault("host")
        String endpointMode();

        Optional<String> dockerNetwork();
    }

    interface GcsServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * Idle time after which an unfinished resumable or streaming upload session is dropped
         * along with its buffered bytes. Defaults to the real GCS resumable session window of
         * seven days; lower it on long-lived instances to reclaim abandoned uploads sooner.
         */
        @WithDefault("604800")
        long uploadSessionIdleTimeoutSeconds();

        /** Interval between sweeps for expired upload sessions. Zero or less disables the sweeper. */
        @WithDefault("3600")
        long uploadSessionSweepIntervalSeconds();

        /**
         * Interval between sweeps that permanently delete soft-deleted objects past their
         * {@code hardDeleteTime}. Zero or less disables the sweeper.
         */
        @WithDefault("3600")
        long softDeleteSweepIntervalSeconds();

        /**
         * Verifies the signature of V4 signed URLs (GOOG4-RSA-SHA256) on the XML API against the keys
         * floci holds for the signing service account. Off by default: only expiry is checked.
         */
        @WithDefault("false")
        boolean verifySignedUrls();
    }

    interface PubSubServiceConfig {
        @WithDefault("true")
        boolean enabled();
        /** How long after Publish a message stays out of StreamingPull. Zero delivers it at once. */
        @WithDefault("10ms")
        Duration streamDeliveryDelay();
    }

    interface FirestoreServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface DatastoreServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface BigtableServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * Interval between sweeps that apply column-family GC rules to rows nobody writes, such as cells past
         * {@code max_age}. Writes apply the rules to the row they change regardless. Zero or less disables the
         * sweeper.
         */
        @WithDefault("60")
        long gcSweepIntervalSeconds();
    }

    interface IamServiceConfig {
        @WithDefault("true")
        boolean enabled();

        @WithDefault("disabled")
        IamAuthorizationMode authorizationMode();

        Optional<String> bootstrapAdminMember();
    }

    enum IamAuthorizationMode {
        DISABLED,
        ENFORCE
    }

    interface IamCredentialsServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface StsServiceConfig {
        @WithDefault("true")
        boolean enabled();

        @WithDefault("false")
        boolean allowPrivateOidcDiscovery();
    }

    interface SecretManagerServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface LoggingServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface CloudKmsServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface KafkaServiceConfig {
        @WithDefault("true")
        boolean enabled();

        @WithDefault("false")
        boolean mock();

        @WithDefault("redpandadata/redpanda:v26.3.1")
        String defaultImage();

        /** Kafka Connect worker image; the Apache Kafka distribution layout under {@code /opt/kafka}. */
        @WithDefault("apache/kafka:4.3.1")
        String connectImage();

        Optional<String> dockerNetwork();
    }

    interface CloudSqlServiceConfig {
        @WithDefault("true")
        boolean enabled();

        @WithDefault("false")
        boolean mock();

        @WithDefault("postgres:15.18-alpine")
        String postgres15Image();

        @WithDefault("postgres:16.14-alpine")
        String postgres16Image();

        @WithDefault("postgres:17.10-alpine")
        String postgres17Image();

        @WithDefault("postgres:18.4-alpine")
        String postgres18Image();

        @WithDefault("mysql:8.0.46")
        String mysql80Image();

        @WithDefault("mysql:8.4.11")
        String mysql84Image();

        @WithDefault("90")
        int startupTimeoutSeconds();
    }

    interface CloudTasksServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface CloudRunServiceConfig {
        @WithDefault("true")
        boolean enabled();

        @WithDefault("false")
        boolean mock();

        ExecutionConfig execution();

        interface ExecutionConfig {
            @WithDefault("8080")
            int defaultPort();

            @WithDefault("240s")
            Duration startupTimeout();

            @WithDefault("300s")
            Duration requestTimeout();

            @WithDefault("300s")
            Duration operationTimeout();

            @WithDefault("15s")
            Duration cleanupTimeout();

            Optional<String> urlHostSuffix();

            @WithDefault("1")
            int maxWorkerInstances();

            /**
             * Docker security options applied to every Cloud Run workload container, for example
             * {@code seccomp=unconfined} so workloads can create unprivileged user namespaces as on
             * Cloud Run. Unset keeps Docker's default seccomp profile.
             * Env: FLOCI_GCP_SERVICES_CLOUDRUN_EXECUTION_SECURITY_OPTS
             */
            Optional<List<String>> securityOpts();
        }
    }

    interface CloudFunctionsServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface MonitoringServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /** When false, alert policies are stored but never evaluated, so no alert or notification is produced. */
        @WithDefault("true")
        boolean alertingEnabled();

        /** Interval between alert policy evaluations. */
        @WithDefault("30")
        long evaluationIntervalSeconds();

        /** When false, uptime checks are stored but never run, so no uptime_check series is written. */
        @WithDefault("true")
        boolean uptimeChecksEnabled();

        /** How often the prober looks for uptime checks whose period has elapsed. */
        @WithDefault("10")
        long uptimeTickIntervalSeconds();
    }

    interface EventarcServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface SchedulerServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /** When false, the background dispatcher does not fire due jobs (RunJob still works). */
        @WithDefault("true")
        boolean invocationEnabled();

        /** Interval between scheduler dispatcher ticks. */
        @WithDefault("10")
        long tickIntervalSeconds();
    }

    /** Core's Docker keys plus floci-gcp's. */
    interface DockerConfig extends CoreDockerConfig {

        /** floci-gcp's Docker API timeout: 30 s (core's default is 300 s). */
        @Override
        @WithDefault("PT30S")
        Duration apiTimeout();

        /**
         * Optional registry/repository base for every Docker image floci-gcp launches.
         * When set, images such as {@code postgres:16.14-alpine} and
         * {@code redpandadata/redpanda:v26.3.1} resolve under this base before the
         * container is created.
         */
        Optional<String> imageRegistryBase();

        /**
         * Explicit credentials for private Docker registries.
         * Each entry maps a registry hostname to a username/password pair.
         * Use when mounting the host Docker config is impractical.
         */
        @WithDefault("")
        List<RegistryCredential> registryCredentials();

        interface RegistryCredential {
            /** Registry hostname (e.g. myregistry.example.com). */
            String server();
            String username();
            String password();
        }
    }

    /** Core's init-hook keys; floci-gcp adds none. */
    interface InitHooksConfig extends CoreInitHooksConfig {
    }
}
