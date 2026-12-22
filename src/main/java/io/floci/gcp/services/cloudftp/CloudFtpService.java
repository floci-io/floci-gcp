package io.floci.gcp.services.cloudftp;

import com.google.cloud.ftp.v1.ExternalServerConfig;
import com.google.cloud.ftp.v1.InternalServerConfig;
import com.google.cloud.ftp.v1.ListServersResponse;
import com.google.cloud.ftp.v1.ListUsersResponse;
import com.google.cloud.ftp.v1.OperationMetadata;
import com.google.cloud.ftp.v1.Server;
import com.google.cloud.ftp.v1.ServerCredential;
import com.google.cloud.ftp.v1.StorageDirectoryMapping;
import com.google.cloud.ftp.v1.User;
import com.google.cloud.ftp.v1.UserCredential;
import com.google.longrunning.Operation;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Empty;
import com.google.protobuf.FieldMask;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.google.protobuf.Timestamp;
import com.google.protobuf.util.FieldMaskUtil;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.floci.gcp.config.EmulatorConfig;
import io.floci.gcp.core.common.GcpException;
import io.floci.gcp.core.common.GcpResourceNames;
import io.floci.gcp.core.common.LocationCatalog;
import io.floci.gcp.core.common.PageToken;
import io.floci.gcp.core.common.ProjectNumbers;
import io.floci.gcp.core.common.ProtoJson;
import io.floci.gcp.core.common.ServiceDescriptor;
import io.floci.gcp.core.common.ServiceProtocol;
import io.floci.gcp.core.common.ServiceRegistry;
import io.floci.gcp.services.operations.LongRunningOperationsService;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Base64;
import java.util.Collection;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Cloud FTP API v1 ({@code ftp.googleapis.com}): SFTP servers and their users. Control plane only: they are
 * stored and no SFTP endpoint is opened, so every operation is already done when it is returned.
 *
 * <p>Invariant: a user exists only under an existing server. Every mutation of either runs under this
 * object's monitor, the only lock the service takes.
 */
@ApplicationScoped
public class CloudFtpService {

    private static final Logger LOG = Logger.getLogger(CloudFtpService.class);

    private static final Pattern SERVER_ID = Pattern.compile("[a-z]([a-z0-9-]{0,28}[a-z0-9])?");
    private static final Pattern USER_ID = Pattern.compile("[a-z][a-z0-9-]{0,31}");
    private static final Pattern PROJECT = Pattern.compile("projects/[^/]+");
    private static final String OCTET = "(25[0-5]|2[0-4]\\d|1?\\d?\\d)";
    private static final Pattern IPV4_CIDR =
            Pattern.compile("(" + OCTET + "\\.){3}" + OCTET + "(/(3[0-2]|[12]?\\d))?");

    private static final int MAX_SERVERS_PER_PROJECT = 1024;
    private static final int DEFAULT_USER_PAGE_SIZE = 50;
    private static final int MAX_USER_PAGE_SIZE = 1000;

    private final StorageBackend<String, String> servers;
    private final StorageBackend<String, String> users;
    private final LongRunningOperationsService operations;
    private final LocationCatalog locations;
    private final ServiceRegistry serviceRegistry;
    private final EmulatorConfig config;

    @Inject
    public CloudFtpService(StorageFactory storageFactory, LongRunningOperationsService operations,
                           LocationCatalog locations, ServiceRegistry serviceRegistry, EmulatorConfig config) {
        this(storageFactory.createGlobal("cloudftp", "cloudftp-servers.json",
                        new TypeReference<Map<String, String>>() {}),
                storageFactory.createGlobal("cloudftp", "cloudftp-users.json",
                        new TypeReference<Map<String, String>>() {}),
                operations, locations, serviceRegistry, config);
    }

    CloudFtpService(StorageBackend<String, String> servers, StorageBackend<String, String> users,
                    LongRunningOperationsService operations, LocationCatalog locations,
                    ServiceRegistry serviceRegistry, EmulatorConfig config) {
        this.servers = servers;
        this.users = users;
        this.operations = operations;
        this.locations = locations;
        this.serviceRegistry = serviceRegistry;
        this.config = config;
    }

    void onStart(@Observes StartupEvent ev) {
        serviceRegistry.register(ServiceDescriptor.builder("cloudftp")
                .enabled(config.services().cloudftp().enabled())
                .storageKey("cloudftp")
                .protocol(ServiceProtocol.REST)
                .resourceClasses(CloudFtpController.class, CloudFtpV1AlphaController.class,
                        CloudFtpV1AlphaOperationsController.class)
                .api("ftp.googleapis.com", "Cloud FTP API")
                .build());
    }

