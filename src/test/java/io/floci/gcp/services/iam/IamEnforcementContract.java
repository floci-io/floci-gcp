package io.floci.gcp.services.iam;

import com.google.cloud.secretmanager.v1.AccessSecretVersionRequest;
import com.google.cloud.secretmanager.v1.AddSecretVersionRequest;
import com.google.cloud.secretmanager.v1.CreateSecretRequest;
import com.google.cloud.secretmanager.v1.DestroySecretVersionRequest;
import com.google.cloud.secretmanager.v1.GetSecretRequest;
import com.google.cloud.secretmanager.v1.ListSecretsRequest;
import com.google.cloud.secretmanager.v1.Replication;
import com.google.cloud.secretmanager.v1.Secret;
import com.google.cloud.secretmanager.v1.SecretManagerServiceGrpc;
import com.google.cloud.secretmanager.v1.SecretPayload;
import com.google.iam.v1.Binding;
import com.google.iam.v1.GetIamPolicyRequest;
import com.google.iam.v1.IAMPolicyGrpc;
import com.google.iam.v1.Policy;
import com.google.iam.v1.SetIamPolicyRequest;
import com.google.iam.v1.TestIamPermissionsRequest;
import com.google.protobuf.ByteString;
import com.google.pubsub.v1.GetTopicRequest;
import com.google.pubsub.v1.PublisherGrpc;
import com.google.type.Expr;
import io.floci.gcp.core.common.ProjectNumbers;
import io.floci.gcp.services.credentials.CredentialAccessBoundaryRule;
import io.floci.gcp.services.credentials.CredentialTokenService;
import io.floci.gcp.services.credentials.StoredCredentialToken;
import io.grpc.Channel;
import io.grpc.ClientInterceptors;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.MetadataUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.*;

/** Identical wire requests in both modes prove that the feature flag gates real denials. */
abstract class IamEnforcementContract {
    @Inject
    CredentialTokenService tokens;
    @Inject
    IamService policies;
    @TestHTTPResource
    URI endpoint;

    String project;
    String member;
    String credential;
    ManagedChannel channel;
    Channel authenticated;

    abstract boolean enforced();

    @BeforeEach
    void setup() {
        project = "projects/iam-" + UUID.randomUUID().toString().substring(0, 8);
        String email = "reader@" + project.substring("projects/".length()) + ".iam.gserviceaccount.com";
        member = "serviceAccount:" + email;
        credential = "Bearer " + tokens.mintImpersonatedToken(email, Instant.now().plusSeconds(300)).getTokenValue();
        channel = ManagedChannelBuilder.forAddress(endpoint.getHost(), endpoint.getPort()).usePlaintext().build();
        authenticated = withCredential(credential);
    }

    @AfterEach
    void closeChannel() throws InterruptedException {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }

    enum Denial { OTHER_PERMISSION, SIBLING, CONDITION }

    static Stream<Arguments> denialCases() {
        return Stream.of(Denial.values()).flatMap(denial -> Stream.of(false, true)
                .map(grpc -> Arguments.of(denial, grpc)));
    }

    @ParameterizedTest
    @MethodSource("denialCases")
    void eachNegativeHasAnIndependentTransportAssertion(Denial denial, boolean grpc) {
        grant(project, "roles/browser", denial == Denial.CONDITION ? "resource.name == 'excluded'" : null);
        String target = denial == Denial.SIBLING ? project + "-sibling" : project;
        if (grpc) {
            grpcDenied(() -> {
                if (denial == Denial.OTHER_PERMISSION) {
                    grpcSetPolicy(target);
                } else {
                    grpcRead(authenticated, target);
                }
            });
        } else {
            Response response = denial == Denial.OTHER_PERMISSION
                    ? request().header("Authorization", credential).contentType("application/json")
                            .body(Map.of("policy", policy("roles/owner", null))).post("/v1/" + target + ":setIamPolicy")
                    : request().header("Authorization", credential).get("/v1/" + target);
            restDenied(response);
        }
    }

    static Stream<Arguments> publicBindingCases() {
        return Stream.of("allUsers", "allAuthenticatedUsers").flatMap(member -> Stream.of(false, true)
                .map(grpc -> Arguments.of(member, grpc)));
    }

