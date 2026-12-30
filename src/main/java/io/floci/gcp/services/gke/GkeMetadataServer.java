package io.floci.gcp.services.gke;

import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.LocationCatalog;
import io.floci.gcp.core.common.ProjectNumbers;
import io.floci.gcp.services.compute.ComputeMetadataTree;
import io.floci.gcp.services.compute.ComputeMetadataTree.Dir;
import io.floci.gcp.services.compute.ComputeMetadataTree.Leaf;
import io.floci.gcp.services.compute.MetadataCaller;
import io.floci.gcp.services.compute.MetadataCallerResolver;
import io.floci.gcp.services.credentials.CredentialTokenService;
import io.floci.gcp.services.gke.model.StoredCluster;
import io.floci.gcp.services.iam.IamServiceAccountAuthorizationAdapter;
import io.floci.gcp.services.iam.authorization.IamAuthorizationService;
import io.floci.gcp.services.iamcredentials.IamCredentialsService;
import io.vertx.core.http.HttpConnection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.WeakHashMap;

/**
 * The GKE metadata server: the part of the Compute metadata server that GKE serves to the pods of a cluster with
 * Workload Identity Federation, answered for the pod's Kubernetes service account. See
 * <a href="https://docs.cloud.google.com/kubernetes-engine/docs/concepts/workload-identity#metadata_server">GKE
 * metadata server</a>.
 */
@ApplicationScoped
public class GkeMetadataServer implements MetadataCallerResolver {

    static final String IAM_ACCOUNT_ANNOTATION = "iam.gke.io/gcp-service-account";
    static final String PRINCIPAL_AS_EMAIL_ANNOTATION = "iam.gke.io/return-principal-id-as-email";
    private static final String CLOUD_PLATFORM_SCOPE = "https://www.googleapis.com/auth/cloud-platform";

    private final GkeService gke;
    private final GkeClusterManager clusterManager;
    private final CredentialTokenService tokens;
    private final IamCredentialsService iamCredentials;
    private final IamAuthorizationService authorization;
    private final IamServiceAccountAuthorizationAdapter serviceAccountPermissions;
    private final LocationCatalog locations;
    /**
     * The pod behind each open connection, which stays the same for the connection's life. The key is the connection
     * itself and not an address, which another pod can get later. It is held weakly because {@code closeHandler} is
     * a single slot that Quarkus uses to count connections: a closed connection gets no more requests, and its entry
     * goes with it.
     */
    private final Map<HttpConnection, ConnectedPod> connectedPods = Collections.synchronizedMap(new WeakHashMap<>());

    @Inject
    public GkeMetadataServer(GkeService gke, GkeClusterManager clusterManager, CredentialTokenService tokens,
                             IamCredentialsService iamCredentials, IamAuthorizationService authorization,
                             IamServiceAccountAuthorizationAdapter serviceAccountPermissions,
                             LocationCatalog locations) {
        this.gke = gke;
        this.clusterManager = clusterManager;
        this.tokens = tokens;
        this.iamCredentials = iamCredentials;
        this.authorization = authorization;
        this.serviceAccountPermissions = serviceAccountPermissions;
        this.locations = locations;
    }

    /**
     * Reads the service account for every request: a changed annotation or a deleted account has to count at once,
     * also for a client that keeps its connection open.
     */
    @Override
    public Optional<MetadataCaller> resolve(HttpConnection connection) {
        return connectedPod(connection).map(connected -> new PodCaller(connected.cluster(), connected.pod(),
                clusterManager.serviceAccountOf(connected.cluster(), connected.pod())));
    }

