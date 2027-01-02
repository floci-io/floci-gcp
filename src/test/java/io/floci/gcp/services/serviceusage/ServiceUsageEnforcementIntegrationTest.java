package io.floci.gcp.services.serviceusage;

import com.google.bigtable.admin.v2.BigtableTableAdminGrpc;
import com.google.bigtable.admin.v2.ListTablesRequest;
import com.google.bigtable.v2.BigtableGrpc;
import com.google.bigtable.v2.MutateRowRequest;
import com.google.bigtable.v2.Mutation;
import com.google.cloud.bigquery.storage.v1.AppendRowsRequest;
import com.google.cloud.bigquery.storage.v1.AppendRowsResponse;
import com.google.cloud.bigquery.storage.v1.BigQueryReadGrpc;
import com.google.cloud.bigquery.storage.v1.BigQueryWriteGrpc;
import com.google.cloud.bigquery.storage.v1.CreateReadSessionRequest;
import com.google.cloud.bigquery.storage.v1.CreateWriteStreamRequest;
import com.google.cloud.bigquery.storage.v1.ReadSession;
import com.google.cloud.secretmanager.v1.Secret;
import com.google.cloud.secretmanager.v1.SecretManagerServiceGrpc;
import com.google.cloud.secretmanager.v1.UpdateSecretRequest;
import com.google.datastore.v1.LookupRequest;
import com.google.firestore.v1.BatchGetDocumentsRequest;
import com.google.firestore.v1.CommitRequest;
import com.google.firestore.v1.Document;
import com.google.firestore.v1.FirestoreGrpc;
import com.google.firestore.v1.Write;
import com.google.logging.v2.ConfigServiceV2Grpc;
import com.google.logging.v2.CreateSinkRequest;
import com.google.logging.v2.DeleteSinkRequest;
import com.google.logging.v2.GetSinkRequest;
import com.google.logging.v2.ListLogEntriesRequest;
import com.google.logging.v2.LogEntry;
import com.google.logging.v2.LogSink;
import com.google.logging.v2.LoggingServiceV2Grpc;
import com.google.logging.v2.WriteLogEntriesRequest;
import com.google.monitoring.v3.AlertPolicyServiceGrpc;
import com.google.monitoring.v3.ListAlertPoliciesRequest;
import com.google.monitoring.v3.ListNotificationChannelsRequest;
import com.google.monitoring.v3.ListUptimeCheckConfigsRequest;
import com.google.monitoring.v3.NotificationChannelServiceGrpc;
import com.google.monitoring.v3.UptimeCheckServiceGrpc;
import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import com.google.protobuf.FieldMask;
import com.google.pubsub.v1.CommitSchemaRequest;
import com.google.pubsub.v1.CreateSnapshotRequest;
import com.google.pubsub.v1.DeadLetterPolicy;
import com.google.pubsub.v1.Encoding;
import com.google.pubsub.v1.GetTopicRequest;
import com.google.pubsub.v1.PublisherGrpc;
import com.google.pubsub.v1.Schema;
import com.google.pubsub.v1.SchemaServiceGrpc;
import com.google.pubsub.v1.SchemaSettings;
import com.google.pubsub.v1.SeekRequest;
import com.google.pubsub.v1.Snapshot;
import com.google.pubsub.v1.SubscriberGrpc;
import com.google.pubsub.v1.Subscription;
import com.google.pubsub.v1.Topic;
import com.google.pubsub.v1.UpdateSnapshotRequest;
import com.google.pubsub.v1.UpdateSubscriptionRequest;
import com.google.pubsub.v1.UpdateTopicRequest;
import com.google.rpc.Code;
import com.google.rpc.ErrorInfo;
import com.google.storage.v2.CancelResumableWriteRequest;
import com.google.storage.v2.GetBucketRequest;
import com.google.storage.v2.GetObjectRequest;
import com.google.storage.v2.QueryWriteStatusRequest;
import com.google.storage.v2.StartResumableWriteRequest;
import com.google.storage.v2.StorageGrpc;
import com.google.storage.v2.WriteObjectRequest;
import com.google.storage.v2.WriteObjectResponse;
import com.google.storage.v2.WriteObjectSpec;
import io.floci.gcp.core.common.ProjectNumbers;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.StatusProto;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.StreamObserver;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(ServiceUsageEnforcementIntegrationTest.EnforceProfile.class)
class ServiceUsageEnforcementIntegrationTest {

    private static final String DEFAULT_PROJECT = "test-project";

    @TestHTTPResource
    URI endpoint;

    private ManagedChannel channel;

    @BeforeEach
    void openChannel() {
        channel = ManagedChannelBuilder.forAddress(endpoint.getHost(), endpoint.getPort()).usePlaintext().build();
    }

    @AfterEach
    void closeChannel() throws InterruptedException {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }

    @Test
    void disabledApiIsRejectedWithServiceDisabledErrorInfo() {
        String project = "su-enforce-rest";
        given().contentType("application/json").body("{}")
                .when().put("/v1/projects/" + project + "/topics/topic1")
                .then().statusCode(403)
                .body("error.code", equalTo(403))
                .body("error.status", equalTo("PERMISSION_DENIED"))
                .body("error.message", startsWith(
                        "Cloud Pub/Sub API has not been used in project " + project + " before or it is disabled."))
                .body("error.errors[0].reason", equalTo("accessNotConfigured"))
                .body("error.details[0].'@type'", equalTo("type.googleapis.com/google.rpc.ErrorInfo"))
                .body("error.details[0].reason", equalTo("SERVICE_DISABLED"))
                .body("error.details[0].domain", equalTo("googleapis.com"))
                .body("error.details[0].metadata.service", equalTo("pubsub.googleapis.com"))
                .body("error.details[0].metadata.consumer", equalTo("projects/" + project));
    }

    @Test
    void enableUnblocksAndDisableBlocksAgainPerProject() {
        String project = "su-enforce-toggle";
        enable(project, "pubsub.googleapis.com");

        given().contentType("application/json").body("{}")
                .when().put("/v1/projects/" + project + "/topics/topic1")
                .then().statusCode(200);
        given().contentType("application/json").body("{}")
                .when().put("/v1/projects/su-enforce-other/topics/topic1")
                .then().statusCode(403);

        given().urlEncodingEnabled(false).contentType("application/json").body("{}")
                .when().post("/v1/projects/" + project + "/services/pubsub.googleapis.com:disable")
                .then().statusCode(200);
        given().when().get("/v1/projects/" + project + "/topics/topic1")
                .then().statusCode(403)
                .body("error.details[0].reason", equalTo("SERVICE_DISABLED"));
    }

    @Test
    void restResourcesOutsideTheEnabledFlagAreGated() {
        String project = "su-enforce-secrets";
        given().when().get("/v1/projects/" + project + "/secrets")
                .then().statusCode(403)
                .body("error.details[0].metadata.service", equalTo("secretmanager.googleapis.com"));

        enable(project, "secretmanager.googleapis.com");
        given().when().get("/v1/projects/" + project + "/secrets")
                .then().statusCode(200);
    }

    @Test
    void exemptApisAlwaysWork() {
        String project = "su-enforce-exempt";
        given().when().get("/v1/projects/" + project + "/services")
                .then().statusCode(200);
        given().when().get("/v1/projects/" + project)
                .then().statusCode(200)
                .body("projectId", equalTo(project));
    }

    @Test
    void defaultEnabledServicesWorkUntilDisabled() {
        String project = "su-enforce-defaults";
        given().when().get("/storage/v1/b?project=" + project)
                .then().statusCode(200);
        given().when().get("/v1/projects/" + project + "/services/storage.googleapis.com")
                .then().statusCode(200)
                .body("state", equalTo("ENABLED"));
        given().queryParam("filter", "state:ENABLED")
                .when().get("/v1/projects/" + project + "/services")
                .then().statusCode(200)
                .body("services.name", hasItem("projects/" + project + "/services/storage.googleapis.com"));

        given().urlEncodingEnabled(false).contentType("application/json").body("{}")
                .when().post("/v1/projects/" + project + "/services/storage.googleapis.com:disable")
                .then().statusCode(200);
        given().when().get("/storage/v1/b?project=" + project)
                .then().statusCode(403)
                .body("error.details[0].metadata.service", equalTo("storage.googleapis.com"));
    }

