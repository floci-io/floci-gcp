package io.floci.gcp.config;

import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

@ConfigMapping(prefix = "floci-gcp")
public interface EmulatorConfig {

    @WithDefault("4588")
    int port();

    @WithDefault("http://localhost:4588")
    String baseUrl();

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
    TlsConfig tls();

    DnsConfig dns();

    StorageConfig storage();

    ProjectsConfig projects();

    ServicesConfig services();

    DockerConfig docker();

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

    interface TlsConfig {
        /** Enable TLS/HTTPS. When true, both HTTP and HTTPS are served on the same public port. */
        @WithDefault("false")
        boolean enabled();

        /** Path to PEM certificate file. */
        Optional<String> certPath();

        /** Path to PEM private key file. */
        Optional<String> keyPath();

        /** Auto-generate a self-signed certificate when no cert-path/key-path provided. */
        @WithDefault("true")
        boolean selfSigned();

        /**
         * Additional port the TLS proxy binds for HTTPS traffic, alongside the public
         * floci-gcp {@link EmulatorConfig#port()}.
         *
         * <p>GCP SDKs and gcloud default to {@code https://} endpoints on the conventional 443
         * unless an explicit port is configured. Binding 443 here (with the same HTTP/HTTPS
         * protocol detection used on the main port) lets clients that assume GCP lives on 443
         * reach floci-gcp.
         *
         * <p>Default {@code 443}. Set to {@code 0} to disable the extra binding (e.g. when
         * floci-gcp runs unprivileged or another process owns 443). When equal to
         * {@link EmulatorConfig#port()} only a single listener is started.
         * Env: FLOCI_GCP_TLS_HTTPS_PORT
         */
        @WithDefault("443")
        int httpsPort();
    }

    interface DnsConfig {
        Optional<List<String>> extraSuffixes();

        /**
         * When {@code true} (default), the configured {@link #containerFallbackServers()} are
         * appended after floci-gcp's embedded DNS to every spawned container's
         * {@code HostConfig.Dns}. This gives Cloud Run/GKE/sidecar containers a real secondary
         * resolver so public hostnames still resolve if floci-gcp's embedded forwarder cannot
         * answer — mirroring the {@code docker run --dns <flociIp> --dns 8.8.8.8} workaround.
         *
         * <p>Disable (via {@code FLOCI_GCP_DNS_CONTAINER_FALLBACK_ENABLED=false}) in offline or
         * locked-down networks where the public resolvers are unreachable/blocked.
         */
        @WithDefault("true")
        boolean containerFallbackEnabled();

        /**
         * Ordered list of public DNS resolvers injected into spawned containers as secondary
         * resolvers when {@link #containerFallbackEnabled()} is set.
         *
         * <p>Via environment variable (comma-separated):
         * <pre>
         * FLOCI_GCP_DNS_CONTAINER_FALLBACK_SERVERS=1.1.1.1,1.0.0.1
         * </pre>
         */
        @WithDefault("8.8.8.8,8.8.4.4")
        List<String> containerFallbackServers();
    }

    interface StorageConfig {

        /** Supported modes: memory, persistent, hybrid, wal */
        @WithDefault("memory")
        String mode();

        @WithDefault("./data")
        String persistentPath();

        /** The path on the host machine where data is stored. Useful for Docker-in-Docker. */
        @WithDefault("./data")
        String hostPersistentPath();

        @WithDefault("false")
        boolean pruneVolumesOnDelete();

        WalConfig wal();
    }

    interface WalConfig {
        @WithDefault("30000")
        long compactionIntervalMs();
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
        /** Docker image for boot images the catalog does not map. Env: FLOCI_GCP_SERVICES_COMPUTE_DEFAULT_IMAGE */
        @WithDefault("debian:12")
        String defaultImage();
        /** JSON file that replaces the bundled image catalog. Env: FLOCI_GCP_SERVICES_COMPUTE_IMAGE_CATALOG_PATH */
        Optional<String> imageCatalogPath();
        /** Docker network for instance containers; falls back to floci-gcp.services.docker-network. */
        Optional<String> dockerNetwork();
        /** Bounds each instance container by its machine type's vCPUs and memory. */
        @WithDefault("true")
        boolean instanceResourceLimits();
        /**
         * Honours {@code securityContext.privileged} in a {@code gce-container-declaration}. Off by default: the
         * container would be privileged on the Docker host, not only inside the emulated VM.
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
             * containers at it with GCE_METADATA_HOST. Env: FLOCI_GCP_SERVICES_COMPUTE_METADATA_SERVER_ENABLED
             */
            @WithDefault("true")
            boolean enabled();
            /** Longest a wait_for_change request blocks when it names no timeout_sec. */
            @WithDefault("300s")
            Duration defaultWaitTimeout();
        }
    }

    interface ServicesConfig {

        /** Shared Docker network for sidecar containers. */
        Optional<String> dockerNetwork();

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

        CloudDnsServiceConfig clouddns();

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

        @WithDefault("floci/floci-duck:1.1.0")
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

    interface BillingBudgetsServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface CloudDnsServiceConfig {
        @WithDefault("true")
        boolean enabled();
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

    interface DockerConfig {

        @WithDefault("10m")
        String logMaxSize();

        @WithDefault("3")
        String logMaxFile();

        @WithDefault("unix:///var/run/docker.sock")
        String dockerHost();

        @WithDefault("30s")
        Duration apiTimeout();

        Optional<String> dockerConfigPath();

        /**
         * Optional namespace inserted into Floci-managed sidecar container and volume names.
         * Useful when multiple Floci processes share one Docker daemon.
         */
        Optional<String> resourceNamespace();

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

    interface InitHooksConfig {

        @WithDefault("/bin/sh")
        String shellExecutable();

        @WithDefault("2")
        long shutdownGracePeriodSeconds();

        @WithDefault("30")
        long timeoutSeconds();
    }
}
