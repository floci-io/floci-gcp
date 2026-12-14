package io.floci.gcp.test;

import com.google.api.client.googleapis.json.GoogleJsonResponseException;
import com.google.api.client.http.javanet.NetHttpTransport;
import com.google.api.client.json.gson.GsonFactory;
import com.google.api.services.cloudresourcemanager.CloudResourceManager;
import com.google.api.services.cloudresourcemanager.model.Binding;
import com.google.api.services.cloudresourcemanager.model.Policy;
import com.google.api.services.cloudresourcemanager.model.Project;
import com.google.api.services.cloudresourcemanager.model.SetIamPolicyRequest;
import com.google.api.services.identitytoolkit.v1.IdentityToolkit;
import com.google.api.services.identitytoolkit.v1.model.GoogleCloudIdentitytoolkitV1GetAccountInfoRequest;
import com.google.api.services.identitytoolkit.v1.model.GoogleCloudIdentitytoolkitV1SetAccountInfoRequest;
import com.google.api.services.identitytoolkit.v1.model.GoogleCloudIdentitytoolkitV1UploadAccountRequest;
import com.google.api.services.identitytoolkit.v1.model.GoogleCloudIdentitytoolkitV1UserInfo;
import com.google.cloud.iam.credentials.v1.IamCredentialsClient;
import com.google.protobuf.Duration;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FirebaseAuthIamEnforcementTest {

    private static final String UID = "imported";
    private static final String HASH = "aGFzaA==";
    private static final String SALT = "c2FsdA==";
    private static final String REDACTED = "UkVEQUNURUQ=";

    private final boolean enforce = Boolean.parseBoolean(System.getenv("FLOCI_GCP_IAM_TEST_ENFORCEMENT"));

    @Test
    void passwordHashesFollowTheCallersPermissions() throws Exception {
        String project = TestFixtures.uniqueName("fb-iam");
        String email = "reader@" + project + ".iam.gserviceaccount.com";
        CloudResourceManager projects = new CloudResourceManager.Builder(new NetHttpTransport(),
                GsonFactory.getDefaultInstance(), request -> { }).setRootUrl(TestFixtures.endpoint() + "/")
                .setApplicationName("firebase-auth-iam").build();
        projects.projects().create(new Project().setProjectId(project)).execute();
        IdentityToolkit.Projects.Accounts owner = accounts("owner");
        IdentityToolkit.Projects.Accounts caller = accounts(token(email));
        owner.batchCreate(project, new GoogleCloudIdentitytoolkitV1UploadAccountRequest()
                .setHashAlgorithm("SCRYPT")
                .setUsers(List.of(new GoogleCloudIdentitytoolkitV1UserInfo()
                        .setLocalId(UID).setPasswordHash(HASH).setSalt(SALT)))).execute();

        if (enforce) {
            denied(() -> exported(caller, project));
        }

        grant(projects, project, email, "roles/firebaseauth.viewer");
        GoogleCloudIdentitytoolkitV1UserInfo viewed = exported(caller, project);
        assertThat(viewed.getPasswordHash()).isEqualTo(enforce ? REDACTED : HASH);
        assertThat(viewed.getSalt()).isEqualTo(enforce ? null : SALT);
        if (enforce) {
            denied(() -> update(caller, project));
            assertThat(exported(owner, project).getDisplayName()).isNull();
        }

        grant(projects, project, email, "roles/firebaseauth.admin");
        update(caller, project);
        GoogleCloudIdentitytoolkitV1UserInfo administered = exported(caller, project);
        assertThat(administered.getDisplayName()).isEqualTo("updated");
        assertThat(administered.getPasswordHash()).isEqualTo(HASH);
        assertThat(administered.getSalt()).isEqualTo(SALT);

        GoogleCloudIdentitytoolkitV1UserInfo lookedUp = caller.lookup(project,
                new GoogleCloudIdentitytoolkitV1GetAccountInfoRequest().setLocalId(List.of(UID)))
                .execute().getUsers().get(0);
        assertThat(lookedUp.getPasswordHash()).isEqualTo(enforce ? REDACTED : HASH);
        assertThat(lookedUp.getSalt()).isEqualTo(enforce ? null : SALT);
    }

    private static IdentityToolkit.Projects.Accounts accounts(String token) {
        return new IdentityToolkit.Builder(new NetHttpTransport(), GsonFactory.getDefaultInstance(),
                request -> request.getHeaders().setAuthorization("Bearer " + token))
                .setRootUrl(TestFixtures.endpoint() + "/identitytoolkit.googleapis.com/")
                .setApplicationName("firebase-auth-iam").build().projects().accounts();
    }

    private static GoogleCloudIdentitytoolkitV1UserInfo exported(IdentityToolkit.Projects.Accounts accounts,
            String project) throws IOException {
        return accounts.batchGet(project).execute().getUsers().get(0);
    }

    private static void update(IdentityToolkit.Projects.Accounts accounts, String project) throws IOException {
        accounts.update(project, new GoogleCloudIdentitytoolkitV1SetAccountInfoRequest()
                .setLocalId(UID).setDisplayName("updated")).execute();
    }

    private static void grant(CloudResourceManager projects, String project, String email, String role)
            throws IOException {
        projects.projects().setIamPolicy(project, new SetIamPolicyRequest().setPolicy(new Policy().setBindings(
                List.of(new Binding().setRole(role).setMembers(List.of("serviceAccount:" + email)))))).execute();
    }

    private static void denied(ThrowingCallable operation) {
        assertThatThrownBy(operation).isInstanceOfSatisfying(GoogleJsonResponseException.class,
                error -> assertThat(error.getStatusCode()).isEqualTo(403));
    }

    private static String token(String email) throws Exception {
        TestFixtures.createServiceAccount(email);
        try (IamCredentialsClient credentials = TestFixtures.iamCredentialsClient()) {
            return credentials.generateAccessToken("projects/-/serviceAccounts/" + email, List.of(),
                    List.of("https://www.googleapis.com/auth/cloud-platform"),
                    Duration.newBuilder().setSeconds(300).build()).getAccessToken();
        }
    }
}