    // ── Servers ───────────────────────────────────────────────────────────────

    public synchronized Operation createServer(String project, String location, String serverId, String body) {
        locations.requireLocation(location, LocationCatalog.Kind.REGION);
        require(serverId != null && SERVER_ID.matcher(serverId).matches() && !namesGoogle(serverId),
                "Invalid server_id: " + serverId);
        Server.Builder server = ProtoJson.merge(body, Server.newBuilder());
        validate(server.build());
        String name = "projects/" + project + "/locations/" + location + "/servers/" + serverId;
        if (servers.get(name).isPresent()) {
            throw GcpException.alreadyExists("Server already exists: " + name);
        }
        // Google documents the limit, not the status. It is per project, so every location counts.
        String projectPrefix = "projects/" + project + "/";
        if (servers.keys().stream().filter(key -> key.startsWith(projectPrefix)).count() >= MAX_SERVERS_PER_PROJECT) {
            throw GcpException.resourceExhausted(
                    "Project " + project + " has reached the limit of " + MAX_SERVERS_PER_PROJECT + " servers");
        }
        return saveServer(server, name, now(), Server.State.ACTIVE, "create");
    }

    public Server getServer(String name, boolean full) {
        Server server = requireServer(name);
        return full ? server : basic(server);
    }

    public ListServersResponse listServers(String project, String location, int pageSize, String pageToken,
                                           boolean full) {
        locations.requireListLocation(location, LocationCatalog.Kind.REGION);
        String prefix = "projects/" + project + "/locations/"
                + (LocationCatalog.WILDCARD.equals(location) ? "" : location + "/servers/");
        List<Server> all = servers.scan(key -> key.startsWith(prefix)).stream()
                .map(CloudFtpService::parseServer)
                .map(server -> full ? server : basic(server))
                .sorted(Comparator.comparing(Server::getName))
                .toList();
        PageToken.Page<Server> page = PageToken.paginate(all, pageSize, pageToken);
        ListServersResponse.Builder response = ListServersResponse.newBuilder().addAllServers(page.items());
        if (page.nextPageToken() != null) {
            response.setNextPageToken(page.nextPageToken());
        }
        return response.build();
    }

    public synchronized Operation updateServer(String name, String body, String updateMask) {
        Server existing = requireServer(name);
        Server.Builder server = existing.toBuilder();
        applyUpdate(ProtoJson.merge(body, Server.newBuilder()).build(), updateMask, server);
        require(server.getAccessType() == existing.getAccessType(), "server.access_type cannot be changed");
        validate(server.build());
        return saveServer(server, name, existing.getCreateTime(), existing.getState(), "update");
    }

    public synchronized Operation startServer(String name) {
        Server existing = requireServer(name);
        return saveServer(existing.toBuilder(), name, existing.getCreateTime(), Server.State.ACTIVE, "start");
    }

    public synchronized Operation stopServer(String name) {
        Server existing = requireServer(name);
        return saveServer(existing.toBuilder(), name, existing.getCreateTime(), Server.State.STOPPED, "stop");
    }

    public synchronized Operation deleteServer(String name) {
        requireServer(name);
        if (!users.scan(key -> key.startsWith(name + "/users/")).isEmpty()) {
            throw GcpException.failedPrecondition("Server still has users, delete them first: " + name);
        }
        servers.delete(name);
        return done(name, "delete", Empty.getDefaultInstance());
    }

    // ── Users ─────────────────────────────────────────────────────────────────

    public synchronized Operation createUser(String serverName, String userId, String body) {
        requireServer(serverName);
        require(userId != null && USER_ID.matcher(userId).matches(), "Invalid user_id: " + userId);
        User.Builder user = ProtoJson.merge(body, User.newBuilder());
        validate(user.build());
        String name = serverName + "/users/" + userId;
        if (users.get(name).isPresent()) {
            throw GcpException.alreadyExists("User already exists: " + name);
        }
        return saveUser(user, name, now(), "create");
    }

    public User getUser(String name, boolean full) {
        User user = requireUser(name);
        return full ? user : basic(user);
    }

    public ListUsersResponse listUsers(String serverName, int pageSize, String pageToken, boolean full) {
        requireServer(serverName);
        List<User> all = users.scan(key -> key.startsWith(serverName + "/users/")).stream()
                .map(CloudFtpService::parseUser)
                .map(user -> full ? user : basic(user))
                .sorted(Comparator.comparing(User::getName))
                .toList();
        PageToken.Page<User> page = PageToken.paginate(all,
                pageSize <= 0 ? DEFAULT_USER_PAGE_SIZE : Math.min(pageSize, MAX_USER_PAGE_SIZE), pageToken);
        ListUsersResponse.Builder response = ListUsersResponse.newBuilder().addAllUsers(page.items());
        if (page.nextPageToken() != null) {
            response.setNextPageToken(page.nextPageToken());
        }
        return response.build();
    }

