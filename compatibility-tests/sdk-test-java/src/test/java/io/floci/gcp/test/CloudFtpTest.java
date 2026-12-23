package io.floci.gcp.test;

import com.google.api.gax.rpc.NotFoundException;
import com.google.cloud.ftp.v1.CloudFtpClient;
import com.google.cloud.ftp.v1.ExternalServerConfig;
import com.google.cloud.ftp.v1.GetServerRequest;
import com.google.cloud.ftp.v1.GetUserRequest;
import com.google.cloud.ftp.v1.ListServersRequest;
import com.google.cloud.ftp.v1.Server;
import com.google.cloud.ftp.v1.ServerView;
import com.google.cloud.ftp.v1.StorageDirectoryMapping;
import com.google.cloud.ftp.v1.User;
import com.google.cloud.ftp.v1.UserCredential;
import com.google.cloud.ftp.v1.UserView;
import com.google.protobuf.FieldMask;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class CloudFtpTest {

    private static final String PARENT = "projects/" + TestFixtures.projectId() + "/locations/us-west1";
    private static final String SERVER_ID = "sftp-" + Long.toString(System.currentTimeMillis(), 36);
    private static final String SERVER = PARENT + "/servers/" + SERVER_ID;
    private static final String USER = SERVER + "/users/alice";

    private static CloudFtpClient client;

    @BeforeAll
    static void setUp() throws IOException {
        client = TestFixtures.cloudFtpClient();
    }

    @AfterAll
    static void tearDown() {
        if (client != null) {
            client.close();
        }
    }

    @Test
    @Order(1)
    void createServer() throws Exception {
        Server created = client.createServerAsync(PARENT, Server.newBuilder()
                        .setDisplayName("compat")
                        .setAccessType(Server.AccessType.EXTERNAL)
                        .setExternalConfig(ExternalServerConfig.newBuilder().addAllowedCidrBlocks("10.0.0.0/8"))
                        .build(), SERVER_ID)
                .get(10, TimeUnit.SECONDS);

        assertThat(created.getName()).isEqualTo(SERVER);
        assertThat(created.getState()).isEqualTo(Server.State.ACTIVE);
        // The client sends view=0 when none is set, which the API documents as the basic view.
        assertThat(client.getServer(SERVER).hasExternalConfig()).isFalse();
        assertThat(client.getServer(GetServerRequest.newBuilder()
                .setName(SERVER)
                .setView(ServerView.SERVER_VIEW_FULL).build()).getExternalConfig().getIpAddress()).isNotEmpty();
    }

    @Test
    @Order(2)
    void listServersInFullView() {
        List<Server> servers = new ArrayList<>();
        client.listServers(ListServersRequest.newBuilder().setParent(PARENT)
                .setView(ServerView.SERVER_VIEW_FULL).build()).iterateAll().forEach(servers::add);

        assertThat(servers).anySatisfy(server -> {
            assertThat(server.getName()).isEqualTo(SERVER);
            assertThat(server.getExternalConfig().getAllowedCidrBlocksList()).containsExactly("10.0.0.0/8");
        });
    }

    @Test
    @Order(3)
    void updateStopAndStartServer() throws Exception {
        Server updated = client.updateServerAsync(
                        Server.newBuilder().setName(SERVER).setDisplayName("renamed").build(),
                        FieldMask.newBuilder().addPaths("display_name").build())
                .get(10, TimeUnit.SECONDS);
        assertThat(updated.getDisplayName()).isEqualTo("renamed");
        assertThat(updated.getExternalConfig().getAllowedCidrBlocksList()).containsExactly("10.0.0.0/8");

        assertThat(client.stopServerAsync(SERVER).get(10, TimeUnit.SECONDS).getState())
                .isEqualTo(Server.State.STOPPED);
        assertThat(client.startServerAsync(SERVER).get(10, TimeUnit.SECONDS).getState())
                .isEqualTo(Server.State.ACTIVE);
    }

    @Test
    @Order(4)
    void createUser() throws Exception {
        User created = client.createUserAsync(SERVER, User.newBuilder()
                        .setCustomerServiceAccount("sftp-sa@compat.iam.gserviceaccount.com")
                        .addUserCredentials(UserCredential.newBuilder()
                                .setCredentialName("key")
                                .setCredentialType(UserCredential.Type.PUBLIC_KEY)
                                .setSshPublicKeyBody("ssh-ed25519 AAAA"))
                        .addStorageDirectoryMappings(StorageDirectoryMapping.newBuilder()
                                .setBucket("bucket")
                                .setDirectory("/in")
                                .setPermission(StorageDirectoryMapping.Permission.READ_WRITE))
                        .build(), "alice")
                .get(10, TimeUnit.SECONDS);

        assertThat(created.getName()).isEqualTo(USER);
        assertThat(client.getUser(GetUserRequest.newBuilder()
                .setName(USER)
                .setView(UserView.USER_VIEW_FULL).build()).getUserCredentialsList()).hasSize(1);
    }

    @Test
    @Order(5)
    void deleteServerNeedsItsUsersGone() throws Exception {
        // Google documents that this fails, not with which status or message.
        assertThatThrownBy(() -> client.deleteServerAsync(SERVER).get(10, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class);
        assertThat(client.getServer(SERVER).getName()).isEqualTo(SERVER);

        client.deleteUserAsync(USER).get(10, TimeUnit.SECONDS);
        client.deleteServerAsync(SERVER).get(10, TimeUnit.SECONDS);

        assertThatThrownBy(() -> client.getServer(SERVER)).isInstanceOf(NotFoundException.class);
    }
}