    @Test
    void projectNumberReadsTheStateSavedUnderTheProjectId() {
        String project = "su-enforce-number";
        String number = ProjectNumbers.of(project);
        given().when().get("/storage/v1/b?project=" + project)
                .then().statusCode(200);
        given().when().get("/storage/v1/b?project=" + number)
                .then().statusCode(200);

        disable(project, "storage.googleapis.com");

        given().when().get("/storage/v1/b?project=" + number)
                .then().statusCode(403)
                .body("error.details[0].reason", equalTo("SERVICE_DISABLED"))
                .body("error.details[0].metadata.service", equalTo("storage.googleapis.com"));
    }

    @Test
    void enablingByProjectNumberEnablesTheProjectId() {
        String project = "su-enforce-number-enable";
        String number = ProjectNumbers.of(project);
        given().when().get("/v1/projects/" + project + "/services/secretmanager.googleapis.com")
                .then().statusCode(200)
                .body("state", equalTo("DISABLED"));

        enable(number, "secretmanager.googleapis.com");

        given().when().get("/v1/projects/" + project + "/secrets")
                .then().statusCode(200);
        given().when().get("/v1/projects/" + project + "/services/secretmanager.googleapis.com")
                .then().statusCode(200)
                .body("state", equalTo("ENABLED"));
    }

    @Test
    void grpcRequestNamingTheProjectNumberIsCheckedAgainstTheProjectId() {
        String project = "su-enforce-number-grpc";
        String number = ProjectNumbers.of(project);
        given().when().get("/v1/projects/" + project + "/services/pubsub.googleapis.com")
                .then().statusCode(200);
        PublisherGrpc.PublisherBlockingStub publisher = PublisherGrpc.newBlockingStub(channel)
                .withDeadlineAfter(10, TimeUnit.SECONDS);
        Topic topic = Topic.newBuilder().setName("projects/" + number + "/topics/topic-n1").build();

        StatusRuntimeException error = assertThrows(StatusRuntimeException.class, () -> publisher.createTopic(topic));
        assertEquals(Status.Code.PERMISSION_DENIED, error.getStatus().getCode());

        enable(project, "pubsub.googleapis.com");
        assertEquals("projects/" + project + "/topics/topic-n1", publisher.createTopic(topic).getName());
    }

    @Test
    void grpcCallIsRejectedUntilApiIsEnabled() {
        String project = "su-enforce-grpc";
        PublisherGrpc.PublisherBlockingStub publisher = PublisherGrpc.newBlockingStub(channel)
                .withDeadlineAfter(10, TimeUnit.SECONDS);
        Topic topic = Topic.newBuilder().setName("projects/" + project + "/topics/topic-g1").build();

        StatusRuntimeException error = assertThrows(StatusRuntimeException.class, () -> publisher.createTopic(topic));
        assertEquals(Status.Code.PERMISSION_DENIED, error.getStatus().getCode());
        assertTrue(error.getStatus().getDescription().startsWith(
                "Cloud Pub/Sub API has not been used in project " + project));
        ErrorInfo info = errorInfo(error);
        assertEquals("SERVICE_DISABLED", info.getReason());
        assertEquals("googleapis.com", info.getDomain());
        assertEquals("pubsub.googleapis.com", info.getMetadataOrThrow("service"));
        assertEquals("projects/" + project, info.getMetadataOrThrow("consumer"));

        enable(project, "pubsub.googleapis.com");
        assertEquals(topic.getName(), publisher.createTopic(topic).getName());
    }

    @Test
    void bigtableDataCallsAreGatedOnTheProjectTheirTableOrViewNames() {
        String project = "su-enforce-bigtable";
        String table = "projects/" + project + "/instances/i1/tables/t1";
        BigtableGrpc.BigtableBlockingStub bigtable = BigtableGrpc.newBlockingStub(channel)
                .withDeadlineAfter(10, TimeUnit.SECONDS);
        Mutation mutation = Mutation.newBuilder().setDeleteFromRow(Mutation.DeleteFromRow.getDefaultInstance())
                .build();
        MutateRowRequest byTable = MutateRowRequest.newBuilder().setTableName(table)
                .setRowKey(ByteString.copyFromUtf8("r1")).addMutations(mutation).build();
        MutateRowRequest byView = byTable.toBuilder().clearTableName()
                .setAuthorizedViewName(table + "/authorizedViews/v1").build();

        for (MutateRowRequest request : List.of(byTable, byView)) {
            StatusRuntimeException error = assertThrows(StatusRuntimeException.class,
                    () -> bigtable.mutateRow(request));
            assertEquals(Status.Code.PERMISSION_DENIED, error.getStatus().getCode());
            ErrorInfo info = errorInfo(error);
            assertEquals("bigtable.googleapis.com", info.getMetadataOrThrow("service"));
            assertEquals("projects/" + project, info.getMetadataOrThrow("consumer"));
        }

        enable(project, "bigtable.googleapis.com");
        for (MutateRowRequest request : List.of(byTable, byView)) {
            StatusRuntimeException error = assertThrows(StatusRuntimeException.class,
                    () -> bigtable.mutateRow(request));
            assertEquals(Status.Code.NOT_FOUND, error.getStatus().getCode());
        }
    }

    @Test
    void bigtableTableAdminIsGatedApartFromTheDataApi() {
        String project = "su-enforce-bigtable-admin";
        BigtableTableAdminGrpc.BigtableTableAdminBlockingStub admin = BigtableTableAdminGrpc.newBlockingStub(channel)
                .withDeadlineAfter(10, TimeUnit.SECONDS);
        ListTablesRequest list = ListTablesRequest.newBuilder().setParent("projects/" + project + "/instances/i1")
                .build();

        enable(project, "bigtable.googleapis.com");
        StatusRuntimeException error = assertThrows(StatusRuntimeException.class, () -> admin.listTables(list));
        assertEquals(Status.Code.PERMISSION_DENIED, error.getStatus().getCode());
        assertEquals("bigtableadmin.googleapis.com", errorInfo(error).getMetadataOrThrow("service"));

        enable(project, "bigtableadmin.googleapis.com");
        assertEquals(0, admin.listTables(list).getTablesCount());
    }

    @Test
    void alertPolicyAndNotificationChannelGrpcCallsAreGatedOnMonitoring() {
        String project = "su-enforce-alerting";
        disable(project, "monitoring.googleapis.com");
        AlertPolicyServiceGrpc.AlertPolicyServiceBlockingStub policies = AlertPolicyServiceGrpc.newBlockingStub(channel)
                .withDeadlineAfter(10, TimeUnit.SECONDS);
        NotificationChannelServiceGrpc.NotificationChannelServiceBlockingStub channels =
                NotificationChannelServiceGrpc.newBlockingStub(channel).withDeadlineAfter(10, TimeUnit.SECONDS);
        ListAlertPoliciesRequest listPolicies = ListAlertPoliciesRequest.newBuilder()
                .setName("projects/" + project).build();
        ListNotificationChannelsRequest listChannels = ListNotificationChannelsRequest.newBuilder()
                .setName("projects/" + project).build();

        StatusRuntimeException policyError = assertThrows(StatusRuntimeException.class,
                () -> policies.listAlertPolicies(listPolicies));
        assertEquals(Status.Code.PERMISSION_DENIED, policyError.getStatus().getCode());
        assertEquals("monitoring.googleapis.com", errorInfo(policyError).getMetadataOrThrow("service"));
        StatusRuntimeException channelError = assertThrows(StatusRuntimeException.class,
                () -> channels.listNotificationChannels(listChannels));
        assertEquals(Status.Code.PERMISSION_DENIED, channelError.getStatus().getCode());
        assertEquals("monitoring.googleapis.com", errorInfo(channelError).getMetadataOrThrow("service"));

        enable(project, "monitoring.googleapis.com");
        assertEquals(0, policies.listAlertPolicies(listPolicies).getAlertPoliciesCount());
        assertEquals(0, channels.listNotificationChannels(listChannels).getNotificationChannelsCount());
    }

    @Test
    void uptimeCheckGrpcCallsAreGatedOnMonitoring() {
        String project = "su-enforce-uptime";
        disable(project, "monitoring.googleapis.com");
        UptimeCheckServiceGrpc.UptimeCheckServiceBlockingStub uptime = UptimeCheckServiceGrpc.newBlockingStub(channel)
                .withDeadlineAfter(10, TimeUnit.SECONDS);
        ListUptimeCheckConfigsRequest list = ListUptimeCheckConfigsRequest.newBuilder()
                .setParent("projects/" + project).build();

        StatusRuntimeException error = assertThrows(StatusRuntimeException.class, () -> uptime.listUptimeCheckConfigs(list));
        assertEquals(Status.Code.PERMISSION_DENIED, error.getStatus().getCode());
        assertEquals("monitoring.googleapis.com", errorInfo(error).getMetadataOrThrow("service"));

        enable(project, "monitoring.googleapis.com");
        assertEquals(0, uptime.listUptimeCheckConfigs(list).getUptimeCheckConfigsCount());
    }