    public synchronized Operation updateUser(String name, String body, String updateMask) {
        User existing = requireUser(name);
        User.Builder user = existing.toBuilder();
        applyUpdate(ProtoJson.merge(body, User.newBuilder()).build(), updateMask, user);
        validate(user.build());
        return saveUser(user, name, existing.getCreateTime(), "update");
    }

    public synchronized Operation deleteUser(String name) {
        requireUser(name);
        users.delete(name);
        return done(name, "delete", Empty.getDefaultInstance());
    }

    // ── Validation ────────────────────────────────────────────────────────────

    /** The documented rule, with the {@code g00gle} spelling it gives as an example. */
    private static boolean namesGoogle(String serverId) {
        return serverId.startsWith("goog") || serverId.replace('0', 'o').contains("google");
    }

    private static void validate(Server server) {
        switch (server.getAccessType()) {
            case EXTERNAL -> validate(server.getExternalConfig());
            case INTERNAL -> validate(server.getInternalConfig());
            default -> throw GcpException.invalidArgument("server.access_type must be EXTERNAL or INTERNAL");
        }
    }

    private static void validate(ExternalServerConfig external) {
        requireCount(external.getAllowedCidrBlocksCount(), 1, 500, "server.external_config.allowed_cidr_blocks");
        for (String block : external.getAllowedCidrBlocksList()) {
            require(IPV4_CIDR.matcher(block).matches(), "Invalid IPv4 CIDR block: " + block);
        }
    }

    private static void validate(InternalServerConfig internal) {
        requireCount(internal.getConsumerAcceptListCount(), 1, 500, "server.internal_config.consumer_accept_list");
        for (InternalServerConfig.AllowedConsumer consumer : internal.getConsumerAcceptListList()) {
            requireProject(consumer.getProject());
            require(consumer.getConnectionLimit() >= 1 && consumer.getConnectionLimit() <= 250,
                    "connection_limit must be from 1 to 250");
        }
        requireCount(internal.getConsumerRejectListCount(), 0, 64, "server.internal_config.consumer_reject_list");
        for (InternalServerConfig.DeniedConsumer consumer : internal.getConsumerRejectListList()) {
            requireProject(consumer.getProject());
        }
    }

    private static void validate(User user) {
        require(!user.getCustomerServiceAccount().isBlank(), "user.customer_service_account is required");
        requireCount(user.getUserCredentialsCount(), 1, 10, "user.user_credentials");
        for (UserCredential credential : user.getUserCredentialsList()) {
            require(!credential.getCredentialName().isBlank(), "credential_name is required");
            require(credential.getCredentialType() == UserCredential.Type.PUBLIC_KEY,
                    "credential_type must be PUBLIC_KEY");
        }
        requireCount(user.getStorageDirectoryMappingsCount(), 1, 10, "user.storage_directory_mappings");
        for (StorageDirectoryMapping mapping : user.getStorageDirectoryMappingsList()) {
            require(!mapping.getBucket().isBlank(), "storage_directory_mappings.bucket is required");
            require(mapping.getPermission() == StorageDirectoryMapping.Permission.READ_ONLY
                            || mapping.getPermission() == StorageDirectoryMapping.Permission.READ_WRITE,
                    "storage_directory_mappings.permission must be READ_ONLY or READ_WRITE");
        }
    }

    private static void requireProject(String project) {
        require(PROJECT.matcher(project).matches(), "Consumer project must be projects/{project}: " + project);
    }

    private static void requireCount(int count, int min, int max, String field) {
        require(count >= min && count <= max, field + " must have " + min + " to " + max + " entries");
    }