    @ParameterizedTest
    @MethodSource("publicBindingCases")
    void projectPolicyWritesRejectPublicMembersWithoutChangingStoredPolicy(String publicMember, boolean grpc) {
        grant(project, "roles/browser", null);
        if (grpc) {
            Runnable write = () -> IAMPolicyGrpc.newBlockingStub(channel).withDeadlineAfter(5, TimeUnit.SECONDS)
                    .setIamPolicy(SetIamPolicyRequest.newBuilder().setResource(project)
                            .setPolicy(Policy.newBuilder().addBindings(Binding.newBuilder()
                                    .setRole("roles/browser").addMembers(publicMember))).build());
            if (enforced()) {
                StatusRuntimeException error = assertThrows(StatusRuntimeException.class, write::run);
                assertEquals(Status.Code.INVALID_ARGUMENT, error.getStatus().getCode());
                assertTrue(error.getMessage().contains(publicMember));
            } else {
                write.run();
            }
        } else {
            Response response = request().contentType("application/json")
                    .body(Map.of("policy", Map.of("bindings", List.of(
                            Map.of("role", "roles/browser", "members", List.of(publicMember))))))
                    .post("/v1/" + project + ":setIamPolicy");
            response.then().statusCode(enforced() ? 400 : 200);
            if (enforced()) {
                response.then().body("error.status", equalTo("INVALID_ARGUMENT"))
                        .body("error.message", containsString(publicMember));
            }
        }
        assertEquals(enforced() ? member : publicMember, grpcRead(channel, project).getBindings(0).getMembers(0));
    }

    @ParameterizedTest
    @ValueSource(strings = {"allUsers", "allAuthenticatedUsers"})
    void legacyPublicProjectBindingsCannotGrantAccessOrPermissions(String publicMember) {
        grant(project, "roles/browser", null);
        // Simulate a policy persisted while enforcement was disabled in the memory-backed fixture.
        policies.policyForEvaluation(project).setBindings(List.of(
                Map.of("role", "roles/browser", "members", List.of(publicMember))));
        Response read = request().header("Authorization", credential).get("/v1/" + project);
        Response permissions = request().header("Authorization", credential).contentType("application/json")
                .body(Map.of("permissions", List.of("resourcemanager.projects.get")))
                .post("/v1/" + project + ":testIamPermissions");
        Runnable grpcPermissions = () -> IAMPolicyGrpc.newBlockingStub(authenticated).withDeadlineAfter(5, TimeUnit.SECONDS)
                .testIamPermissions(TestIamPermissionsRequest.newBuilder().setResource(project)
                        .addPermissions("resourcemanager.projects.get").build());
        if (enforced()) {
            read.then().statusCode(400).body("error.status", equalTo("INVALID_ARGUMENT"))
                    .body("error.message", containsString(publicMember));
            permissions.then().statusCode(400).body("error.status", equalTo("INVALID_ARGUMENT"));
            assertEquals(Status.Code.INVALID_ARGUMENT, assertThrows(StatusRuntimeException.class,
                    () -> grpcRead(authenticated, project)).getStatus().getCode());
            assertEquals(Status.Code.INVALID_ARGUMENT, assertThrows(StatusRuntimeException.class,
                    grpcPermissions::run).getStatus().getCode());
        } else {
            read.then().statusCode(200);
            permissions.then().statusCode(200);
            grpcRead(authenticated, project);
            grpcPermissions.run();
        }
    }

    @Test
    void browserCanReadMetadataAndPolicyAndPermissionsAreEvaluatedOnBothTransports() {
        grant(project, "roles/browser", null);
        request().header("Authorization", credential).get("/v1/" + project).then().statusCode(200);
        request().header("Authorization", credential).contentType("application/json").body(Map.of())
                .post("/v1/" + project + ":getIamPolicy").then().statusCode(200)
                .body("bindings[0].role", equalTo("roles/browser"));
        assertEquals("roles/browser", grpcRead(authenticated, project).getBindings(0).getRole());
        List<String> permissions = List.of("resourcemanager.projects.get", "resourcemanager.projects.setIamPolicy");
        List<String> expected = enforced() ? List.of(permissions.getFirst()) : permissions;
        request().header("Authorization", credential).contentType("application/json")
                .body(Map.of("permissions", permissions)).post("/v1/" + project + ":testIamPermissions")
                .then().statusCode(200).body("permissions", equalTo(expected));
        assertEquals(expected, IAMPolicyGrpc.newBlockingStub(authenticated).withDeadlineAfter(5, TimeUnit.SECONDS)
                .testIamPermissions(TestIamPermissionsRequest.newBuilder().setResource(project)
                        .addAllPermissions(permissions).build()).getPermissionsList());
    }

    @Test
    void policyAdminCanMutateThroughBothTransportsAndRestBodySurvivesTheFilter() {
        grant(project, "roles/resourcemanager.projectIamAdmin", null);
        request().header("Authorization", credential).contentType("application/json")
                .body(Map.of("policy", policy("roles/owner", null)))
                .post("/v1/" + project + ":setIamPolicy").then().statusCode(200)
                .body("bindings[0].role", equalTo("roles/owner"));
        grpcSetPolicy(project);
        assertEquals("roles/browser", grpcRead(authenticated, project).getBindings(0).getRole());
    }

    @Test
    void conditionsUseProjectAttributesOverBothTransports() {
        grant(project, "roles/browser", "resource.name == '" + project
                + "' && resource.service == 'cloudresourcemanager.googleapis.com'");
        request().header("Authorization", credential).get("/v1/" + project).then().statusCode(200);
        grpcRead(authenticated, project);
    }