    @Test
    void grpcRoutingHeaderSelectsTheConsumerProject() {
        enable("su-enforce-header-on", "pubsub.googleapis.com");
        Metadata headers = new Metadata();
        headers.put(Metadata.Key.of("x-goog-request-params", Metadata.ASCII_STRING_MARSHALLER),
                "name=projects%2Fsu-enforce-header-off%2Ftopics%2Fh1");
        PublisherGrpc.PublisherBlockingStub publisher = PublisherGrpc.newBlockingStub(channel)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
                .withDeadlineAfter(10, TimeUnit.SECONDS);

        StatusRuntimeException error = assertThrows(StatusRuntimeException.class, () -> publisher.createTopic(
                Topic.newBuilder().setName("projects/su-enforce-header-off/topics/topic-h1").build()));
        assertEquals(Status.Code.PERMISSION_DENIED, error.getStatus().getCode());
        assertEquals("projects/su-enforce-header-off", errorInfo(error).getMetadataOrThrow("consumer"));
    }

    @Test
    void routingHeaderDoesNotAdmitAnotherProjectNamedInTheMessage() {
        String enabled = "su-enforce-conflict-on";
        String disabled = "su-enforce-conflict-off";
        enable(enabled, "pubsub.googleapis.com");
        Metadata headers = new Metadata();
        headers.put(Metadata.Key.of("x-goog-request-params", Metadata.ASCII_STRING_MARSHALLER),
                "name=projects%2F" + enabled + "%2Ftopics%2Fc1");
        PublisherGrpc.PublisherBlockingStub routed = PublisherGrpc.newBlockingStub(channel)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
                .withDeadlineAfter(10, TimeUnit.SECONDS);
        String topic = "projects/" + disabled + "/topics/topic-c1";

        StatusRuntimeException error = assertThrows(StatusRuntimeException.class,
                () -> routed.createTopic(Topic.newBuilder().setName(topic).build()));
        assertEquals(Status.Code.PERMISSION_DENIED, error.getStatus().getCode());
        assertEquals("projects/" + disabled, errorInfo(error).getMetadataOrThrow("consumer"));

        enable(disabled, "pubsub.googleapis.com");
        StatusRuntimeException missing = assertThrows(StatusRuntimeException.class,
                () -> PublisherGrpc.newBlockingStub(channel).withDeadlineAfter(10, TimeUnit.SECONDS)
                        .getTopic(GetTopicRequest.newBuilder().setTopic(topic).build()));
        assertEquals(Status.Code.NOT_FOUND, missing.getStatus().getCode());
    }

    @Test
    void laterStreamMessageNamingADisabledProjectIsRejected() throws Exception {
        String enabled = "su-enforce-append-on";
        String disabled = "su-enforce-append-off";
        disable(disabled, "bigquerystorage.googleapis.com");
        LinkedBlockingQueue<AppendRowsResponse> responses = new LinkedBlockingQueue<>();
        CompletableFuture<Throwable> failure = new CompletableFuture<>();
        StreamObserver<AppendRowsRequest> requests = BigQueryWriteGrpc.newStub(channel)
                .withDeadlineAfter(10, TimeUnit.SECONDS)
                .appendRows(new StreamObserver<>() {
                    @Override
                    public void onNext(AppendRowsResponse response) {
                        responses.add(response);
                    }

                    @Override
                    public void onError(Throwable t) {
                        failure.complete(t);
                    }

                    @Override
                    public void onCompleted() {
                        failure.complete(null);
                    }
                });

        requests.onNext(AppendRowsRequest.newBuilder()
                .setWriteStream("projects/" + enabled + "/datasets/d/tables/t/streams/_default").build());
        AppendRowsResponse first = responses.poll(10, TimeUnit.SECONDS);
        assertTrue(first != null && first.hasError(), "the first append is served, with an in-stream error");

        requests.onNext(AppendRowsRequest.newBuilder()
                .setWriteStream("projects/" + disabled + "/datasets/d/tables/t/streams/_default").build());
        StatusRuntimeException error = (StatusRuntimeException) failure.get(10, TimeUnit.SECONDS);
        assertEquals(Status.Code.PERMISSION_DENIED, error.getStatus().getCode());
        assertEquals("bigquerystorage.googleapis.com", errorInfo(error).getMetadataOrThrow("service"));
        assertEquals("projects/" + disabled, errorInfo(error).getMetadataOrThrow("consumer"));
        assertTrue(responses.isEmpty());
    }

    @Test
    void projectNamedOnlyInANestedMessageIsChecked() {
        String project = "su-enforce-nested";

        StatusRuntimeException error = assertThrows(StatusRuntimeException.class,
                () -> SecretManagerServiceGrpc.newBlockingStub(channel).withDeadlineAfter(10, TimeUnit.SECONDS)
                        .updateSecret(UpdateSecretRequest.newBuilder()
                                .setSecret(Secret.newBuilder().setName("projects/" + project + "/secrets/s1"))
                                .build()));
        assertEquals(Status.Code.PERMISSION_DENIED, error.getStatus().getCode());
        assertEquals("secretmanager.googleapis.com", errorInfo(error).getMetadataOrThrow("service"));
        assertEquals("projects/" + project, errorInfo(error).getMetadataOrThrow("consumer"));
    }

    @Test
    void everyProjectInARepeatedFieldIsChecked() {
        String enabled = "su-enforce-repeated-on";
        String disabled = "su-enforce-repeated-off";
        disable(disabled, "logging.googleapis.com");
        LoggingServiceV2Grpc.LoggingServiceV2BlockingStub logging = LoggingServiceV2Grpc.newBlockingStub(channel)
                .withDeadlineAfter(10, TimeUnit.SECONDS);

        logging.listLogEntries(ListLogEntriesRequest.newBuilder()
                .addResourceNames("projects/" + enabled).build());
        StatusRuntimeException error = assertThrows(StatusRuntimeException.class,
                () -> logging.listLogEntries(ListLogEntriesRequest.newBuilder()
                        .addResourceNames("projects/" + enabled)
                        .addResourceNames("projects/" + disabled).build()));
        assertEquals(Status.Code.PERMISSION_DENIED, error.getStatus().getCode());
        assertEquals("logging.googleapis.com", errorInfo(error).getMetadataOrThrow("service"));
        assertEquals("projects/" + disabled, errorInfo(error).getMetadataOrThrow("consumer"));
    }

    @Test
    void sinkManagementUsesTheOwningProjectsLoggingServiceUsageStateAcrossTransports() {
        String project = "su-enforce-logging-sinks";
        String parent = "projects/" + project;
        String name = parent + "/sinks/usage-test";
        enable(project, "logging.googleapis.com");
        ConfigServiceV2Grpc.ConfigServiceV2BlockingStub logging = ConfigServiceV2Grpc.newBlockingStub(channel)
                .withDeadlineAfter(10, TimeUnit.SECONDS);
        logging.createSink(CreateSinkRequest.newBuilder().setParent(parent).setUniqueWriterIdentity(true)
                .setSink(LogSink.newBuilder().setName("usage-test").setFilter("original")
                        .setDestination("pubsub.googleapis.com/projects/destination/topics/logs")).build());
        given().when().get("/v2/" + name).then().statusCode(200).body("filter", equalTo("original"));
        disable(project, "logging.googleapis.com");
        try {
            StatusRuntimeException error = assertThrows(StatusRuntimeException.class,
                    () -> logging.getSink(GetSinkRequest.newBuilder().setSinkName(name).build()));
            assertEquals(Status.Code.PERMISSION_DENIED, error.getStatus().getCode());
            assertEquals("projects/" + project, errorInfo(error).getMetadataOrThrow("consumer"));
            given().contentType("application/json").queryParam("updateMask", "filter")
                    .queryParam("uniqueWriterIdentity", true).body(Map.of("name", "usage-test", "filter", "denied"))
                    .when().put("/v2/" + name).then().statusCode(403)
                    .body("error.details[0].metadata.service", equalTo("logging.googleapis.com"));
        } finally {
            enable(project, "logging.googleapis.com");
        }
        assertEquals("original", logging.getSink(GetSinkRequest.newBuilder().setSinkName(name).build()).getFilter());
        logging.deleteSink(DeleteSinkRequest.newBuilder().setSinkName(name).build());
    }