    private static void require(boolean valid, String message) {
        if (!valid) {
            throw GcpException.invalidArgument(message);
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    /**
     * Overwrites the masked fields or, without a mask, every field the request sets. {@code *} is a full
     * replacement (AIP-134): it also clears the fields the request leaves out.
     */
    private static void applyUpdate(Message requested, String updateMask, Message.Builder target) {
        String paths = updateMask == null ? "" : updateMask.replace(" ", "");
        FieldMask mask;
        if (paths.isEmpty() || paths.equals("*")) {
            Collection<FieldDescriptor> fields = paths.isEmpty()
                    ? requested.getAllFields().keySet() : requested.getDescriptorForType().getFields();
            mask = FieldMask.newBuilder().addAllPaths(fields.stream().map(FieldDescriptor::getName).toList()).build();
        } else {
            mask = FieldMaskUtil.fromJsonString(paths);
            require(FieldMaskUtil.isValid(requested.getDescriptorForType(), mask),
                    "Invalid update_mask: " + updateMask);
        }
        FieldMaskUtil.merge(mask, requested, target, new FieldMaskUtil.MergeOptions()
                .setReplaceMessageFields(true)
                .setReplaceRepeatedFields(true)
                .setReplacePrimitiveFields(true));
    }

    /**
     * Stores a server with its output-only fields set, whatever the request sent for them. The address, service
     * attachment, service agent and fingerprint derive from the name, so an update keeps them.
     */
    private Operation saveServer(Server.Builder server, String name, Timestamp createTime, Server.State state,
                                 String verb) {
        String project = GcpResourceNames.parseProject(name);
        server.setName(name)
                .setCreateTime(createTime)
                .setUpdateTime(now())
                .setState(state)
                .setServiceAgent("p-" + ProjectNumbers.of(project) + "-" + HexFormat.of().toHexDigits(name.hashCode())
                        + "@gcp-sa-ftp.iam.gserviceaccount.com")
                .setGoogleManagedServerCredential(ServerCredential.newBuilder()
                        .setFingerprint(fingerprint(name))
                        .setAsymmetricAlgorithm("ssh-ed25519"));
        if (server.hasExternalConfig()) {
            // RFC 5737 documentation range: nothing listens there.
            server.getExternalConfigBuilder().setIpAddress("203.0.113." + (1 + Math.floorMod(name.hashCode(), 254)));
        } else {
            server.getInternalConfigBuilder().clearPscEndpoints()
                    .setServiceAttachment("projects/" + project + "/regions/" + GcpResourceNames.parseLocation(name)
                            + "/serviceAttachments/" + GcpResourceNames.lastSegment(name));
        }
        Server saved = server.build();
        servers.put(name, ProtoJson.print(saved));
        return done(name, verb, saved);
    }

    private Operation saveUser(User.Builder user, String name, Timestamp createTime, String verb) {
        User saved = user.setName(name)
                .setUsername(GcpResourceNames.lastSegment(name))
                .setCreateTime(createTime)
                .setUpdateTime(now())
                .setState(User.State.ACTIVE)
                .build();
        users.put(name, ProtoJson.print(saved));
        return done(name, verb, saved);
    }

    private Operation done(String target, String verb, Message response) {
        LOG.infof("%s %s", verb, target);
        Timestamp now = now();
        return operations.done(target.substring(0, target.indexOf("/servers/")), response,
                OperationMetadata.newBuilder()
                        .setCreateTime(now)
                        .setEndTime(now)
                        .setTarget(target)
                        .setVerb(verb)
                        .setApiVersion("v1")
                        .build());
    }

    /** Records v1alpha as the version that started the operation. Google publishes no v1alpha message types. */
    Operation startedByV1Alpha(Operation operation) {
        try {
            OperationMetadata metadata = operation.getMetadata().unpack(OperationMetadata.class);
            return operations.complete(operation.getName(), null,
                    metadata.toBuilder().setApiVersion("v1alpha").build());
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalStateException("Operation without Cloud FTP metadata: " + operation.getName(), e);
        }
    }

    private Server requireServer(String name) {
        return servers.get(name).map(CloudFtpService::parseServer)
                .orElseThrow(() -> GcpException.notFound("Server not found: " + name));
    }

    private User requireUser(String name) {
        return users.get(name).map(CloudFtpService::parseUser)
                .orElseThrow(() -> GcpException.notFound("User not found: " + name));
    }

    private static Server basic(Server server) {
        return server.toBuilder().clearAccessConfig().clearGoogleManagedServerCredential().build();
    }

    private static User basic(User user) {
        return user.toBuilder().clearUserCredentials().clearStorageDirectoryMappings().build();
    }

    private static Server parseServer(String json) {
        return ProtoJson.merge(json, Server.newBuilder()).build();
    }

    private static User parseUser(String json) {
        return ProtoJson.merge(json, User.newBuilder()).build();
    }

    /** OpenSSH's SHA-256 form. There is no host key behind it. */
    private static String fingerprint(String name) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(name.getBytes(StandardCharsets.UTF_8));
            return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    private static Timestamp now() {
        Instant now = Instant.now();
        return Timestamp.newBuilder().setSeconds(now.getEpochSecond()).setNanos(now.getNano()).build();
    }
}