    private Optional<ConnectedPod> connectedPod(HttpConnection connection) {
        ConnectedPod known = connectedPods.get(connection);
        if (known != null) {
            return Optional.of(known);
        }
        for (StoredCluster cluster : gke.workloadIdentityClusters()) {
            Optional<GkePod> pod = clusterManager.podBehind(cluster,
                    connection.remoteAddress().hostAddress(), connection.remoteAddress().port(),
                    connection.localAddress().hostAddress(), connection.localAddress().port());
            if (pod.isPresent()) {
                ConnectedPod found = new ConnectedPod(cluster, pod.get());
                connectedPods.put(connection, found);
                return Optional.of(found);
            }
        }
        return Optional.empty();
    }

    private record ConnectedPod(StoredCluster cluster, GkePod pod) {}

    private final class PodCaller implements MetadataCaller {
        private final StoredCluster cluster;
        private final GkePod pod;
        private final GkeServiceAccount serviceAccount;
        private final String pool;
        private final String poolPath;

        PodCaller(StoredCluster cluster, GkePod pod, GkeServiceAccount serviceAccount) {
            this.cluster = cluster;
            this.pod = pod;
            this.serviceAccount = serviceAccount;
            this.pool = cluster.workloadPool();
            this.poolPath = "//iam.googleapis.com/projects/" + ProjectNumbers.of(cluster.getProject())
                    + "/locations/global/workloadIdentityPools/" + pool;
        }

        @Override
        public Optional<Dir> tree() {
            String project = cluster.getProject();
            String number = ProjectNumbers.of(project);
            String zone = zone();
            Dir attributes = Dir.raw()
                    .put("cluster-location", cluster.getLocation())
                    .put("cluster-name", cluster.getName())
                    .put("cluster-uid", HexFormat.of().formatHex(clusterDigest()));
            Dir instance = new Dir()
                    .put("attributes", attributes)
                    .put("hostname", pod.nodeName() + "." + zone + ".c." + project + ".internal")
                    .put("id", Leaf.number(new BigInteger(1, clusterDigest()).shiftRight(193).toString()))
                    .put("service-accounts", serviceAccounts())
                    .put("zone", "projects/" + number + "/zones/" + zone);
            Dir projectDir = new Dir()
                    .put("numeric-project-id", Leaf.number(number))
                    .put("project-id", project);
            return Optional.of(new Dir().put("instance", instance).put("project", projectDir));
        }

        private Dir serviceAccounts() {
            String email = email();
            Dir account = ComputeMetadataTree.serviceAccount(email, List.of("default"), List.of(CLOUD_PLATFORM_SCOPE));
            Dir accounts = Dir.raw().put("default", account);
            return email.contains("/") ? accounts : accounts.put(email, account);
        }

        private String email() {
            if ("true".equals(serviceAccount.annotations().get(PRINCIPAL_AS_EMAIL_ANNOTATION))) {
                return principal();
            }
            return iamAccount().orElse(pool);
        }

        /** The IAM service account the Kubernetes one is linked to, which is then impersonated. */
        private Optional<String> iamAccount() {
            return Optional.ofNullable(serviceAccount.annotations().get(IAM_ACCOUNT_ANNOTATION))
                    .map(String::trim)
                    .filter(email -> !email.isEmpty());
        }

        @Override
        public AccessToken accessToken(String email) {
            Optional<String> iamAccount = iamAccount();
            if (iamAccount.isEmpty()) {
                CredentialTokenService.MintedFederatedToken token = federatedToken();
                return accessToken(token.token().getTokenValue(), token.token().getExpireTime());
            }
            requireImpersonation("GenerateAccessToken", "iam.serviceAccounts.getAccessToken", iamAccount.get());
            IamCredentialsService.GeneratedAccessToken token =
                    iamCredentials.generateAccessToken(iamAccount.get(), List.of(CLOUD_PLATFORM_SCOPE), null);
            return accessToken(token.accessToken(), token.expireTime());
        }

        private AccessToken accessToken(String value, Instant expireTime) {
            return new AccessToken(value, Duration.between(Instant.now(), expireTime).toSeconds());
        }