    @Test
    void customMethodOnTheProjectSegmentChecksThatProject() throws Exception {
        String project = "su-enforce-datastore";
        byte[] lookup = LookupRequest.newBuilder().setProjectId(project).build().toByteArray();
        given().urlEncodingEnabled(false).contentType("application/x-protobuf").body(lookup)
                .when().post("/v1/projects/" + project + ":lookup")
                .then().statusCode(200);

        disable(project, "datastore.googleapis.com");
        byte[] denied = given().urlEncodingEnabled(false).contentType("application/x-protobuf").body(lookup)
                .when().post("/v1/projects/" + project + ":lookup")
                .then().statusCode(403)
                .contentType("application/x-protobuf")
                .extract().asByteArray();
        com.google.rpc.Status status = com.google.rpc.Status.parseFrom(denied);
        assertEquals(Code.PERMISSION_DENIED_VALUE, status.getCode());
        ErrorInfo info = status.getDetails(0).unpack(ErrorInfo.class);
        assertEquals("datastore.googleapis.com", info.getMetadataOrThrow("service"));
        assertEquals("projects/" + project, info.getMetadataOrThrow("consumer"));

        enable(project, "datastore.googleapis.com");
        given().urlEncodingEnabled(false).contentType("application/x-protobuf").body(lookup)
                .when().post("/v1/projects/" + project + ":lookup")
                .then().statusCode(200);
    }

    @Test
    void customMethodLaterInTheProxiedPathDoesNotChangeTheCheckedProject() {
        String owner = "su-enforce-run-owner";
        String other = "su-enforce-run-other";
        enable(other, "run.googleapis.com");

        given().urlEncodingEnabled(false)
                .when().get("/run/v2/projects/" + owner + "/locations/us-central1/services/app/projects/"
                        + other + ":lookup")
                .then().statusCode(403)
                .body("error.details[0].metadata.service", equalTo("run.googleapis.com"))
                .body("error.details[0].metadata.consumer", equalTo("projects/" + owner));
    }

    @Test
    void everyLogEntryDestinationIsChecked() {
        String enabled = "su-enforce-entries-on";
        String disabled = "su-enforce-entries-off";
        disable(disabled, "logging.googleapis.com");
        LoggingServiceV2Grpc.LoggingServiceV2BlockingStub logging = LoggingServiceV2Grpc.newBlockingStub(channel)
                .withDeadlineAfter(10, TimeUnit.SECONDS);
        LogEntry own = LogEntry.newBuilder().setLogName("projects/" + disabled + "/logs/app")
                .setTextPayload("x").build();

        StatusRuntimeException withDefault = assertThrows(StatusRuntimeException.class,
                () -> logging.writeLogEntries(WriteLogEntriesRequest.newBuilder()
                        .setLogName("projects/" + enabled + "/logs/app").addEntries(own).build()));
        assertEquals(Status.Code.PERMISSION_DENIED, withDefault.getStatus().getCode());
        assertEquals("projects/" + disabled, errorInfo(withDefault).getMetadataOrThrow("consumer"));

        StatusRuntimeException withoutDefault = assertThrows(StatusRuntimeException.class,
                () -> logging.writeLogEntries(WriteLogEntriesRequest.newBuilder().addEntries(own).build()));
        assertEquals(Status.Code.PERMISSION_DENIED, withoutDefault.getStatus().getCode());

        enable(disabled, "logging.googleapis.com");
        assertEquals(0, logging.listLogEntries(ListLogEntriesRequest.newBuilder()
                .addResourceNames("projects/" + disabled).build()).getEntriesCount());
        logging.writeLogEntries(WriteLogEntriesRequest.newBuilder()
                .setLogName("projects/" + enabled + "/logs/app").addEntries(own).build());
    }

    @Test
    void restLoggingChecksTheProjectsNamedInTheBody() {
        String enabled = "su-enforce-rest-entries-on";
        String disabled = "su-enforce-rest-entries-off";
        disable(disabled, "logging.googleapis.com");
        String write = "{\"logName\":\"projects/" + enabled + "/logs/app\",\"entries\":["
                + "{\"textPayload\":\"a\"},"
                + "{\"logName\":\"projects/" + disabled + "/logs/app\",\"textPayload\":\"b\"}]}";

        given().urlEncodingEnabled(false).contentType("application/json").body(write)
                .when().post("/v2/entries:write")
                .then().statusCode(403)
                .body("error.details[0].metadata.service", equalTo("logging.googleapis.com"))
                .body("error.details[0].metadata.consumer", equalTo("projects/" + disabled));
        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"resourceNames\":[\"projects/" + enabled + "\",\"projects/" + disabled + "\"]}")
                .when().post("/v2/entries:list")
                .then().statusCode(403)
                .body("error.details[0].metadata.consumer", equalTo("projects/" + disabled));