    @Test
    void protobufConditionWithoutDescriptionCanBeEvaluated() {
        IAMPolicyGrpc.newBlockingStub(channel).withDeadlineAfter(5, TimeUnit.SECONDS)
                .setIamPolicy(SetIamPolicyRequest.newBuilder().setResource(project)
                        .setPolicy(Policy.newBuilder().setVersion(3).addBindings(Binding.newBuilder()
                                .setRole("roles/browser").addMembers(member)
                                .setCondition(Expr.newBuilder().setTitle("scope")
                                        .setExpression("resource.name == '" + project + "'")))).build());
        grpcRead(authenticated, project);
        request().header("Authorization", credential).get("/v1/" + project).then().statusCode(200);
    }

    @Test
    void deniedMutationLeavesPolicyUnchanged() {
        grant(project, "roles/browser", null);
        grpcDenied(() -> grpcSetPolicy(project + "-ungranted"));
        assertEquals(enforced() ? 0 : 1, grpcRead(channel, project + "-ungranted").getBindingsCount());
    }

    @Test
    void unknownRoleDoesNotGrantOverEitherTransport() {
        grant(project, "roles/custom.unimplemented", null);
        Response response = request().header("Authorization", credential).get("/v1/" + project);
        restDenied(response);
        grpcDenied(() -> grpcRead(authenticated, project));
    }

    @Test
    void unknownRoleForAnotherPrincipalDoesNotBlockTheCaller() {
        Map<String, Object> unrelated = Map.of(
                "role", "roles/custom.unimplemented",
                "members", List.of("serviceAccount:publisher@other.iam.gserviceaccount.com"));
        Map<String, Object> callerGrant = Map.of(
                "role", "roles/browser",
                "members", List.of(member));
        request().contentType("application/json")
                .body(Map.of("policy", Map.of("version", 1,
                        "bindings", List.of(unrelated, callerGrant))))
                .post("/v1/" + project + ":setIamPolicy").then().statusCode(200);

        request().header("Authorization", credential).get("/v1/" + project).then().statusCode(200);
        grpcRead(authenticated, project);
    }

    @Test
    void unknownRoleForCallerDoesNotBlockKnownGrantOrValidateItsCondition() {
        Map<String, Object> unsupported = Map.of(
                "role", "roles/custom.unimplemented",
                "members", List.of(member),
                "condition", Map.of("title", "unsupported", "expression", "resource.name.matches('.*')"));
        Map<String, Object> callerGrant = Map.of(
                "role", "roles/browser",
                "members", List.of(member));
        request().contentType("application/json")
                .body(Map.of("policy", Map.of("version", 3,
                        "bindings", List.of(unsupported, callerGrant))))
                .post("/v1/" + project + ":setIamPolicy").then().statusCode(200);

        request().header("Authorization", credential).get("/v1/" + project).then().statusCode(200);
        grpcRead(authenticated, project);
    }

    @Test
    void unsupportedConditionsAreDiagnosable() {
        grant(project, "roles/browser", "resource.name.matches('.*')");
        Response response = request().header("Authorization", credential).get("/v1/" + project);
        if (enforced()) {
            response.then().statusCode(400).body("error.message", containsString("Unsupported IAM condition"));
            assertEquals(Status.Code.INVALID_ARGUMENT, assertThrows(StatusRuntimeException.class,
                    () -> grpcRead(authenticated, project)).getStatus().getCode());
        } else {
            response.then().statusCode(200);
            grpcRead(authenticated, project);
        }
    }

    @Test
    void anonymousAndExternalCredentialsKeepBypass() {
        request().get("/v1/" + project).then().statusCode(200);
        request().header("Authorization", "Bearer external-token").get("/v1/" + project).then().statusCode(200);
        grpcRead(channel, project);
        grpcRead(withCredential("Bearer external-token"), project);
    }

