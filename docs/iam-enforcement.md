# Adding an enforcing service

IAM enforcement uses one decision point, `IamAuthorizationService`, behind REST
and gRPC transport adapters. The gRPC interceptor is installed in
`GrpcServerManager.bind`, which is the actual Vert.x service registration path.
The global-interceptor annotation also covers Quarkus-managed registrations.
An annotation alone does not cover the dynamically bound controllers.

Resource Manager projects, Cloud Billing project billing-info reads, Cloud Run v2 services and revisions, Secret Manager
secrets and versions, Pub/Sub, Cloud Scheduler jobs, Cloud Bigtable tables and authorized views, Cloud Logging project and organization
sink management, Firebase Auth accounts, IAM service-account/key management and direct access-token
issuance, IAM project and organization custom-role management, and GCS bucket/object
operations are integrated. Bindings to stored custom roles grant their `includedPermissions`
through every adapter except in GCS bucket policies; see [Custom roles](services/iam.md#custom-roles). IAM policy methods also
use REST and the shared IAM gRPC mixin; the [IAM inventory](services/iam.md#service-account-enforcement)
lists exact methods, permission targets, role slices, and local condition limits. Cloud Run
service-policy methods use REST and the shared IAM gRPC API. For Docker-backed revisions
with secret environment variables, Cloud Run requires an authenticated deployer with
`iam.serviceAccounts.actAs` on the runtime account before checking Secret Manager access.
Startup checks the revision identity again without using the deployer's credentials.
Secret Manager secret
policy methods work over REST and gRPC. GCS invokes the shared evaluator from its
service-level authorization path so JSON filtering does not bypass its
lock-sensitive lifecycle coordination. Cloud Logging GCS export uses the same GCS service path
with the persisted sink writer as a trusted internal principal. It uses no request credential
bypass. Sink management checks the caller's emulator-issued service-account credential over
REST and gRPC; see the [sink IAM inventory](services/logging.md#sink-management-iam).

## Service extension contract

1. Add an `@ApplicationScoped` implementation of `IamAuthorizationAdapter` in the
   owning service package. Constructor injection is supported.
2. Declare the REST controller classes and fully qualified gRPC service names.
   Duplicate transport ownership fails registration. The shared IAM gRPC mixin
   dispatches through the adapter's resource factory.
3. Translate each REST handler and protobuf request to an `IamOperation`. Both
   transports must use the same `checks` table. An unfamiliar operation must throw
   `unsupported(...)`. Explicit permission-free methods may return an empty list.
   gRPC services override `grpcOperation(String, Message)` and read request fields
   through typed protobuf getters. The default rejects unmapped gRPC operations.
   Name every path parameter that a REST controller takes with `@Encoded` in
   `encodedPathParameters`, or the check runs on the decoded name and not on the resource used.
4. Return every required `IamPermissionCheck`, including checks on other resources.
   Create/list operations usually check the parent; verify the exact upstream
   contract. Do not guess permissions from method names. Each check is conjunctive.
5. Implement `resource` with exact accepted names, service/type/name CEL attributes,
   and the existing policy storage key. A project ID can be domain-scoped, such as
   `example.com:p`, so let the project segment of a name contain a colon. Return empty
   for resources owned by other adapters. Use `IamResource.projectChild` for project inheritance; do not expose
   internal policy keys to CEL. Versioned resources can have a parent policy key.
   Set `IamResource.inheritOrganizationPolicy` only when recorded organization
   ancestry is supported by the service. It defaults to false for existing adapters.
6. Contribute a finite predefined role map and exact `basicRoles` slices. Basic-role
   permissions are explicitly contributed by each service, never inferred by the
   shared catalog. Do not use wildcard permission grants. Bindings with roles outside
   the finite catalog that are not active custom roles applying to the policy's project or
   organization are skipped as complete, non-granting bindings before condition
   validation; they must not block grants from known bindings or policy recovery.
7. Reuse `IamService` policy storage and its existing resource-existence resolvers.
   `testPermissions` routes registered resources through the evaluator. Override
   `validatePolicy` for service-specific binding constraints; it runs on policy
   writes and before evaluation in enforce mode and must not perform I/O. Custom-role
   bindings are checked on writes by the shared service, after `validatePolicy`, for
   every resource the adapter registers.
   A service using different policy storage needs a reviewed integration before
   advertising enforcement; registering a resource factory alone is insufficient.
   Override `permissionDenied` when upstream evidence requires a service-specific
   denial response. Override `supportsIamPolicyMethod` to reject policy methods
   that the upstream service does not expose.
8. Add the service to the documentation and coverage matrix. Startup coverage is
   derived from registered adapters. Update the explicit exclusions in the startup
   message when expanding beyond the current scope.

The current REST transport adapter buffers and restores JSON request bodies. It
is not an XML, multipart, raw-media, or HTTP/protobuf authorization parser. Add an
appropriate transport adapter for those formats while retaining the shared decision
point. Likewise, streams that address resources after their initial message need
explicit state handling and tests. Pub/Sub StreamingPull retains the first
subscription name, checks every message and delivery, and rejects a repeated
subscription field in later messages.
GCS intentionally does not register its REST controllers with that filter. Its
authorization service calls the same evaluator after applying GCS-specific
credential handling. XML, media, upload, and service-layer paths use that entry
point instead of relying on the JSON filter.

## Required tests

- Allowed operation, forbidden permission on the same resource, ungranted sibling,
  condition exclusion, project inheritance, and cross-project isolation.
- Independent REST and gRPC negative assertions, plus the same requests with the
  feature disabled. Cover each advertised transport with real clients.
- `testIamPermissions`, policy-mutation escalation, unknown resources/operations,
  malformed/expired credentials, and unsupported CEL constructs.
- An uncatalogued role by itself denies normally, a known grant still succeeds beside
  an uncatalogued role for the same caller, and the policy remains recoverable.
- Multi-resource operations, streaming entry points, and side-effect absence after
  denial, where applicable.
- Inventory controller methods so adding a handler cannot silently bypass the map.
- Temporarily bypass the service's authorization call and run its negative tests.
  Record that they failed with successful requests where denials were expected,
  restore the implementation, and rerun the passing suite.

The root integration suite exercises generated GCP gRPC clients and REST JSON in
both modes. `compatibility-tests/sdk-test-java` also contains `IamEnforcementTest`
using the official Resource Manager v1 REST SDK and generated IAM v1 gRPC client.
It expects disabled mode by default. Against
an enforcing server set `FLOCI_GCP_IAM_TEST_ENFORCEMENT=true` in the test process.
This test-only variable does not enable server enforcement. The Java compatibility CI job
runs the default suite and then this test against a separate enforcing native emulator.

## Storage and concurrency

Policies use the global IAM store under the exact resource key; service stores
use project routing. GCS retains the lifecycle invariant from its owning service:
the IAM policy lock is acquired before the bucket mutation lock, and bucket creation
holds the bucket lock through initial-policy persistence and durable rollback.
Bucket policy mutation acquires the bucket and owning-project policy locks in global
stripe order, revalidates bucket ownership, and holds both locks through authorization
and the policy write. Object mutations acquire every applicable bucket and owning-project
policy lock in the same global order before entering the storage mutation lock. The
shared REST filter and gRPC interceptor do not hold a lock
across authorization and the subsequent service mutation. Other service integrations
must use the service-level ordered-lock entry point when that consistency is required.
Cloud Logging holds its sink lock before acquiring the ordered destination policy locks
and GCS bucket/object locks, serializing delivery with sink configuration changes.
Secret Manager holds the secret lock before the ordered project and secret policy
locks across authorization and the secret or version operation.
Custom-role definitions are serialized among themselves but not with these policy
locks, and evaluation reads them without a lock. Each read sees the latest stored
definition, so a role edit, disable, delete, or undelete applies to reads after it is
stored, and one decision that overlaps the change can observe both versions. A role
activated between those reads has its condition evaluated without prior validation; an
unsupported condition then fails closed in the evaluator rather than with
`INVALID_ARGUMENT`.
Cloud Bigtable takes the table write lock before the table's policy lock when it
creates or deletes a table, and `SetIamPolicy` takes only the policy lock, under which
it checks that the table exists. A policy write therefore lands before a deletion,
which removes it, or after it, where it finds no table. Bigtable authorizes in the
shared interceptor, so a grant revoked while a request runs does not stop that request.
The same holds for Pub/Sub. A `SetIamPolicy` that was allowed on a schema can therefore still write
after that schema was deleted and created again under its name.

## Upstream evidence

The Resource Manager v1, Cloud Run v2, and Secret Manager v1 protocol and role
contracts are defined by these upstream references:

- [Resource Manager v1 project get](https://docs.cloud.google.com/resource-manager/reference/rest/v1/projects/get)
  [project policy constraints](https://docs.cloud.google.com/resource-manager/reference/rest/v1/projects/setIamPolicy),
  and [Resource Manager roles](https://docs.cloud.google.com/iam/docs/roles-permissions/resourcemanager).
- [IAM resource attributes](https://docs.cloud.google.com/iam/docs/conditions-resource-attributes),
  [expression protobuf](https://github.com/googleapis/googleapis/blob/master/google/type/expr.proto), and
  [Google API errors](https://google.aip.dev/193).
- [Cloud Run role permissions](https://docs.cloud.google.com/iam/docs/roles-permissions/run)
  and [Cloud Run service IAM methods](https://docs.cloud.google.com/run/docs/reference/rest/v2/projects.locations.services).
- [Cloud Run v2 service proto](https://github.com/googleapis/googleapis/blob/master/google/cloud/run/v2/service.proto),
  [revision proto](https://github.com/googleapis/googleapis/blob/master/google/cloud/run/v2/revision.proto),
  and [REST discovery document](https://run.googleapis.com/$discovery/rest?version=v2).
- [Secret Manager v1 service proto](https://github.com/googleapis/googleapis/blob/master/google/cloud/secretmanager/v1/service.proto)
  and [Secret Manager access control](https://docs.cloud.google.com/secret-manager/docs/access-control).

The REST client implementation is in the [Resource Manager v1 Java SDK source](https://github.com/googleapis/google-api-java-client-services/blob/main/clients/google-api-services-cloudresourcemanager/v1/2.0.0/com/google/api/services/cloudresourcemanager/CloudResourceManager.java).
The Cloud Run client HTTP JSON mappings are in the
[Java service stub](https://github.com/googleapis/google-cloud-java/blob/main/java-run/google-cloud-run/src/main/java/com/google/cloud/run/v2/stub/HttpJsonServicesStub.java)
and [revision stub](https://github.com/googleapis/google-cloud-java/blob/main/java-run/google-cloud-run/src/main/java/com/google/cloud/run/v2/stub/HttpJsonRevisionsStub.java).
The shared policy transport uses the [IAM v1 policy proto](https://github.com/googleapis/googleapis/blob/master/google/iam/v1/iam_policy.proto).

Denial codes and permission requirements follow these contracts. Exact production
message text, error metadata, revocation timing, and alias resolution are not
compatibility guarantees.

### IAM service-account evidence

- [IAM v1 discovery document](https://iam.googleapis.com/$discovery/rest?version=v1)
  and [IAM admin proto](https://github.com/googleapis/googleapis/blob/master/google/iam/admin/v1/iam.proto).
- [IAM roles and permissions](https://docs.cloud.google.com/iam/docs/roles-permissions/iam),
  including the basic-role membership listed for each checked permission.
- [Credentials v1 discovery document](https://iamcredentials.googleapis.com/$discovery/rest?version=v1)
  and [Credentials proto](https://github.com/googleapis/googleapis/blob/master/google/iam/credentials/v1/iamcredentials.proto).
- [Credentials signBlob](https://docs.cloud.google.com/iam/docs/reference/credentials/rest/v1/projects.serviceAccounts/signBlob)
  and [signJwt](https://docs.cloud.google.com/iam/docs/reference/credentials/rest/v1/projects.serviceAccounts/signJwt)
  permission references; `iam.serviceAccounts.getOpenIdToken` for
  `generateIdToken` comes from the
  [Pub/Sub proto](https://github.com/googleapis/googleapis/blob/master/google/pubsub/v1/pubsub.proto)
  and the [Cloud Run roles](https://docs.cloud.google.com/iam/docs/roles-permissions/run).
- [IAM REST Java SDK source](https://github.com/googleapis/google-api-java-client-services/blob/main/clients/google-api-services-iam/v1/2.0.0/com/google/api/services/iam/v1/Iam.java)
  and [Credentials HTTP JSON stub](https://github.com/googleapis/google-cloud-java/blob/main/java-iamcredentials/google-cloud-iamcredentials/src/main/java/com/google/cloud/iam/credentials/v1/stub/HttpJsonIamCredentialsStub.java).

`IamServiceAccountAuthorizationServiceTest` inventories the implemented handlers
and permission targets. The service-account integration tests exercise denial
state, conditions, policy escalation, alias resolution, role slices, and disabled
controls. `IamServiceAccountIamEnforcementTest` exercises official IAM REST,
Credentials HTTP JSON, and generated shared IAM policy gRPC clients in both modes.
The compatibility workflow runs it against its isolated enforcing native server.
Local evidence does not establish production IAM condition or Organization Policy
compatibility.

### IAM custom-role evidence

- [IAM admin proto](https://github.com/googleapis/googleapis/blob/master/google/iam/admin/v1/iam.proto)
  `Role`, `RoleView`, `Role.RoleLaunchStage`, and the create, get, list, update, delete, and
  undelete request messages and HTTP bindings, and the
  [IAM v1 discovery document](https://iam.googleapis.com/$discovery/rest?version=v1).
- Method permissions on [projects.roles](https://docs.cloud.google.com/iam/docs/reference/rest/v1/projects.roles)
  and [organizations.roles](https://docs.cloud.google.com/iam/docs/reference/rest/v1/organizations.roles),
  and the role slices in [IAM roles and permissions](https://docs.cloud.google.com/iam/docs/roles-permissions/iam).
- [Understanding custom roles](https://docs.cloud.google.com/iam/docs/understanding-custom-roles) and
  [creating custom roles](https://docs.cloud.google.com/iam/docs/creating-custom-roles) for scope,
  limits, disabled and deleted behavior, and role ID reuse.
- [IAM REST Java SDK source](https://github.com/googleapis/google-api-java-client-services/blob/main/clients/google-api-services-iam/v1/2.0.0/com/google/api/services/iam/v1/Iam.java)
  `Projects.Roles` and `Organizations.Roles` request builders.

`IamRoleAuthorizationServiceTest` inventories the role handlers and permission targets.
`IamCustomRoleEnforceIntegrationTest` and `IamCustomRoleDisabledIntegrationTest` share one
contract covering management denials without mutation, conditions, Pub/Sub REST and gRPC
grants, filtered `testIamPermissions`, cross-project and cross-organization bindings, and
revocation. `IamCustomRoleIamEnforcementTest` repeats the management, Pub/Sub grant, filtering,
boundary, and revocation paths with the official IAM, Resource Manager, and Pub/Sub
REST clients and the generated Pub/Sub gRPC client. It also covers resource-name
conditions on project and organization role management and on custom-role grants over
Pub/Sub REST and gRPC, including unchanged resources after denied mutations and the
same requests with enforcement disabled.

The following were checked against live GCP (IAM v1 REST, one organization and one
project under a folder): basic-role
`iam.roles.*` membership from `gcloud iam roles describe`; error codes and messages for
duplicate IDs, reused deleted IDs, stale etags, deleted-role updates and deletes,
undeleting an active role, invalid role IDs, titles, descriptions, stages, views, update
masks, role names, page sizes, permission counts, and wrongly typed fields; malformed and
non-string etags; byte-based length limits; error precedence for stale etags on deleted
roles; unmasked patch replacement; per-method permissions and targets for a caller holding
`roles/iam.roleViewer`; exact custom-role grants and `testIamPermissions` filtering on a
Pub/Sub topic; revocation timing; organization-role management permissions and targets
with and without `roles/iam.organizationRoleViewer`; and policy-write rejection of
another project's role and of new grants to deleted roles. GCP also allowed an
organization role in a project under a folder, which Floci does not model.

The IAM v1 Java REST client sends an empty form content type for bodyless policy
reads and deletes. The matching IAM REST handlers accept that empty-body path as
well as JSON; payload-bearing operations retain their JSON contract. This behavior
is exercised by the unmodified official SDK request builders above; the shared
[Google Java request builder](https://github.com/googleapis/google-api-java-client/blob/main/google-api-client/src/main/java/com/google/api/client/googleapis/services/AbstractGoogleClientRequest.java)
uses empty content for bodyless custom POST methods.

### Cloud Scheduler evidence

- [Scheduler v1 proto](https://github.com/googleapis/googleapis/blob/master/google/cloud/scheduler/v1/cloudscheduler.proto)
  and [HTTP JSON SDK stub](https://github.com/googleapis/google-cloud-java/blob/main/java-scheduler/google-cloud-scheduler/src/main/java/com/google/cloud/scheduler/v1/stub/HttpJsonCloudSchedulerStub.java).
- REST [create](https://docs.cloud.google.com/scheduler/docs/reference/rest/v1/projects.locations.jobs/create),
  [list](https://docs.cloud.google.com/scheduler/docs/reference/rest/v1/projects.locations.jobs/list),
  and [resume](https://docs.cloud.google.com/scheduler/docs/reference/rest/v1/projects.locations.jobs/resume)
  define parent targets and the `cloudscheduler.jobs.enable` permission.
- [Scheduler access control and role permissions](https://docs.cloud.google.com/scheduler/docs/access-control).

`SchedulerIamAuthorizationAdapterServiceTest` inventories all eight handlers and
RPCs. `SchedulerIamEnforcementTest` uses the official Java client over REST and
gRPC, with restricted emulator-issued credentials, positive controls, denial state
assertions, observed Pub/Sub delivery after permitted/denied runs, JSON null
normalization, domain-scoped project names, and disabled-mode controls. The compatibility workflow includes it
in the isolated enforcing native run. See the [Scheduler inventory](services/scheduler.md#iam-enforcement)
for local condition semantics and unsupported targets.

### Pub/Sub schema evidence

- The [Pub/Sub access control reference](https://docs.cloud.google.com/pubsub/docs/access-control) names the
  permission of each schema method and whether it is checked on the schema or on the project.
- Live `testIamPermissions` on a schema accepted `attach`, `commit`, `delete`, `get`, `getIamPolicy`,
  `listRevisions`, `rollback` and `setIamPolicy`, and refused `create`, `list` and `validate` as not valid
  for the resource. That is the same split between schema and project.
- IAM API `roles.get` for the five `roles/pubsub.*` roles in the adapter and for the basic roles. Both
  editor roles hold `pubsub.schemas.getIamPolicy` and no other Pub/Sub `getIamPolicy`. `roles/viewer`
  holds `pubsub.schemas.attach` and `pubsub.schemas.getIamPolicy`, `roles/pubsub.viewer` does not.
- Live `ValidateMessage` with a schema of a project that the caller cannot see: the same `NOT_FOUND` as
  `GetSchema` on that name. So Pub/Sub looks at the project of the named schema. The access control
  reference documents `pubsub.schemas.validate` on the containing project only, and only that is checked here.
- Live policy methods on a schema: the empty policy with etag `ACAB`, `NOT_FOUND` for a missing schema,
  and `INVALID_ARGUMENT` for a name with a revision, also for a caller that may not set policies.

No restricted caller could be made for the probes, so the permission of each method was not observed as a
denial. `pubsub.schemas.attach` is in the role slices but no method checks it: the reference does not
list it for topic creation or update. `CreateSchema` is evaluated on the project, because the REST
request carries the schema id in the query.

`PubSubIamAuthorizationAdapterServiceTest` inventories the handlers of both Pub/Sub REST controllers and
the three gRPC controllers, and the permission and target of each schema method.
`PubSubSchemaIamEnforceIntegrationTest` and `PubSubSchemaIamDisabledIntegrationTest` share one contract
over REST and gRPC. With the schema controllers removed from the adapter, 11 of its 16 enforce tests failed
with successful requests where denials were expected. `PubSubIamEnforcementTest` repeats the read,
denial and `testIamPermissions` paths with the official Java REST and gRPC clients.

### Firebase Auth evidence

- [Identity Platform access control](https://docs.cloud.google.com/identity-platform/docs/access-control)
  lists the permission for each method.
- The [batchGet reference](https://docs.cloud.google.com/identity-platform/docs/reference/rest/v1/projects.accounts/batchGet)
  says the password hash and salt need additional permissions and are redacted without them.
  [Firebase](https://firebase.google.com/docs/auth/admin/manage-users#password_hashes_of_listed_users)
  names `firebaseauth.configs.getHashConfig`.
- The [official Auth emulator](https://github.com/firebase/firebase-tools/blob/8d41199f3ecc7d38daaa7363d5f98f0c6a52c0bf/src/emulator/auth/operations.ts#L2453-L2459)
  notes that production sets `passwordHash` to `UkVEQUNURUQ=` and removes `salt`, except when exporting users.
- `gcloud iam roles describe` for the fourteen predefined roles in the adapter and for the basic roles.

`FirebaseAuthIamAuthorizationAdapterServiceTest` inventories the handlers and role slices.
`FirebaseAuthIamEnforcementTest` uses the official Identity Toolkit Java client with and without
enforcement. The exact production body of a denied request has not been checked.

### Cloud Logging sink evidence

- [ConfigServiceV2 proto](https://github.com/googleapis/googleapis/blob/master/google/logging/v2/logging_config.proto)
  and [Cloud Logging access control](https://cloud.google.com/logging/docs/access-control).
- The [Logging v2 discovery document](https://logging.googleapis.com/$discovery/rest?version=v2),
  revision `20261023`, exposes only create, delete, get, list, patch, and update on sinks. The
  [service configuration](https://github.com/googleapis/googleapis/blob/aa87617d67/google/logging/v2/logging_v2.yaml)
  declares no IAM policy mixin. Sink IAM policy methods therefore fail closed in enforce mode.
- [Logging v2 REST sink methods](https://cloud.google.com/logging/docs/reference/v2/rest/v2/organizations.sinks)
  and the [official Java REST SDK source](https://github.com/googleapis/google-api-java-client-services/blob/main/clients/google-api-services-logging/v2/2.0.0/com/google/api/services/logging/v2/Logging.java).
- `gcloud iam roles describe` metadata for all eleven `roles/logging.*` predefined roles:
  admin and configWriter grant all five sink permissions, viewer and privateLogViewer grant
  get and list, and the other seven grant no sink permissions. The published
  [Logging roles reference](https://docs.cloud.google.com/iam/docs/roles-permissions/logging)
  also lists these four supported role slices.
- Basic-role metadata: owner grants all five sink permissions; editor and viewer grant
  only get and list.
- Live project checks with the official Java REST and gRPC clients showed that
  create evaluates the future sink name, list evaluates the project parent, and get, update,
  and delete evaluate the existing sink name. A `resource.service` condition matched
  `logging.googleapis.com`; a `resource.type` condition matched
  `logging.googleapis.com/LogSink` for create, get, and list. Live organization checks
  confirmed all five RPCs and six REST forms with sink-name, parent-name,
  service, and type conditions. Organization REST denials returned HTTP 403 with
  `PERMISSION_DENIED`, `IAM_PERMISSION_DENIED` in `google.rpc.ErrorInfo`, and the denied
  permission and resource in metadata; gRPC returned `PERMISSION_DENIED`.

| Parent | REST JSON v2 | ConfigServiceV2 gRPC | Live authorization target |
|---|---|---|---|
| Project | Create, list, get, PUT, PATCH, delete | Create, list, get, update, delete | Future sink for create, parent for list, named sink otherwise |
| Organization | Create, list, get, PUT, PATCH, delete | Create, list, get, update, delete | Future sink for create, parent for list, named sink otherwise |

The live organization probe also confirmed that every method denies an unbound service account
after IAM propagation. The Java SDK checks use disabled sinks with a non-delivering destination;
they do not require log traffic. The emulator matches the observed authorization decisions and
transport status classes. Logging sink permission denials include the observed message,
legacy REST `forbidden` reason, and `google.rpc.ErrorInfo` permission and resource metadata
on REST and gRPC. Other error fields and headers have not been checked for exact parity.
An additional live project sink probe under a test organization was
denied over REST and gRPC with no binding. An organization-level
`roles/logging.configWriter` binding then permitted the same `GetSink` calls without a project
binding. The emulator applies this inheritance to Logging sinks when Resource Manager has
recorded the project-to-organization parent relationship.

`CloudLoggingIamAuthorizationAdapterServiceTest` inventories REST handlers and gRPC
requests. `LoggingSinkIamEnforcementTest` uses the official Java gRPC client;
`LoggingSinkRestIamEnforcementTest` uses the official Java REST discovery client.
Both exercise project and organization parents, conditional create grants, resource-name
scoping for sink and parent operations, unbound and insufficient-role denials, unchanged resources and
policies after denials, and disabled-mode controls.
The gRPC suite also verifies that sink policy reads, writes, and permission queries fail closed
for existing and missing sinks in enforce mode. Running that rejection test against a
disabled-mode server with enforce-mode expectations fails because the request succeeds.
Trusted setup can write organization parent policies through the shared
IAM mixin; evaluated callers retain the existing `FAILED_PRECONDITION` for bare
organization policy reads and writes.
Temporarily removing the create permission check made the conditional-create denial
assertion fail with a successful request; restoring the check made the suite pass.
The compatibility workflow includes both in its isolated enforcing native stage.
See the [sink IAM inventory](services/logging.md#sink-management-iam).

### Cloud Bigtable evidence

- [Bigtable access control](https://docs.cloud.google.com/bigtable/docs/access-control) lists the
  Bigtable permissions, the predefined roles, and the basic roles' Bigtable permissions. Of the
  methods, it only states that `CheckAndMutateRow` and `ReadModifyWriteRow` need both
  `bigtable.tables.readRows` and `bigtable.tables.mutateRows`. It also states that `allUsers` and
  `allAuthenticatedUsers` cannot be granted.
- The audit logging pages for the
  [admin API](https://docs.cloud.google.com/bigtable/docs/audit-logging-bigtableadmin) and the
  [data API](https://docs.cloud.google.com/bigtable/docs/audit-logging) give the permissions of
  each method, among them `bigtable.tables.update` for `UpdateTable` and
  `bigtable.instances.ping` for `PingAndWarm`. They list `CreateAuthorizedView` with
  `bigtable.authorizedViews.create`, `bigtable.tables.readRows` and `bigtable.tables.mutateRows`;
  like the other methods listed with several permissions, it checks all of them. That has not
  been checked against live Bigtable.
- The [Bigtable roles reference](https://docs.cloud.google.com/iam/docs/roles-permissions/bigtable)
  gives the permissions of `roles/bigtable.admin`, `editor`, `user`, `reader` and `viewer`.
- The [IAM Conditions resource attributes](https://docs.cloud.google.com/iam/docs/conditions-resource-attributes)
  name the service `bigtableadmin.googleapis.com` and the types
  `bigtableadmin.googleapis.com/Instance` and `bigtableadmin.googleapis.com/Table`.
- [`bigtable_table_admin.proto`](https://github.com/googleapis/googleapis/blob/master/google/bigtable/admin/v2/bigtable_table_admin.proto)
  declares `GetIamPolicy`, `SetIamPolicy` and `TestIamPermissions` on `BigtableTableAdmin`; the
  Bigtable service configuration has no `google.iam.v1.IAMPolicy` mixin.

For authorized views, the audit logging pages give the permissions of the view admin RPCs. The
access control page names the `bigtable.authorizedViews.*` permissions, lets a data RPC through
a view use the view permission in place of the table permission, and names the two-permission
writes through a view; the roles reference gives each role's view permissions. The access
control page says IAM conditions can use authorized view attributes, but the IAM Conditions
resource table lists no view type: `bigtableadmin.googleapis.com/AuthorizedView` is inferred
from the table type and has not been checked against live Bigtable. A view inherits its table's
policy, which inherits its project's.

`BigtableIamAuthorizationAdapterServiceTest` inventories every admin and data RPC.
`BigtableIamEnforceIntegrationTest` and `BigtableIamDisabledIntegrationTest` cover a table
grant, a sibling table, a forbidden permission on the same table, a project condition, project
inheritance and cross-project isolation, the two-permission writes, the policy methods and
`testIamPermissions`, the state after each denial, and a domain-scoped project such as
`example.com:p`. `BigtableIamEnforcementTest` uses the official Java admin and data clients in
both modes, also in a domain-scoped project. Temporarily removing every permission check
made five of the six enforcing integration tests fail with successful requests; restoring them
made the suite pass. Three more cases cover views: a view grant reaches that view's data and no
table or sibling view, a table grant is inherited by its views, and the view policy methods.
Temporarily skipping every check on a view made all three fail in enforce mode. Expired credentials, uncatalogued roles and unsupported CEL go through the
shared evaluator and are not tested again for Bigtable. See the
[Bigtable IAM inventory](services/bigtable.md#iam-enforcement).