        enable(disabled, "logging.googleapis.com");
        given().urlEncodingEnabled(false).contentType("application/json").body(write)
                .when().post("/v2/entries:write")
                .then().statusCode(200);
        given().urlEncodingEnabled(false).contentType("application/json")
                .body("{\"resourceNames\":[\"projects/" + disabled + "\"]}")
                .when().post("/v2/entries:list")
                .then().statusCode(200)
                .body("entries.size()", equalTo(1));
    }

    @Test
    void pubSubSchemaMethodsCheckTheProjectOfTheSchemaNamedInTheBody() {
        String enabled = "su-enforce-schema-on";
        String disabled = "su-enforce-schema-off";
        String name = "projects/" + disabled + "/schemas/states";
        String definition = "{\"type\":\"record\",\"name\":\"State\",\"fields\":[]}";
        Map<String, Object> schema = Map.of("name", name, "type", "AVRO", "definition", definition);
        String commit = "/v1/projects/" + enabled + "/schemas/states:commit";
        String validateMessage = "/v1/projects/" + enabled + "/schemas:validateMessage";
        Map<String, Object> message = Map.of("name", name, "encoding", "JSON", "message", "e30=");
        enable(enabled, "pubsub.googleapis.com");
        enable(disabled, "pubsub.googleapis.com");
        postJson("/v1/projects/" + disabled + "/schemas?schemaId=states", schema).then().statusCode(200);
        disable(disabled, "pubsub.googleapis.com");

        for (Response refused : List.of(postJson(commit, Map.of("schema", schema)),
                postJson(validateMessage, message))) {
            refused.then().statusCode(403)
                    .body("error.details[0].metadata.service", equalTo("pubsub.googleapis.com"))
                    .body("error.details[0].metadata.consumer", equalTo("projects/" + disabled));
        }
        StatusRuntimeException refusedOverGrpc = assertThrows(StatusRuntimeException.class,
                () -> SchemaServiceGrpc.newBlockingStub(channel).withDeadlineAfter(10, TimeUnit.SECONDS)
                        .commitSchema(CommitSchemaRequest.newBuilder()
                                .setName("projects/" + enabled + "/schemas/states")
                                .setSchema(Schema.newBuilder().setName(name).setType(Schema.Type.AVRO)
                                        .setDefinition(definition))
                                .build()));
        assertEquals("projects/" + disabled, errorInfo(refusedOverGrpc).getMetadataOrThrow("consumer"));
        // The name in the body of these two methods is not their target.
        postJson("/v1/projects/" + enabled + "/schemas?schemaId=states", schema).then().statusCode(200);
        postJson("/v1/projects/" + enabled + "/schemas:validate", Map.of("schema", schema)).then().statusCode(200);

        enable(disabled, "pubsub.googleapis.com");
        disable(enabled, "pubsub.googleapis.com");
        for (Response refused : List.of(postJson(commit, Map.of("schema", schema)),
                postJson(validateMessage, message))) {
            refused.then().statusCode(403)
                    .body("error.details[0].metadata.consumer", equalTo("projects/" + enabled));
        }

        enable(enabled, "pubsub.googleapis.com");
        postJson(commit, Map.of("schema", schema)).then().statusCode(200);
        postJson(validateMessage, message).then().statusCode(200);
    }

    @Test
    void pubSubSubscriptionAndSnapshotMethodsCheckTheProjectsNamedInTheBody() {
        String enabled = "su-enforce-pubsub-on";
        String disabled = "su-enforce-pubsub-off";
        String ownTopic = "projects/" + enabled + "/topics/events";
        String otherTopic = "projects/" + disabled + "/topics/events";
        String own = "projects/" + enabled + "/subscriptions/own";
        String other = "projects/" + disabled + "/subscriptions/other";
        String ownSnapshot = "projects/" + enabled + "/snapshots/own";
        String otherSnapshot = "projects/" + disabled + "/snapshots/other";
        enable(enabled, "pubsub.googleapis.com");
        enable(disabled, "pubsub.googleapis.com");
        putJson("/v1/" + ownTopic, Map.of()).then().statusCode(200);
        putJson("/v1/" + otherTopic, Map.of()).then().statusCode(200);
        putJson("/v1/" + other, Map.of("topic", otherTopic)).then().statusCode(200);
        putJson("/v1/" + otherSnapshot, Map.of("subscription", other)).then().statusCode(200);
        disable(disabled, "pubsub.googleapis.com");

        SubscriberGrpc.SubscriberBlockingStub subscriber = SubscriberGrpc.newBlockingStub(channel);
        DeadLetterPolicy deadLetterPolicy = DeadLetterPolicy.newBuilder().setDeadLetterTopic(otherTopic).build();
        for (Executable call : List.<Executable>of(
                () -> subscriber.createSubscription(Subscription.newBuilder().setName(own).setTopic(otherTopic).build()),
                () -> subscriber.createSubscription(Subscription.newBuilder().setName(own).setTopic(ownTopic)
                        .setDeadLetterPolicy(deadLetterPolicy).build()),
                () -> subscriber.updateSubscription(UpdateSubscriptionRequest.newBuilder()
                        .setSubscription(Subscription.newBuilder().setName(own).setDeadLetterPolicy(deadLetterPolicy))
                        .setUpdateMask(FieldMask.newBuilder().addPaths("dead_letter_policy")).build()),
                () -> subscriber.updateSubscription(UpdateSubscriptionRequest.newBuilder()
                        .setSubscription(Subscription.newBuilder().setName(own).setTopic(otherTopic))
                        .setUpdateMask(FieldMask.newBuilder().addPaths("labels")).build()),
                () -> subscriber.updateSnapshot(UpdateSnapshotRequest.newBuilder()
                        .setSnapshot(Snapshot.newBuilder().setName(ownSnapshot).setTopic(otherTopic))
                        .setUpdateMask(FieldMask.newBuilder().addPaths("labels")).build()),
                () -> subscriber.seek(SeekRequest.newBuilder().setSubscription(own).setSnapshot(otherSnapshot).build()),
                () -> subscriber.createSnapshot(CreateSnapshotRequest.newBuilder().setName(ownSnapshot)
                        .setSubscription(other).build()))) {
            StatusRuntimeException refused = assertThrows(StatusRuntimeException.class, call);
            assertEquals("projects/" + disabled, errorInfo(refused).getMetadataOrThrow("consumer"));
        }

        Map<String, Object> toOther = Map.of("deadLetterTopic", otherTopic);
        List<Supplier<Response>> requests = List.of(
                () -> putJson("/v1/" + own, Map.of("topic", otherTopic)),
                () -> putJson("/v1/" + own + "-2", Map.of("topic", ownTopic, "deadLetterPolicy", toOther)),
                () -> patchJson("/v1/" + own + "?updateMask=deadLetterPolicy",
                        Map.of("subscription", Map.of("deadLetterPolicy", toOther))),
                () -> patchJson("/v1/" + own + "?updateMask=dead_letter_policy", Map.of("subscription",
                        Map.of("dead_letter_policy", Map.of("dead_letter_topic", otherTopic)))),
                () -> postJson("/v1/" + own + ":seek", Map.of("snapshot", otherSnapshot)),
                () -> patchJson("/v1/" + own + "?updateMask=labels",
                        Map.of("subscription", Map.of("topic", otherTopic, "labels", Map.of("env", "a")))),
                () -> putJson("/v1/" + ownSnapshot, Map.of("subscription", other)),
                () -> patchJson("/v1/" + ownSnapshot + "?updateMask=labels",
                        Map.of("snapshot", Map.of("topic", otherTopic, "labels", Map.of("env", "a")))));
        for (Supplier<Response> request : requests) {
            request.get().then().statusCode(403)
                    .body("error.details[0].metadata.service", equalTo("pubsub.googleapis.com"))
                    .body("error.details[0].metadata.consumer", equalTo("projects/" + disabled));
        }

        enable(disabled, "pubsub.googleapis.com");
        for (Supplier<Response> request : requests) {
            request.get().then().statusCode(200);
        }
    }

    @Test
    void pubSubTopicMethodsCheckTheProjectOfTheSchemaNamedInTheBody() {
        String enabled = "su-enforce-topic-schema-on";
        String disabled = "su-enforce-topic-schema-off";
        String own = "projects/" + enabled + "/topics/own";
        String schema = "projects/" + disabled + "/schemas/numbers";
        enable(enabled, "pubsub.googleapis.com");
        enable(disabled, "pubsub.googleapis.com");
        postJson("/v1/projects/" + disabled + "/schemas?schemaId=numbers",
                Map.of("type", "AVRO", "definition", "\"int\"")).then().statusCode(200);
        disable(disabled, "pubsub.googleapis.com");

        PublisherGrpc.PublisherBlockingStub publisher = PublisherGrpc.newBlockingStub(channel);
        Topic topic = Topic.newBuilder().setName(own).setSchemaSettings(SchemaSettings.newBuilder()
                .setSchema(schema).setEncoding(Encoding.JSON)).build();
        for (Executable call : List.<Executable>of(
                () -> publisher.createTopic(topic),
                () -> publisher.updateTopic(UpdateTopicRequest.newBuilder().setTopic(topic)
                        .setUpdateMask(FieldMask.newBuilder().addPaths("schema_settings")).build()))) {
            StatusRuntimeException refused = assertThrows(StatusRuntimeException.class, call);
            assertEquals("projects/" + disabled, errorInfo(refused).getMetadataOrThrow("consumer"));
        }

        Map<String, Object> settings = Map.of("schema", schema, "encoding", "JSON");
        List<Supplier<Response>> requests = List.of(
                () -> putJson("/v1/" + own, Map.of("schemaSettings", settings)),
                () -> putJson("/v1/" + own + "-2", Map.of("schema_settings", settings)),
                () -> patchJson("/v1/" + own + "?updateMask=schemaSettings",
                        Map.of("topic", Map.of("schemaSettings", settings))),
                () -> patchJson("/v1/" + own + "?updateMask=schema_settings",
                        Map.of("topic", Map.of("schema_settings", settings))));
        for (Supplier<Response> request : requests) {
            request.get().then().statusCode(403)
                    .body("error.details[0].metadata.service", equalTo("pubsub.googleapis.com"))
                    .body("error.details[0].metadata.consumer", equalTo("projects/" + disabled));
        }

        enable(disabled, "pubsub.googleapis.com");
        for (Supplier<Response> request : requests) {
            request.get().then().statusCode(200);
        }
    }

    @Test
    void pubSubMethodsThatReadNoNameFromTheBodyCheckOnlyTheProjectOfThePath() {
        String enabled = "su-enforce-pubsub-ignored-on";
        String disabled = "su-enforce-pubsub-ignored-off";
        String topic = "/v1/projects/" + enabled + "/topics/events";
        String subscription = "/v1/projects/" + enabled + "/subscriptions/events";
        String snapshot = "/v1/projects/" + enabled + "/snapshots/events";
        enable(enabled, "pubsub.googleapis.com");
        enable(disabled, "pubsub.googleapis.com");
        disable(disabled, "pubsub.googleapis.com");
        putJson(topic, Map.of()).then().statusCode(200);
        putJson(subscription, Map.of("topic", topic.substring(4))).then().statusCode(200);
        putJson(snapshot, Map.of("subscription", subscription.substring(4))).then().statusCode(200);

        // These methods do not have the field, so the disabled project in it is not checked.
        refusedField("schemaSettings", postJson(topic + ":publish", Map.of("messages", List.of(Map.of("data", "eA==")),
                "schemaSettings", Map.of("schema", "projects/" + disabled + "/schemas/numbers"))));
        refusedField("topic", postJson(subscription + ":pull",
                Map.of("maxMessages", 1, "topic", "projects/" + disabled + "/topics/events")));
        refusedField("subscription", postJson(snapshot + ":setIamPolicy", Map.of("policy", Map.of(),
                "subscription", "projects/" + disabled + "/subscriptions/events")));
    }

    private static void refusedField(String name, Response response) {
        response.then().statusCode(400).body("error.message",
                equalTo("Invalid JSON payload received. Unknown name \"" + name + "\": Cannot find field."));
    }

    private static Response patchJson(String path, Map<String, Object> body) {
        return given().urlEncodingEnabled(false).contentType("application/json").body(body).when().patch(path);
    }

    private static Response putJson(String path, Map<String, Object> body) {
        return given().urlEncodingEnabled(false).contentType("application/json").body(body).when().put(path);
    }

    @Test
    void firebaseClientEndpointsCheckTheDefaultProject() {
        String other = "su-enforce-firebase-other";
        String signUp = "/identitytoolkit.googleapis.com/v1/accounts:signUp";
        enable(other, "identitytoolkit.googleapis.com");

        given().urlEncodingEnabled(false).contentType("application/json").body("{}")
                .queryParam("key", "k").queryParam("project", other)
                .when().post(signUp)
                .then().statusCode(403)
                .body("error.details[0].metadata.service", equalTo("identitytoolkit.googleapis.com"))
                .body("error.details[0].metadata.consumer", equalTo("projects/" + DEFAULT_PROJECT));

        enable(DEFAULT_PROJECT, "identitytoolkit.googleapis.com");
        try {
            given().urlEncodingEnabled(false).contentType("application/json").body("{}")
                    .queryParam("key", "k").queryParam("project", other)
                    .when().post(signUp)
                    .then().statusCode(200);
        } finally {
            disable(DEFAULT_PROJECT, "identitytoolkit.googleapis.com");
        }
    }

    @Test
    void bucketRequestsCheckTheProjectThatOwnsTheBucket() {
        String project = "su-enforce-bucket-owner";
        String bucket = "su-enforce-owned-bucket";
        given().urlEncodingEnabled(false).contentType("application/json").body("{\"name\":\"" + bucket + "\"}")
                .when().post("/storage/v1/b?project=" + project)
                .then().statusCode(200);
        given().when().get("/storage/v1/b/" + bucket)
                .then().statusCode(200);

        disable(project, "storage.googleapis.com");
        given().when().get("/storage/v1/b/" + bucket)
                .then().statusCode(403)
                .body("error.details[0].metadata.consumer", equalTo("projects/" + project));
        given().when().get("/" + bucket + "/missing.txt")
                .then().statusCode(403)
                .contentType(startsWith("application/xml"))
                .body("Error.Code", equalTo("AccessDenied"));
        StatusRuntimeException error = assertThrows(StatusRuntimeException.class,
                () -> StorageGrpc.newBlockingStub(channel).withDeadlineAfter(10, TimeUnit.SECONDS)
                        .getBucket(GetBucketRequest.newBuilder().setName("projects/_/buckets/" + bucket).build()));
        assertEquals(Status.Code.PERMISSION_DENIED, error.getStatus().getCode());
        assertEquals("projects/" + project, errorInfo(error).getMetadataOrThrow("consumer"));

        enable(project, "storage.googleapis.com");
        given().when().get("/storage/v1/b/" + bucket)
                .then().statusCode(200);
    }

    @Test
    void softDeletedBucketRequestsCheckTheProjectThatOwnedTheBucket() {
        String project = "su-enforce-soft-deleted-owner";
        String bucket = "su-enforce-soft-deleted";
        createBucket(project, bucket);
        String generation = given().when().get("/storage/v1/b/" + bucket)
                .then().statusCode(200).extract().path("generation");
        given().when().delete("/storage/v1/b/" + bucket).then().statusCode(204);
        // Another project's live bucket now has the name; it does not own the soft-deleted one.
        createBucket("su-enforce-soft-deleted-reuser", bucket);

        disable(project, "storage.googleapis.com");
        given().when().get("/storage/v1/b/" + bucket + "?softDeleted=true&generation=" + generation)
                .then().statusCode(403)
                .body("error.details[0].metadata.consumer", equalTo("projects/" + project));
        given().when().post("/storage/v1/b/" + bucket + "/restore?generation=" + generation)
                .then().statusCode(403)
                .body("error.details[0].metadata.consumer", equalTo("projects/" + project));
        given().when().get("/storage/v1/b/" + bucket).then().statusCode(200);
        enable(project, "storage.googleapis.com");
    }

    @Test
    void softDeletedParameterDoesNotMoveOtherBucketRequestsToAnotherProject() {
        String project = "su-enforce-soft-param-owner";
        // Named like a route, so a path that only ends in the bucket name is not taken for buckets.get.
        String bucket = "acl";
        createBucket(project, bucket);
        disable(project, "storage.googleapis.com");
        String route = "/storage/v1/b/" + bucket;
        String query = "?softDeleted=true&generation=1&project=su-enforce-soft-param-caller";
        String consumer = "error.details[0].metadata.consumer";

        given().contentType("application/json").body("{\"labels\":{\"a\":\"b\"}}")
                .when().patch(route + query)
                .then().statusCode(403).body(consumer, equalTo("projects/" + project));
        given().when().delete(route + query)
                .then().statusCode(403).body(consumer, equalTo("projects/" + project));
        for (String read : List.of("/acl", "/iam", "/defaultObjectAcl", "/storageLayout")) {
            given().when().get(route + read + query)
                    .then().statusCode(403).body(consumer, equalTo("projects/" + project));
        }
        given().when().post(route + "/lockRetentionPolicy" + query + "&ifMetagenerationMatch=1")
                .then().statusCode(403).body(consumer, equalTo("projects/" + project));

        enable(project, "storage.googleapis.com");
        given().when().get(route).then().statusCode(200);
    }

    @Test
    void copyAndRewriteCheckTheDestinationBucketOwner() {
        String source = "su-enforce-copy-src";
        String destination = "su-enforce-copy-dst";
        createBucket(source, "su-enforce-copy-src-bucket");
        createBucket(destination, "su-enforce-copy-dst-bucket");
        given().urlEncodingEnabled(false).contentType("text/plain").body("x")
                .when().post("/upload/storage/v1/b/su-enforce-copy-src-bucket/o?uploadType=media&name=a.txt")
                .then().statusCode(200);
        String route = "/storage/v1/b/su-enforce-copy-src-bucket/o/a.txt/%s/b/su-enforce-copy-dst-bucket/o/b.txt";

        disable(destination, "storage.googleapis.com");
        for (String method : List.of("copyTo", "rewriteTo")) {
            given().urlEncodingEnabled(false).contentType("application/json").body("{}")
                    .when().post(String.format(route, method))
                    .then().statusCode(403)
                    .body("error.details[0].metadata.consumer", equalTo("projects/" + destination));
        }

        enable(destination, "storage.googleapis.com");
        given().when().get("/storage/v1/b/su-enforce-copy-dst-bucket/o/b.txt")
                .then().statusCode(404);
        given().urlEncodingEnabled(false).contentType("application/json").body("{}")
                .when().post(String.format(route, "copyTo"))
                .then().statusCode(200);
    }

    @Test
    void bucketNamedUnderAnotherProjectChecksTheBucketOwner() {
        String owner = "su-enforce-named-owner";
        String bucket = "su-enforce-named-bucket";
        createBucket(owner, bucket);
        StorageGrpc.StorageBlockingStub storage = StorageGrpc.newBlockingStub(channel);
        GetBucketRequest request = GetBucketRequest.newBuilder()
                .setName("projects/su-enforce-named-other/buckets/" + bucket).build();
        assertTrue(storage.withDeadlineAfter(10, TimeUnit.SECONDS).getBucket(request).getName()
                .endsWith("/buckets/" + bucket));

        disable(owner, "storage.googleapis.com");
        StatusRuntimeException error = assertThrows(StatusRuntimeException.class,
                () -> storage.withDeadlineAfter(10, TimeUnit.SECONDS).getBucket(request));
        assertEquals(Status.Code.PERMISSION_DENIED, error.getStatus().getCode());
        assertEquals("projects/" + owner, errorInfo(error).getMetadataOrThrow("consumer"));
    }

    @Test
    void resumedWritesCheckTheOwnerOfTheUploadsBucket() throws Exception {
        String project = "su-enforce-resume";
        String bucket = "su-enforce-resume-bucket";
        createBucket(project, bucket);
        StorageGrpc.StorageBlockingStub storage = StorageGrpc.newBlockingStub(channel);
        String uploadId = storage.withDeadlineAfter(10, TimeUnit.SECONDS)
                .startResumableWrite(StartResumableWriteRequest.newBuilder()
                        .setWriteObjectSpec(WriteObjectSpec.newBuilder()
                                .setResource(com.google.storage.v2.Object.newBuilder()
                                        .setBucket("projects/_/buckets/" + bucket).setName("resumed.txt")))
                        .build())
                .getUploadId();
        QueryWriteStatusRequest status = QueryWriteStatusRequest.newBuilder().setUploadId(uploadId).build();
        assertEquals(0, storage.withDeadlineAfter(10, TimeUnit.SECONDS).queryWriteStatus(status).getPersistedSize());

        disable(project, "storage.googleapis.com");
        StatusRuntimeException queried = assertThrows(StatusRuntimeException.class,
                () -> storage.withDeadlineAfter(10, TimeUnit.SECONDS).queryWriteStatus(status));
        assertEquals(Status.Code.PERMISSION_DENIED, queried.getStatus().getCode());
        assertEquals("projects/" + project, errorInfo(queried).getMetadataOrThrow("consumer"));

        CompletableFuture<Throwable> failure = new CompletableFuture<>();
        StreamObserver<WriteObjectRequest> requests = StorageGrpc.newStub(channel)
                .withDeadlineAfter(10, TimeUnit.SECONDS)
                .writeObject(new StreamObserver<>() {
                    @Override
                    public void onNext(WriteObjectResponse response) {
                    }

                    @Override
                    public void onError(Throwable t) {
                        failure.complete(t);
                    }

                    @Override
                    public void onCompleted() {
                        failure.complete(null);
                    }
                });
        requests.onNext(WriteObjectRequest.newBuilder().setUploadId(uploadId).setFinishWrite(true).build());
        StatusRuntimeException written = (StatusRuntimeException) failure.get(10, TimeUnit.SECONDS);
        assertEquals(Status.Code.PERMISSION_DENIED, written.getStatus().getCode());
        assertEquals("projects/" + project, errorInfo(written).getMetadataOrThrow("consumer"));

        CancelResumableWriteRequest cancel = CancelResumableWriteRequest.newBuilder().setUploadId(uploadId).build();
        StatusRuntimeException cancelled = assertThrows(StatusRuntimeException.class,
                () -> storage.withDeadlineAfter(10, TimeUnit.SECONDS).cancelResumableWrite(cancel));
        assertEquals(Status.Code.PERMISSION_DENIED, cancelled.getStatus().getCode());
        assertEquals("projects/" + project, errorInfo(cancelled).getMetadataOrThrow("consumer"));

        enable(project, "storage.googleapis.com");
        assertEquals(0, storage.withDeadlineAfter(10, TimeUnit.SECONDS).queryWriteStatus(status).getPersistedSize());
        storage.withDeadlineAfter(10, TimeUnit.SECONDS).cancelResumableWrite(cancel);
        StatusRuntimeException gone = assertThrows(StatusRuntimeException.class,
                () -> storage.withDeadlineAfter(10, TimeUnit.SECONDS).queryWriteStatus(status));
        assertEquals(Status.Code.NOT_FOUND, gone.getStatus().getCode());
    }

    @Test
    void resumableChunkIsGatedOnThePathBucketsProject() {
        String project = "su-enforce-chunk";
        String otherProject = "su-enforce-chunk-other";
        createBucket(project, "su-enforce-chunk-bucket");
        createBucket(otherProject, "su-enforce-chunk-other-bucket");
        String session = given().urlEncodingEnabled(false).contentType("application/json").body("{}")
                .when().post("/upload/storage/v1/b/su-enforce-chunk-bucket/o?uploadType=resumable&name=c.txt")
                .then().statusCode(200)
                .extract().header("Location");
        String uploadId = session.substring(session.indexOf("upload_id=") + "upload_id=".length());

        disable(project, "storage.googleapis.com");
        given().urlEncodingEnabled(false).contentType("text/plain").body("x")
                .when().put("/upload/storage/v1/b/su-enforce-chunk-other-bucket/o?upload_id=" + uploadId)
                .then().statusCode(404);
        given().urlEncodingEnabled(false).header("Content-Length", "0")
                .when().delete("/upload/storage/v1/b/su-enforce-chunk-other-bucket/o?upload_id=" + uploadId)
                .then().statusCode(404);
        given().urlEncodingEnabled(false).contentType("text/plain").body("x")
                .when().put("/upload/storage/v1/b/su-enforce-chunk-bucket/o?upload_id=" + uploadId)
                .then().statusCode(403)
                .body("error.details[0].metadata.consumer", equalTo("projects/" + project));

        enable(project, "storage.googleapis.com");
        disable(otherProject, "storage.googleapis.com");
        given().urlEncodingEnabled(false).contentType("text/plain").body("x")
                .when().put("/upload/storage/v1/b/su-enforce-chunk-other-bucket/o?upload_id=" + uploadId)
                .then().statusCode(403)
                .body("error.details[0].metadata.consumer", equalTo("projects/" + otherProject));
        given().urlEncodingEnabled(false).contentType("text/plain").body("x")
                .when().put("/upload/storage/v1/b/su-enforce-chunk-bucket/o?upload_id=" + uploadId)
                .then().statusCode(200)
                .body("bucket", equalTo("su-enforce-chunk-bucket"))
                .body("size", equalTo("1"));

        disable(project, "storage.googleapis.com");
        given().urlEncodingEnabled(false).contentType("text/plain").body("x")
                .when().put("/upload/storage/v1/b/su-enforce-chunk-bucket/o?upload_id=" + uploadId)
                .then().statusCode(403)
                .body("error.details[0].metadata.consumer", equalTo("projects/" + project));
        enable(otherProject, "storage.googleapis.com");
    }

    @Test
    void firestoreDocumentsOutsideTheDatabaseAreChecked() {
        String enabled = "su-enforce-fs-on";
        String disabled = "su-enforce-fs-off";
        enable(enabled, "firestore.googleapis.com");
        String database = "projects/" + enabled + "/databases/(default)";
        String document = "projects/" + disabled + "/databases/(default)/documents/c/d";
        FirestoreGrpc.FirestoreBlockingStub firestore = FirestoreGrpc.newBlockingStub(channel);

        StatusRuntimeException read = assertThrows(StatusRuntimeException.class,
                () -> firestore.withDeadlineAfter(10, TimeUnit.SECONDS)
                        .batchGetDocuments(BatchGetDocumentsRequest.newBuilder()
                                .setDatabase(database).addDocuments(document).build())
                        .hasNext());
        assertEquals(Status.Code.PERMISSION_DENIED, read.getStatus().getCode());
        assertEquals("projects/" + disabled, errorInfo(read).getMetadataOrThrow("consumer"));

        StatusRuntimeException written = assertThrows(StatusRuntimeException.class,
                () -> firestore.withDeadlineAfter(10, TimeUnit.SECONDS)
                        .commit(CommitRequest.newBuilder().setDatabase(database)
                                .addWrites(Write.newBuilder()
                                        .setUpdate(Document.newBuilder().setName(document)))
                                .build()));
        assertEquals(Status.Code.PERMISSION_DENIED, written.getStatus().getCode());
        assertEquals("projects/" + disabled, errorInfo(written).getMetadataOrThrow("consumer"));

        assertTrue(firestore.withDeadlineAfter(10, TimeUnit.SECONDS)
                .batchGetDocuments(BatchGetDocumentsRequest.newBuilder().setDatabase(database)
                        .addDocuments(database + "/documents/c/d").build())
                .hasNext());
    }

    @Test
    void wildcardServiceAccountChecksTheProjectThatOwnsTheAccount() {
        String project = "su-enforce-iam-wildcard";
        enable(project, "iam.googleapis.com");
        JsonPath account = given().contentType("application/json")
                .body(Map.of("accountId", "gate-sa"))
                .when().post("/v1/projects/" + project + "/serviceAccounts")
                .then().statusCode(200)
                .extract().jsonPath();
        String email = account.getString("email");
        List<String> routes = List.of(
                "/v1/projects/-/serviceAccounts/" + email,
                "/v1/projects/-/serviceAccounts/" + account.getString("uniqueId"),
                "/v1/projects/-/serviceAccounts/" + email + "/keys");
        for (String route : routes) {
            given().when().get(route)
                    .then().statusCode(200);
        }

        disable(project, "iam.googleapis.com");
        for (String route : routes) {
            given().when().get(route)
                    .then().statusCode(403)
                    .body("error.details[0].reason", equalTo("SERVICE_DISABLED"))
                    .body("error.details[0].metadata.consumer", equalTo("projects/" + project));
        }
    }

    @Test
    void batchIsGatedOnTheBucketsOfTheRequestsItCarries() {
        String project = "su-enforce-batch";
        String bucket = "su-enforce-batch-bucket";
        createBucket(project, bucket);
        byte[] batch = ("--batch_test\r\nContent-Type: application/http\r\nContent-ID: <item1>\r\n\r\n"
                + "GET /storage/v1/b/" + bucket + " HTTP/1.1\r\n\r\n--batch_test--\r\n")
                .getBytes(StandardCharsets.UTF_8);

        disable(DEFAULT_PROJECT, "storage.googleapis.com");
        try {
            given().contentType("multipart/mixed; boundary=batch_test").body(batch)
                    .when().post("/batch/storage/v1")
                    .then().statusCode(200)
                    .body(containsString("HTTP/1.1 200 OK"));

            disable(project, "storage.googleapis.com");
            given().contentType("multipart/mixed; boundary=batch_test").body(batch)
                    .when().post("/batch/storage/v1")
                    .then().statusCode(200)
                    .body(containsString("HTTP/1.1 403 Forbidden"))
                    .body(containsString("SERVICE_DISABLED"));
        } finally {
            enable(DEFAULT_PROJECT, "storage.googleapis.com");
        }
    }

    @Test
    void bigQueryStorageIsGatedAsItsOwnApi() {
        String project = "su-enforce-bqstorage";
        disable(project, "bigquerystorage.googleapis.com");

        StatusRuntimeException read = assertThrows(StatusRuntimeException.class,
                () -> BigQueryReadGrpc.newBlockingStub(channel).withDeadlineAfter(10, TimeUnit.SECONDS)
                        .createReadSession(CreateReadSessionRequest.newBuilder()
                                .setParent("projects/" + project).build()));
        assertEquals(Status.Code.PERMISSION_DENIED, read.getStatus().getCode());
        assertEquals("bigquerystorage.googleapis.com", errorInfo(read).getMetadataOrThrow("service"));
        assertTrue(read.getStatus().getDescription().startsWith(
                "BigQuery Storage API has not been used in project " + project));

        StatusRuntimeException write = assertThrows(StatusRuntimeException.class,
                () -> BigQueryWriteGrpc.newBlockingStub(channel).withDeadlineAfter(10, TimeUnit.SECONDS)
                        .createWriteStream(CreateWriteStreamRequest.newBuilder()
                                .setParent("projects/" + project + "/datasets/d/tables/t").build()));
        assertEquals(Status.Code.PERMISSION_DENIED, write.getStatus().getCode());
        assertEquals("bigquerystorage.googleapis.com", errorInfo(write).getMetadataOrThrow("service"));

        given().when().get("/bigquery/v2/projects/" + project + "/datasets")
                .then().statusCode(200);
    }

    @Test
    void readSessionChecksTheProjectOfTheTable() {
        String disabled = "su-enforce-session-off";
        disable(disabled, "bigquerystorage.googleapis.com");

        StatusRuntimeException error = assertThrows(StatusRuntimeException.class,
                () -> BigQueryReadGrpc.newBlockingStub(channel).withDeadlineAfter(10, TimeUnit.SECONDS)
                        .createReadSession(CreateReadSessionRequest.newBuilder()
                                .setParent("projects/su-enforce-session-on")
                                .setReadSession(ReadSession.newBuilder()
                                        .setTable("projects/" + disabled + "/datasets/d/tables/t"))
                                .build()));
        assertEquals(Status.Code.PERMISSION_DENIED, error.getStatus().getCode());
        assertEquals("projects/" + disabled, errorInfo(error).getMetadataOrThrow("consumer"));
    }

    @Test
    void objectNamedLikeABucketChecksOnlyItsOwnBucket() {
        String other = "su-enforce-object-other";
        createBucket("su-enforce-object-own", "su-enforce-object-own-bucket");
        createBucket(other, "su-enforce-object-other-bucket");
        disable(other, "storage.googleapis.com");

        StatusRuntimeException error = assertThrows(StatusRuntimeException.class,
                () -> StorageGrpc.newBlockingStub(channel).withDeadlineAfter(10, TimeUnit.SECONDS)
                        .getObject(GetObjectRequest.newBuilder()
                                .setBucket("projects/_/buckets/su-enforce-object-own-bucket")
                                .setObject("projects/_/buckets/su-enforce-object-other-bucket")
                                .build()));
        assertEquals(Status.Code.NOT_FOUND, error.getStatus().getCode());
    }

    @Test
    void disablingBigQueryLeavesBigQueryStorageServed() {
        String project = "su-enforce-bq-only";
        disable(project, "bigquery.googleapis.com");

        given().when().get("/bigquery/v2/projects/" + project + "/datasets")
                .then().statusCode(403)
                .body("error.details[0].metadata.service", equalTo("bigquery.googleapis.com"));
        StatusRuntimeException read = assertThrows(StatusRuntimeException.class,
                () -> BigQueryReadGrpc.newBlockingStub(channel).withDeadlineAfter(10, TimeUnit.SECONDS)
                        .createReadSession(CreateReadSessionRequest.newBuilder()
                                .setParent("projects/" + project).build()));
        assertNotEquals(Status.Code.PERMISSION_DENIED, read.getStatus().getCode());
    }

    /** An encoded colon names a resource, not a verb (see ServiceUsageEncodedVerbIntegrationTest). */
    @Test
    void encodedVerbIsNotGatedAsAnIamCall() {
        String project = "su-enforce-encoded";
        String service = "/v1/projects/" + project + "/services/pubsub.googleapis.com";

        for (String verb : List.of("%3Aenable", "%3aenable")) {
            given().urlEncodingEnabled(false).contentType("application/json").body("{}")
                    .when().post(service + verb)
                    .then().statusCode(404)
                    .body(containsString("Resource not found"));
        }
        given().when().get(service).then().statusCode(200).body("state", equalTo("DISABLED"));

        enable(project, "pubsub.googleapis.com");
        given().when().get(service).then().statusCode(200).body("state", equalTo("ENABLED"));
    }

    @Test
    void encodedVerbOnAnEnabledApiIsNotFoundWhileTheLiteralVerbWorks() {
        String project = "su-enforce-encoded-other";
        enable(project, "secretmanager.googleapis.com");
        String secret = "/v1/projects/" + project + "/secrets/s1";
        given().urlEncodingEnabled(false).contentType("application/json").body("{\"replication\":{\"automatic\":{}}}")
                .when().post("/v1/projects/" + project + "/secrets?secretId=s1")
                .then().statusCode(200);
        String version = "{\"payload\":{\"data\":\"eA==\"}}";

        given().urlEncodingEnabled(false).contentType("application/json").body(version)
                .when().post(secret + "%3AaddVersion")
                .then().statusCode(404)
                .body(containsString("Resource not found"));
        given().urlEncodingEnabled(false).contentType("application/json").body(version)
                .when().post(secret + ":addVersion")
                .then().statusCode(200);
    }

    @Test
    void encodedCustomMethodOnTheProjectSegmentChecksThatProject() {
        String project = "su-enforce-encoded-datastore";
        byte[] lookup = LookupRequest.newBuilder().setProjectId(project).build().toByteArray();

        disable(project, "datastore.googleapis.com");
        for (String colon : List.of(":", "%3A", "%3a")) {
            given().urlEncodingEnabled(false).contentType("application/x-protobuf").body(lookup)
                    .when().post("/v1/projects/" + project + colon + "lookup")
                    .then().statusCode(403);
        }

        enable(project, "datastore.googleapis.com");
        for (String colon : List.of(":", "%3A", "%3a")) {
            given().urlEncodingEnabled(false).contentType("application/x-protobuf").body(lookup)
                    .when().post("/v1/projects/" + project + colon + "lookup")
                    .then().statusCode(200);
        }
    }

    private static ErrorInfo errorInfo(StatusRuntimeException error) {
        // Qualified to avoid a name clash with io.grpc.Status.
        com.google.rpc.Status status = StatusProto.fromThrowable(error);
        try {
            Any detail = status.getDetails(0);
            return detail.unpack(ErrorInfo.class);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static void createBucket(String project, String bucket) {
        given().urlEncodingEnabled(false).contentType("application/json").body("{\"name\":\"" + bucket + "\"}")
                .when().post("/storage/v1/b?project=" + project)
                .then().statusCode(200);
    }

    private static Response postJson(String path, Map<String, Object> body) {
        return given().urlEncodingEnabled(false).contentType("application/json").body(body).when().post(path);
    }

    private static void enable(String project, String service) {
        given().urlEncodingEnabled(false).contentType("application/json").body("{}")
                .when().post("/v1/projects/" + project + "/services/" + service + ":enable")
                .then().statusCode(200)
                .body("response.service.state", equalTo("ENABLED"));
    }

    private static void disable(String project, String service) {
        given().urlEncodingEnabled(false).contentType("application/json").body("{}")
                .when().post("/v1/projects/" + project + "/services/" + service + ":disable")
                .then().statusCode(200);
    }

    public static class EnforceProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci-gcp.services.serviceusage.enforcement-enabled", "true");
        }
    }
}