    @ParameterizedTest
    @ValueSource(strings = {"unimplemented/resource", "schemas/deferred"})
    void sharedIamMixinRejectsUnmappedResourceKindsLoudly(String suffix) {
        String unknown = project + "/" + suffix;
        if (enforced()) {
            StatusRuntimeException exception = assertThrows(StatusRuntimeException.class, () -> grpcRead(authenticated, unknown));
            assertEquals(Status.Code.FAILED_PRECONDITION, exception.getStatus().getCode());
            assertTrue(exception.getMessage().contains(unknown));
        } else if (suffix.startsWith("unimplemented") || suffix.startsWith("schemas")) {
            grpcRead(authenticated, unknown);
        } else {
            // Existing resource resolvers reject absent topics and secrets in disabled mode.
            assertEquals(Status.Code.NOT_FOUND, assertThrows(StatusRuntimeException.class,
                    () -> grpcRead(authenticated, unknown)).getStatus().getCode());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unknownOrExpiredFlociTokenIsUnauthenticatedOverBothTransports(boolean expired) {
        StoredCredentialToken token = tokens.mintImpersonatedToken("expired@p.iam.gserviceaccount.com",
                Instant.now().plusSeconds(300));
        token.setExpireTime(Instant.now().minusSeconds(1));
        String invalid = expired ? "Bearer " + token.getTokenValue() : "Bearer floci-gcp-impersonated-missing";
        Response response = request().header("Authorization", invalid).get("/v1/" + project);
        response.then().statusCode(enforced() ? 401 : 200);
        if (enforced()) {
            assertEquals(Status.Code.UNAUTHENTICATED, assertThrows(StatusRuntimeException.class,
                    () -> grpcRead(withCredential(invalid), project)).getStatus().getCode());
            response.then().body("error.status", equalTo("UNAUTHENTICATED"));
        } else {
            grpcRead(withCredential(invalid), project);
        }
    }

    // A token of a disabled or deleted account: Google answers ErrorInfo reason ACCOUNT_STATE_INVALID
    // (google/api/error_reason.proto), "the account associated with the provided access token is in an invalid
    // state, such as disabled or deleted", with 401 UNAUTHENTICATED and this message.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void disabledOrDeletedAccountsTokenIsUnauthenticatedOverBothTransports(boolean deleted) {
        String projectId = project.substring("projects/".length());
        policies.createServiceAccount(projectId, "reader", "reader", "");
        grant(project, "roles/browser", null);
        request().header("Authorization", credential).get("/v1/" + project).then().statusCode(200);
        grpcRead(authenticated, project);

        String email = member.substring("serviceAccount:".length());
        if (deleted) {
            policies.deleteServiceAccount(projectId, email);
        } else {
            policies.setServiceAccountDisabled(projectId, email, true);
        }

        Response response = request().header("Authorization", credential).get("/v1/" + project);
        if (enforced()) {
            response.then().statusCode(401)
                    .body("error.status", equalTo("UNAUTHENTICATED"))
                    .body("error.message", equalTo(ACCOUNT_STATE_INVALID_MESSAGE));
            StatusRuntimeException error = assertThrows(StatusRuntimeException.class,
                    () -> grpcRead(authenticated, project));
            assertEquals(Status.Code.UNAUTHENTICATED, error.getStatus().getCode());
            assertEquals(ACCOUNT_STATE_INVALID_MESSAGE, error.getStatus().getDescription());
        } else {
            response.then().statusCode(200);
            grpcRead(authenticated, project);
        }
    }

    private static final String ACCOUNT_STATE_INVALID_MESSAGE = "Request had invalid authentication credentials. "
            + "Expected OAuth 2 access token, login cookie or other valid authentication credential. "
            + "See https://developers.google.com/identity/sign-in/web/devconsole-project.";

    @Test
    void downscopedTokensCannotExpandTheirBoundaryIntoProjectIam() {
        grant(project, "roles/owner", null);
        CredentialAccessBoundaryRule rule = new CredentialAccessBoundaryRule("bucket", List.of("inRole:roles/storage.objectViewer"));
        for (String source : List.of(credential.substring("Bearer ".length()), "external-token")) {
            String token = "Bearer " + tokens.mintDownscopedToken(source, List.of(rule)).token().getTokenValue();
            restDenied(request().header("Authorization", token).get("/v1/" + project));
            grpcDenied(() -> grpcRead(withCredential(token), project));
        }
    }

    @Test
    void projectLifecycleRoutesAreAuthorized() {
        String visible = project.substring("projects/".length());
        String hidden = visible + "-h";
        request().contentType("application/json").body(Map.of("projectId", hidden, "name", "Hidden Project"))
                .post("/v1/projects").then().statusCode(200);
        grant(project, "roles/browser", null);

        request().header("Authorization", credential).queryParam("filter", "id:" + visible)
                .get("/v1/projects").then().statusCode(200).body("projects.projectId", equalTo(List.of(visible)));
        request().header("Authorization", credential).queryParam("filter", "id:" + hidden)
                .get("/v1/projects").then().statusCode(200)
                .body("projects.projectId", equalTo(enforced() ? List.of() : List.of(hidden)));

        request().header("Authorization", credential).contentType("application/json").body(Map.of())
                .post("/v1/" + project + ":getAncestry").then().statusCode(200);
        restDenied(request().header("Authorization", credential).contentType("application/json").body(Map.of())
                .post("/v1/projects/" + hidden + ":getAncestry"));

        Response undelete = request().header("Authorization", credential).contentType("application/json")
                .body(Map.of()).post("/v1/" + project + ":undelete");
        if (enforced()) {
            undelete.then().statusCode(403).body("error.status", equalTo("PERMISSION_DENIED"));
        } else {
            assertNotEquals(403, undelete.statusCode());
        }

        Response create = request().header("Authorization", credential).contentType("application/json")
                .body(Map.of("projectId", visible + "-c", "name", "Created Project")).post("/v1/projects");
        restDenied(create);
    }

    @Test
    void orgPolicyMethodsNeedTheirOwnPermissions() {
        String constraint = "constraints/compute.disableSerialPortAccess";
        Map<String, Object> policy = Map.of("policy", Map.of("constraint", constraint,
                "booleanPolicy", Map.of("enforced", true)));
        grant(project, "roles/browser", null);

        restDenied(orgPolicyCall("setOrgPolicy", policy));
        restDenied(orgPolicyCall("clearOrgPolicy", Map.of("constraint", constraint)));
        restDenied(orgPolicyCall("getOrgPolicy", Map.of("constraint", constraint)));
        restDenied(orgPolicyCall("listOrgPolicies", Map.of()));

        grant(project, "roles/orgpolicy.policyViewer", null);
        orgPolicyCall("getOrgPolicy", Map.of("constraint", constraint)).then().statusCode(200);
        orgPolicyCall("listOrgPolicies", Map.of()).then().statusCode(200);
        restDenied(orgPolicyCall("setOrgPolicy", policy));

        grant(project, "roles/orgpolicy.policyAdmin", null);
        orgPolicyCall("setOrgPolicy", policy).then().statusCode(200);
        orgPolicyCall("clearOrgPolicy", Map.of("constraint", constraint)).then().statusCode(200);
    }

    private Response orgPolicyCall(String method, Map<String, Object> body) {
        return request().header("Authorization", credential).contentType("application/json")
                .body(body).post("/v1/" + project + ":" + method);
    }

    @Test
    void projectNumberAndProjectIdShareOnePolicy() {
        String id = project.substring("projects/".length());
        String byNumber = "projects/" + ProjectNumbers.of(id);
        String other = id + "-n";
        request().contentType("application/json").body(Map.of("projectId", other, "name", "Other Project"))
                .post("/v1/projects").then().statusCode(200);
        request().get("/v1/" + project).then().statusCode(200);
        grant(byNumber, "roles/browser", null);

        request().contentType("application/json").body(Map.of())
                .post("/v1/" + project + ":getIamPolicy").then().statusCode(200)
                .body("bindings[0].role", equalTo("roles/browser"));
        assertEquals("roles/browser", grpcRead(authenticated, project).getBindings(0).getRole());
        assertEquals("roles/browser", grpcRead(authenticated, byNumber).getBindings(0).getRole());
        request().header("Authorization", credential).get("/v1/" + project).then().statusCode(200);
        request().header("Authorization", credential).get("/v1/" + byNumber).then().statusCode(200)
                .body("projectId", equalTo(id));
        List<String> permissions = List.of("resourcemanager.projects.get", "resourcemanager.projects.setIamPolicy");
        request().header("Authorization", credential).contentType("application/json")
                .body(Map.of("permissions", permissions)).post("/v1/" + byNumber + ":testIamPermissions")
                .then().statusCode(200)
                .body("permissions", equalTo(enforced() ? List.of(permissions.getFirst()) : permissions));

        restDenied(request().header("Authorization", credential)
                .get("/v1/projects/" + ProjectNumbers.of(other)));
    }

    @Test
    void projectBillingInfoReadNeedsProjectGet() {
        String id = project.substring("projects/".length());
        restDenied(request().header("Authorization", credential).get("/v1/" + project + "/billingInfo"));
        grant(project, "roles/browser", null);
        request().header("Authorization", credential).get("/v1/" + project + "/billingInfo")
                .then().statusCode(200).body("projectId", equalTo(id));
        request().header("Authorization", credential).get("/v1/projects/" + ProjectNumbers.of(id) + "/billingInfo")
                .then().statusCode(200).body("projectId", equalTo(id));
    }

    @Test
    void pubSubRequiresAGrantForRecognizedCredentials() {
        String topic = project + "/topics/deferred";
        request().contentType("application/json").body(Map.of()).put("/v1/" + topic).then().statusCode(200);
        if (enforced()) {
            restDenied(request().header("Authorization", credential).get("/v1/" + topic));
            grpcDenied(() -> PublisherGrpc.newBlockingStub(authenticated).withDeadlineAfter(5, TimeUnit.SECONDS)
                    .getTopic(GetTopicRequest.newBuilder().setTopic(topic).build()));
        } else {
            request().header("Authorization", credential).get("/v1/" + topic).then().statusCode(200);
            assertEquals(topic, PublisherGrpc.newBlockingStub(authenticated).withDeadlineAfter(5, TimeUnit.SECONDS)
                    .getTopic(GetTopicRequest.newBuilder().setTopic(topic).build()).getName());
        }
    }

    @Test
    void secretPayloadAndPolicyAreScopedAcrossRestAndGrpc() {
        String allowed = createSecret("allowed");
        String sibling = createSecret("sibling");
        String allowedVersion = addVersion(allowed);
        String siblingVersion = addVersion(sibling);
        grant(allowed, "roles/secretmanager.secretAccessor", null);

        request().header("Authorization", credential).get("/v1/" + allowedVersion + ":access")
                .then().statusCode(200);
        SecretManagerServiceGrpc.SecretManagerServiceBlockingStub stub = secretStub();
        assertEquals("payload", stub.accessSecretVersion(AccessSecretVersionRequest.newBuilder()
                .setName(allowedVersion).build()).getPayload().getData().toStringUtf8());

        restDenied(request().header("Authorization", credential).get("/v1/" + siblingVersion + ":access"));
        grpcDenied(() -> stub.accessSecretVersion(AccessSecretVersionRequest.newBuilder()
                .setName(siblingVersion).build()));
        restDenied(request().header("Authorization", credential).contentType("application/json")
                .body(Map.of()).post("/v1/" + siblingVersion + ":destroy"));
        grpcDenied(() -> stub.destroySecretVersion(DestroySecretVersionRequest.newBuilder()
                .setName(siblingVersion).build()));
        if (enforced()) {
            assertEquals("payload", SecretManagerServiceGrpc.newBlockingStub(channel)
                    .accessSecretVersion(AccessSecretVersionRequest.newBuilder()
                            .setName(siblingVersion).build()).getPayload().getData().toStringUtf8());
        }
        restDenied(request().header("Authorization", credential).get("/v1/" + allowed));
        grpcDenied(() -> stub.getSecret(GetSecretRequest.newBuilder().setName(allowed).build()));

        Map<String, Object> replacement = Map.of("policy", policy("roles/secretmanager.admin", null));
        restDenied(request().header("Authorization", credential).contentType("application/json")
                .body(replacement).post("/v1/" + allowed + ":setIamPolicy"));
        grpcDenied(() -> stub.setIamPolicy(SetIamPolicyRequest.newBuilder().setResource(allowed)
                .setPolicy(Policy.newBuilder().addBindings(Binding.newBuilder()
                        .setRole("roles/secretmanager.admin").addMembers(member))).build()));
        if (enforced()) {
            assertEquals("roles/secretmanager.secretAccessor", request().get("/v1/" + allowed + ":getIamPolicy")
                    .jsonPath().getString("bindings[0].role"));
        }

        List<String> expected = enforced() ? List.of("secretmanager.versions.access")
                : List.of("secretmanager.versions.access", "secretmanager.secrets.delete");
        List<String> requested = List.of("secretmanager.versions.access", "secretmanager.secrets.delete");
        assertEquals(expected, stub.testIamPermissions(TestIamPermissionsRequest.newBuilder()
                .setResource(allowed).addAllPermissions(requested).build()).getPermissionsList());
        assertEquals(expected, request().header("Authorization", credential).contentType("application/json")
                .body(Map.of("permissions", requested)).post("/v1/" + allowed + ":testIamPermissions")
                .jsonPath().getList("permissions", String.class));
    }

    @Test
    void regionalSecretNamesAnswerUnimplementedOnBothTransports() {
        grant(project, "roles/secretmanager.admin", null);
        String secret = project + "/locations/us-central1/secrets/regional";
        String version = secret + "/versions/1";

        request().header("Authorization", credential).get("/v1/" + secret)
                .then().statusCode(501).body("error.status", equalTo("UNIMPLEMENTED"));
        request().header("Authorization", credential).get("/v1/" + version + ":access")
                .then().statusCode(501).body("error.status", equalTo("UNIMPLEMENTED"));

        SecretManagerServiceGrpc.SecretManagerServiceBlockingStub stub = secretStub();
        grpcUnimplemented(() -> stub.getSecret(GetSecretRequest.newBuilder().setName(secret).build()));
        grpcUnimplemented(() -> stub.accessSecretVersion(AccessSecretVersionRequest.newBuilder()
                .setName(version).build()));
        grpcUnimplemented(() -> stub.addSecretVersion(AddSecretVersionRequest.newBuilder().setParent(secret)
                .setPayload(SecretPayload.newBuilder().setData(ByteString.copyFromUtf8("payload"))).build()));
        grpcUnimplemented(() -> stub.getIamPolicy(GetIamPolicyRequest.newBuilder().setResource(secret).build()));
        grpcUnimplemented(() -> stub.listSecrets(ListSecretsRequest.newBuilder()
                .setParent(project + "/locations/us-central1").build()));
    }

    private static void grpcUnimplemented(Runnable operation) {
        StatusRuntimeException exception = assertThrows(StatusRuntimeException.class, operation::run);
        assertEquals(Status.Code.UNIMPLEMENTED, exception.getStatus().getCode(), exception.getMessage());
    }

    @Test
    void projectConditionControlsSecretCreationBeforeMutation() {
        grant(project, "roles/secretmanager.admin", "resource.name == '" + project + "'");
        String restName = project + "/secrets/created-rest";
        request().header("Authorization", credential).contentType("application/json")
                .queryParam("secretId", "created-rest")
                .body(Map.of("replication", Map.of("automatic", Map.of())))
                .post("/v1/" + project + "/secrets").then().statusCode(200);
        assertEquals(restName, request().get("/v1/" + restName).jsonPath().getString("name"));
        String grpcName = project + "/secrets/created-grpc";
        assertEquals(grpcName, secretStub().createSecret(CreateSecretRequest.newBuilder()
                .setParent(project).setSecretId("created-grpc").setSecret(Secret.newBuilder()
                        .setReplication(Replication.newBuilder().setAutomatic(Replication.Automatic.getDefaultInstance())))
                .build()).getName());

        grant(project, "roles/secretmanager.admin", "resource.name == 'excluded'");
        restDenied(request().header("Authorization", credential).contentType("application/json")
                .queryParam("secretId", "denied-rest")
                .body(Map.of("replication", Map.of("automatic", Map.of())))
                .post("/v1/" + project + "/secrets"));
        grpcDenied(() -> secretStub().createSecret(CreateSecretRequest.newBuilder()
                .setParent(project).setSecretId("denied-grpc").setSecret(Secret.newBuilder()
                        .setReplication(Replication.newBuilder().setAutomatic(Replication.Automatic.getDefaultInstance())))
                .build()));
        if (enforced()) {
            assertEquals(404, request().get("/v1/" + project + "/secrets/denied-rest").statusCode());
            assertEquals(404, request().get("/v1/" + project + "/secrets/denied-grpc").statusCode());
        }
    }

    @Test
    void projectConditionScopesVersionPayloadByResourceName() {
        String allowedVersion = addVersion(createSecret("condition-allowed"));
        String siblingVersion = addVersion(createSecret("condition-sibling"));
        String allowedSecret = allowedVersion.substring(0, allowedVersion.indexOf("/versions/"));
        grant(project, "roles/secretmanager.secretAccessor",
                "resource.service == 'secretmanager.googleapis.com'"
                        + " && resource.type == 'secretmanager.googleapis.com/SecretVersion'"
                        + " && resource.name.startsWith('" + allowedSecret + "/versions/')");

        request().header("Authorization", credential).get("/v1/" + allowedVersion + ":access")
                .then().statusCode(200);
        assertEquals("payload", secretStub().accessSecretVersion(AccessSecretVersionRequest.newBuilder()
                .setName(allowedVersion).build()).getPayload().getData().toStringUtf8());
        restDenied(request().header("Authorization", credential).get("/v1/" + siblingVersion + ":access"));
        grpcDenied(() -> secretStub().accessSecretVersion(AccessSecretVersionRequest.newBuilder()
                .setName(siblingVersion).build()));
    }

    @Test
    void secretManagerEditorCanAddVersionsButCannotReadPayload() {
        String secret = createSecret("editor-scope");
        grant(secret, "roles/secretmanager.editor", null);
        SecretPayload payload = SecretPayload.newBuilder().setData(ByteString.copyFromUtf8("editor-data")).build();
        String version = secretStub().addSecretVersion(AddSecretVersionRequest.newBuilder()
                .setParent(secret).setPayload(payload).build()).getName();
        assertEquals(version, request().get("/v1/" + version).jsonPath().getString("name"));
        restDenied(request().header("Authorization", credential).get("/v1/" + version + ":access"));
        grpcDenied(() -> secretStub().accessSecretVersion(AccessSecretVersionRequest.newBuilder()
                .setName(version).build()));
    }

    @Test
    void domainScopedProjectsAreCheckedLikeOthers() {
        String domainProject = "projects/example.com:iam-" + UUID.randomUUID().toString().substring(0, 8);
        String readable = createSecret(domainProject, "readable");
        String sibling = createSecret(domainProject, "sibling");
        String version = addVersion(readable);
        String siblingVersion = addVersion(sibling);
        grant(readable, "roles/secretmanager.secretAccessor", null);
        grant(domainProject, "roles/browser", null);

        assertEquals("payload", secretStub().accessSecretVersion(AccessSecretVersionRequest.newBuilder()
                .setName(version).build()).getPayload().getData().toStringUtf8());
        request().header("Authorization", credential).get("/v1/" + version + ":access").then().statusCode(200);
        grpcDenied(() -> secretStub().accessSecretVersion(AccessSecretVersionRequest.newBuilder()
                .setName(siblingVersion).build()));
        grpcDenied(() -> secretStub().addSecretVersion(AddSecretVersionRequest.newBuilder().setParent(readable)
                .setPayload(SecretPayload.newBuilder().setData(ByteString.copyFromUtf8("more"))).build()));
        request().header("Authorization", credential).get("/v1/" + domainProject).then().statusCode(200)
                .body("projectId", equalTo(domainProject.substring("projects/".length())));
        restDenied(request().header("Authorization", credential).contentType("application/json")
                .body(Map.of("policy", policy("roles/owner", null))).post("/v1/" + domainProject + ":setIamPolicy"));
    }

    @Test
    void sharedIamMixinRejectsSecretVersionPolicyWrites() {
        String version = addVersion(createSecret("version-policy"));
        grant(project, "roles/secretmanager.admin", null);
        Runnable write = () -> IAMPolicyGrpc.newBlockingStub(authenticated).withDeadlineAfter(5, TimeUnit.SECONDS)
                .setIamPolicy(SetIamPolicyRequest.newBuilder().setResource(version)
                        .setPolicy(Policy.newBuilder().addBindings(Binding.newBuilder()
                                .setRole("roles/secretmanager.secretAccessor").addMembers(member))).build());
        if (enforced()) {
            StatusRuntimeException error = assertThrows(StatusRuntimeException.class, write::run);
            assertEquals(Status.Code.FAILED_PRECONDITION, error.getStatus().getCode());
        } else {
            write.run();
        }
    }

    @Test
    void sharedIamSecretPolicyWriteIsVisibleThroughSecretManager() {
        String secret = createSecret("shared-policy");
        grant(secret, "roles/secretmanager.admin", null);
        IAMPolicyGrpc.IAMPolicyBlockingStub shared = IAMPolicyGrpc.newBlockingStub(authenticated)
                .withDeadlineAfter(5, TimeUnit.SECONDS);
        Policy viewer = Policy.newBuilder().addBindings(Binding.newBuilder()
                .setRole("roles/secretmanager.viewer").addMembers(member)).build();

        Policy saved = shared.setIamPolicy(SetIamPolicyRequest.newBuilder()
                .setResource(secret).setPolicy(viewer).build());
        assertEquals("roles/secretmanager.viewer", saved.getBindings(0).getRole());
        assertEquals(saved, SecretManagerServiceGrpc.newBlockingStub(channel)
                .withDeadlineAfter(5, TimeUnit.SECONDS)
                .getIamPolicy(GetIamPolicyRequest.newBuilder().setResource(secret).build()));
        assertEquals(saved, grpcRead(authenticated, secret));

        Runnable secondWrite = () -> shared.setIamPolicy(SetIamPolicyRequest.newBuilder()
                .setResource(secret).setPolicy(viewer).build());
        if (enforced()) {
            grpcDenied(secondWrite);
        } else {
            secondWrite.run();
        }
    }

    private String createSecret(String id) {
        return createSecret(project, id);
    }

    private String createSecret(String parent, String id) {
        return request().contentType("application/json").queryParam("secretId", id)
                .body(Map.of("replication", Map.of("automatic", Map.of())))
                .post("/v1/" + parent + "/secrets").then().statusCode(200)
                .extract().jsonPath().getString("name");
    }

    private String addVersion(String secret) {
        return SecretManagerServiceGrpc.newBlockingStub(channel).withDeadlineAfter(5, TimeUnit.SECONDS)
                .addSecretVersion(AddSecretVersionRequest.newBuilder().setParent(secret)
                        .setPayload(SecretPayload.newBuilder().setData(ByteString.copyFromUtf8("payload")))
                        .build()).getName();
    }

    private SecretManagerServiceGrpc.SecretManagerServiceBlockingStub secretStub() {
        return SecretManagerServiceGrpc.newBlockingStub(authenticated).withDeadlineAfter(5, TimeUnit.SECONDS);
    }

    private Channel withCredential(String token) {
        Metadata headers = new Metadata();
        headers.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), token);
        return ClientInterceptors.intercept(channel, MetadataUtils.newAttachHeadersInterceptor(headers));
    }

    private Policy grpcRead(Channel transport, String resource) {
        return IAMPolicyGrpc.newBlockingStub(transport).withDeadlineAfter(5, TimeUnit.SECONDS)
                .getIamPolicy(GetIamPolicyRequest.newBuilder().setResource(resource).build());
    }

    private void grpcSetPolicy(String resource) {
        IAMPolicyGrpc.newBlockingStub(authenticated).withDeadlineAfter(5, TimeUnit.SECONDS)
                .setIamPolicy(SetIamPolicyRequest.newBuilder().setResource(resource)
                        .setPolicy(Policy.newBuilder().addBindings(Binding.newBuilder()
                                .setRole("roles/browser").addMembers(member))).build());
    }

    private static RequestSpecification request() {
        return given().urlEncodingEnabled(false);
    }

    private void grant(String resource, String role, String condition) {
        request().contentType("application/json").body(Map.of("policy", policy(role, condition)))
                .post("/v1/" + resource + ":setIamPolicy").then().statusCode(200);
    }

    private Map<String, Object> policy(String role, String condition) {
        Map<String, Object> binding = condition == null ? Map.of("role", role, "members", List.of(member))
                : Map.of("role", role, "members", List.of(member), "condition", Map.of("title", "scope", "expression", condition));
        return Map.of("version", condition == null ? 1 : 3, "bindings", List.of(binding));
    }

    private void restDenied(Response response) {
        response.then().statusCode(enforced() ? 403 : 200);
        if (enforced()) {
            response.then().body("error.status", equalTo("PERMISSION_DENIED"));
        }
    }

    private void grpcDenied(Runnable operation) {
        if (enforced()) {
            StatusRuntimeException exception = assertThrows(StatusRuntimeException.class, operation::run);
            assertEquals(Status.Code.PERMISSION_DENIED, exception.getStatus().getCode(), exception.getMessage());
        } else {
            operation.run();
        }
    }
}