        /**
         * GKE documents that ID tokens of an impersonated IAM service account
         * <a href="https://docs.cloud.google.com/kubernetes-engine/security/about-agent-identity#limitations">"always
         * use the standard format"</a> and hold no licenses, so {@code format} and {@code licenses} change nothing.
         */
        @Override
        public String identityToken(String email, String audience, String format, String licenses) {
            String iamAccount = iamAccount().orElseThrow(() -> GcpException.notFound("ID tokens need the annotation "
                    + IAM_ACCOUNT_ANNOTATION + " on the Kubernetes service account " + pod.namespace() + "/"
                    + pod.serviceAccount() + "."));
            requireImpersonation("GenerateIdToken", "iam.serviceAccounts.getOpenIdToken", iamAccount);
            return iamCredentials.generateIdToken(iamAccount, audience, true).get("token");
        }

        /**
         * Impersonates as GKE's metadata server does, with a federated token of the Kubernetes service account as
         * the caller's credential. Only IAM enforce mode evaluates it. The message is the one in GKE's
         * <a href="https://docs.cloud.google.com/kubernetes-engine/docs/troubleshooting/authentication">
         * troubleshooting guide</a>, which does not tell a missing account from a missing binding.
         */
        private void requireImpersonation(String method, String permission, String iamAccount) {
            if (!authorization.enabled()) {
                return;
            }
            try {
                authorization.authorize("Bearer " + federatedToken().token().getTokenValue(), serviceAccountPermissions,
                        serviceAccountPermissions.credentialOperation(method, iamAccount));
            } catch (GcpException e) {
                if (e.getHttpStatus() != 403 && e.getHttpStatus() != 404) {
                    throw e;
                }
                throw GcpException.permissionDenied("generic::permission_denied: loading: " + method + "(\"" + iamAccount
                        + "\", \"\"): googleapi: Error 403: Permission '" + permission
                        + "' denied on resource (or it may not exist).");
            }
        }

        private CredentialTokenService.MintedFederatedToken federatedToken() {
            return tokens.mintFederatedToken(principal(), aliases(), CredentialTokenService.DEFAULT_LIFETIME_SECONDS);
        }

        private String principal() {
            return "principal:" + poolPath + "/subject/ns/" + pod.namespace() + "/sa/" + pod.serviceAccount();
        }

        /**
         * The other members an allow policy can name this service account by: the identifiers GKE documents, and the
         * {@code serviceAccount:} form of the role binding for impersonation.
         */
        private List<String> aliases() {
            return List.of(
                    "serviceAccount:" + pool + "[" + pod.namespace() + "/" + pod.serviceAccount() + "]",
                    "principal:" + poolPath + "/kubernetes.serviceaccount.uid/" + serviceAccount.uid(),
                    "principalSet:" + poolPath + "/namespace/" + pod.namespace(),
                    "principalSet:" + poolPath + "/kubernetes.cluster/https://container.googleapis.com/v1/projects/"
                            + cluster.getProject() + "/locations/" + cluster.getLocation() + "/clusters/"
                            + cluster.getName(),
                    "principalSet:" + poolPath + "/*");
        }

        /** The one k3s node stands for the first zone the cluster's nodes run in. */
        private String zone() {
            if (locations.isZone(cluster.getLocation())) {
                return cluster.getLocation();
            }
            List<String> nodeLocations = cluster.getLocations() == null ? List.of() : cluster.getLocations();
            return nodeLocations.stream().filter(locations::isZone).findFirst()
                    .or(() -> locations.zones(cluster.getLocation()).stream().findFirst())
                    .orElse(cluster.getLocation());
        }

        /** Tells the cluster from every other one, a later one with its name included. */
        private byte[] clusterDigest() {
            try {
                String identity = cluster.getProject() + "/" + cluster.getLocation() + "/" + cluster.getName() + "/"
                        + cluster.getCreateTime();
                return MessageDigest.getInstance("SHA-256").digest(identity.getBytes(StandardCharsets.UTF_8));
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException("SHA-256 is unavailable", e);
            }
        }
    }
}
