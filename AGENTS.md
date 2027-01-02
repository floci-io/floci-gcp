Guidance for AI coding agents working in the floci-gcp repository.

This file defines repository-specific operating rules for autonomous or semi-autonomous coding agents. Follow these instructions unless a maintainer explicitly tells you otherwise.

---

## Project Overview

floci-gcp is a Java-based local GCP emulator built on Quarkus.

Its goal is full GCP SDK and gcloud CLI compatibility through real GCP wire protocols, not convenience APIs or simplified abstractions.

floci-gcp acts as an open-source alternative to the GCP-provided emulators, unified under a single port.

- Port: 4588
- Stack:
  - Java 25
  - Quarkus 4.0.1
  - JUnit 5
  - RestAssured
  - Jackson 3 (every mapper from `JacksonConfig`, on Jackson 2 defaults)
  - quarkus-grpc (gRPC + HTTP/2 via ALPN on the same port)

Sources of truth: `src/main/resources/application.yml` for the port, `pom.xml` for versions. Update this list when you change either.

---

## First Principles

When making changes, follow these priorities:

1. Preserve GCP protocol compatibility
2. Match GCP SDK and gcloud CLI behavior
3. Reuse existing floci-gcp patterns
4. Prefer correctness over convenience
5. Keep changes narrow and testable

Critical rules:

- Do not introduce custom endpoint shapes
- Do not change request or response formats for convenience
- Do not perform broad refactors unless the task explicitly requires them
- Keep behavior aligned with GCP expectations and existing floci-gcp conventions

---

## Architecture

floci-gcp follows a layered design:

- **Controller / Handler**
  - Parses GCP protocol input (gRPC or REST)
  - Produces GCP-compatible responses

- **Service**
  - Contains business logic
  - Throws `GcpException`

- **Model**
  - Domain objects

### Core Infrastructure

- `EmulatorConfig`: `@ConfigMapping(prefix = "floci-gcp")` SmallRye Config interface
- `ServiceRegistry`
- `StorageBackend` + `StorageFactory`: from floci-core (`io.floci.core.storage`); floci-gcp keeps its side in
  `core/storage/` (`EmulatorStorageSettings`, `ProjectKeys`, `ProjectAwareStorageBackend`)
- Docker container labels: floci-core's `FlociLabels` (`io.floci.core.docker`)
- `GcpException` + `GcpExceptionMapper`
- `GcpGrpcController`: shared gRPC helpers, static `grpcError` for error mapping and `respondBlocking` /
  `orderedBlocking` for work that must leave the event loop; not a base class
- `ProjectContextFilter`: extracts GCP project ID from request path or headers
- `RequestContext`: `@RequestScoped` holder for the current project ID
- `GcpResourceNames`: utilities for parsing and building GCP resource name strings
- `EmulatorLifecycle`
- `XmlBuilder` + `XmlParser`: used by GCS (REST XML), from floci-core (`io.floci.core.xml`)

---

## Shared Code (floci-core)

Every Floci emulator builds on [floci-core](https://github.com/floci-io/floci-core). Code that is not specific
to GCP (storage, Docker containers, host ports, DNS, TLS, configuration keys, init hooks, XML and JSON setup)
belongs there; wire formats, error codes, resource names and service catalogs stay here. Before you write or
change such code, also when it is a private helper inside a service, look for it in floci-core:

1. **It is in the version of `floci-core.version` in `pom.xml`.** Use it. What only this emulator needs goes in a
   thin wrapper or subclass, not in a copy.
2. **It is only on floci-core's `main` or in a pull request there.** It cannot be used yet. Keep the local class,
   fix bugs in floci-core first, and add the class to [#1101](https://github.com/floci-io/floci-gcp/issues/1101).
3. **It is not in floci-core, and another emulator needs it or has a copy.** Write it here so that it can move, and
   add it to [floci-core#48](https://github.com/floci-io/floci-core/issues/48), or open an issue there when it
   needs a discussion.

In cases 2 and 3, add a `Shared code:` paragraph that links the issue to the class Javadoc:

```java
/**
 * Hands out host ports from a range.
 *
 * <p>Shared code: floci-core has this class too. Replace this copy once {@code floci-core.version} includes it, see
 * <a href="https://github.com/floci-io/floci-gcp/issues/1101">#1101</a>.
 */
```

After an update of `floci-core.version`, `grep -rn "Shared code:" src/main/java` lists the copies to check. A pull
request that replaces one deletes it with the tests that floci-core already has.

## Package Layout

- `io.floci.gcp.config`
- `io.floci.gcp.core.common`
- `io.floci.gcp.core.common.dns`
- `io.floci.gcp.core.common.docker`
- `io.floci.gcp.core.storage`
- `io.floci.gcp.lifecycle`
- `io.floci.gcp.services.<service>`

Typical service structure:

- `services/<svc>/`
  - `*Controller.java`
  - `*Service.java`
  - `model/`

Rule:
Copy an existing service pattern before introducing a new one.

---

## GCP Protocol Rules

floci-gcp must implement real GCP wire protocols.

Before changing protocol behavior, error handling, or response shapes, read and follow [Protocol Compatibility and Upstream Evidence](CONTRIBUTING.md#protocol-compatibility-and-upstream-evidence). Do not infer behavior across gRPC, REST JSON, REST XML, or HTTP/protobuf transports.

Before changing resource lifecycles, parent deletion, concurrency, locking, or storage-key formats, read and follow [Concurrency and Storage Invariants](CONTRIBUTING.md#concurrency-and-storage-invariants). State the invariant and inventory every competing mutation path before editing.

| Protocol | Services | Transport | Implementation |
|----------|----------|-----------|----------------|
| gRPC | Pub/Sub, Firestore, Datastore, Secret Manager, Cloud Tasks, Cloud Scheduler, Cloud KMS, Cloud Logging, Cloud Monitoring, IAM, GCS, BigQuery (Storage Read and Write APIs), Cloud Bigtable (data and table admin), Locations (`google.cloud.location.Locations` mixin) | HTTP/2 + proto3 | Generated `*Grpc.*ImplBase` subclass (Datastore and Locations implement `BindableService` directly) + `GcpGrpcController.grpcError` |
| REST JSON | 27 services under `src/main/java/io/floci/gcp/services/`; of the gRPC services above, only Firestore and Cloud Bigtable have no JAX-RS controller | HTTP/1.1 or HTTP/2 | JAX-RS |
| HTTP/protobuf | Datastore | HTTP/1.1 or HTTP/2 | JAX-RS, `application/x-protobuf` |
| REST XML | GCS (object operations) | HTTP/1.1 or HTTP/2 | JAX-RS + `XmlBuilder` |
| Docker Registry API | Artifact Registry (image push and pull) | HTTP/1.1 or HTTP/2 | Vert.x route (`DockerRegistryRoute`), streamed to a `registry:2` container |

Sources of truth: classes extending `*Grpc.*ImplBase` or implementing `BindableService` for the gRPC row, `@Path`-annotated controllers for the HTTP rows. Update this table when you add or remove either.

Treat feature support as transport-specific. A service exposing both gRPC and HTTP does not imply that every operation works over both transports.

### Single-port design

Both gRPC and REST are served on port **4588** via ALPN negotiation:

- `quarkus.http.http2=true`
- `quarkus.grpc.server.use-separate-server=false`

Source of truth: `src/main/resources/application.yml`. Update this section when you change the port or the HTTP/2 settings.

### Auth bypass

GCP SDKs skip credential checks when `*_EMULATOR_HOST` environment variables are set. With the default `iam.authorization-mode=disabled` and `gcs.verify-signed-urls=false`, floci-gcp does not cryptographically validate credentials: requests with no credential, external credentials, and emulator-issued OAuth or impersonated tokens are accepted. Floci-issued downscoped GCS tokens are always constrained by their Credential Access Boundary (CAB).
Opt-in `floci-gcp.services.iam.authorization-mode=enforce` also evaluates stored allow policies for Resource Manager v1 project metadata/policies, project policies through the shared IAM gRPC mixin, Cloud Run v2 service and revision REST operations, Cloud Run service-policy methods over REST and the shared IAM gRPC API, Secret Manager REST and gRPC secret and version operations, Firebase Auth account REST operations, Pub/Sub REST and gRPC topic, subscription, snapshot and schema methods, Cloud Scheduler job REST and gRPC operations, Cloud Logging project and organization sink REST and gRPC operations, Cloud Logging entry listing over REST and gRPC (Data Access audit entries only with `logging.privateLogEntries.list`), IAM service-account and key REST operations, direct IAM Credentials access-token and ID-token issuance and blob/JWT signing, service-account policies over REST and the shared IAM gRPC API, IAM project and organization custom-role REST management, Cloud Bigtable table and authorized view admin and data gRPC operations with table and view policy methods on `BigtableTableAdmin`, and supported GCS REST bucket and object operations. Bindings to API-created custom roles grant the role's stored `includedPermissions` within their project, or for organization roles in projects whose recorded parent is that organization; custom-role bindings in GCS bucket policies grant nothing. GCS applies CAB before IAM and retains the source principal for valid downscoped credentials. Anonymous/external credentials bypass Resource Manager, Cloud Run, Secret Manager, Firebase Auth, Pub/Sub, Cloud Scheduler, Cloud Logging sink management and entry listing, Cloud Bigtable, and IAM enforcement; GCS evaluates them as anonymous so `allUsers` bindings work. In enforce mode, Docker-backed Cloud Run deployments with secret environment variables require an authenticated deployer with `iam.serviceAccounts.actAs`. Cloud Run jobs, worker pools, instances, invocation and operations, GCS ACLs, GCS gRPC, the Pub/Sub `pubsub.schemas.attach` check on topics, the other Cloud Logging entry methods, and other services remain unenforced. Cloud Logging folder and billing-account sinks fail closed for evaluated callers. See [IAM enforcement](docs/services/iam.md#opt-in-enforcement) and the [service extension contract](docs/iam-enforcement.md).

### Project ID as multi-tenancy key

GCP resource names follow `projects/{project}/...`. The project ID is the multi-tenancy boundary. A service isolates projects in one of two ways: a global store (`StorageFactory.createGlobal`) whose key names the project, which is what most services use, or a project-aware store (`StorageFactory.create`), where `ProjectAwareStorageBackend` prefixes every key with the request's project. In a global store the key is normally the full `projects/{project}/...` resource name; IAM composes its own (`sa:{project}:{email}`, `key:{project}:{email}:{keyId}`). A service can mix both kinds: BigQuery uses project-aware stores for datasets, tables and jobs, and a global store keyed by the full stream name for Storage Write API streams. Three stores keep the project out of the key: Cloud Storage, because bucket names are global in GCP, keys buckets and objects by bucket name and holds the owning project as a field of the bucket; GKE operations are keyed by operation ID and filtered by the project in their `selfLink`; credential tokens are keyed by token value and belong to no project. The project-aware kind reads the project from `RequestContext`: `ProjectContextFilter` sets it for REST requests and `ProjectContextGrpcInterceptor` for gRPC calls. Code that runs as another project, or off a request (a background thread, a streaming call working on several projects), uses `RequestScopes.callAs(project, ...)` or `forProject(...)`.

Resolution order in `ProjectContextFilter`:
1. URL path segment `projects/{project}/...`
2. `x-goog-request-params` header (`project=...`)
3. `EmulatorConfig.defaultProjectId()` fallback

### Important exceptions

- GCS uses REST XML for object operations and REST JSON for bucket management; keep them aligned
- gRPC services use pre-compiled stubs from `grpc-google-cloud-*` artifacts. Do not introduce raw `.proto` codegen
- Management APIs should be validated with GCP SDK clients, not only handcrafted HTTP requests

---

## XML / JSON Rules

- Use `XmlBuilder` for XML responses (GCS object API)
- Use `XmlParser` for XML parsing; do not use regex
- JSON errors must follow GCP error structures: `{"error": {"code": 404, "message": "...", "status": "NOT_FOUND"}}`
- gRPC errors must map to `io.grpc.Status` codes via `GcpException.grpcCode()`
- Types returned directly from controllers must remain compatible with native-image reflection requirements

---

## Storage Rules

Supported storage modes:

- `memory`
- `persistent`
- `hybrid`
- `wal`

Source of truth: floci-core's `StorageFactory` and `EmulatorConfig`. Update this list when you add or remove a mode.

Rules:

- Always use `StorageFactory`
- Do not instantiate storage implementations directly inside services
- Respect lifecycle hooks for load and flush behavior
- A new store for project-scoped resources puts the GCP project in the key: either the key names the project in a global store (`createGlobal`), preferably as the full `projects/{project}/...` resource name, or the store is project-aware (`create`) and `ProjectAwareStorageBackend` adds the prefix. Do not key a new global store by a bare resource ID
- Existing stores that differ are valid and keep their keys, so saved data stays readable: IAM (`sa:{project}:{email}`), Cloud Storage (bucket name, owner on the bucket), GKE operations (operation ID, project in `selfLink`) and credential tokens (token value, not project-scoped). Do not rekey them to fit the rule above

Important nuance:

`EmulatorConfig` declares `@WithDefault` values, but `application.yml` defines effective runtime behavior. Treat repository YAML as the source of truth unless a task explicitly changes configuration semantics.

When adding storage-related behavior:

1. Update `EmulatorConfig`
2. Update main `application.yml`
3. Update test `application.yml`
4. Wire through `StorageFactory`
5. Verify lifecycle integration

---

## Configuration Rules

Configuration lives under `floci-gcp.*`.

`EmulatorConfig` is a `@ConfigMapping(prefix = "floci-gcp")` SmallRye Config interface. Nested config groups are inner interfaces. Defaults use `@WithDefault`. Do **not** use `@ApplicationScoped` + `@ConfigProperty` for config. Use `@ConfigMapping` instead.

When adding config:

1. Add a method (and nested interface if needed) to `EmulatorConfig`
2. Annotate with `@WithDefault` for the default value
3. Add the property to main `application.yml`
4. Add it to test `application.yml` if needed
5. Update documentation if user-facing
6. Follow `FLOCI_GCP_*` environment variable conventions

Critical areas:

- `floci-gcp.base-url`
- `floci-gcp.hostname`
- `floci-gcp.default-project-id`
- `floci-gcp.port`
- persistence paths
- Docker networking

---

## Build & Run

    ./mvnw quarkus:dev
    ./mvnw test
    ./mvnw clean package
    ./mvnw clean package -DskipTests

### Focused tests

    ./mvnw test -Dtest=GcsIntegrationTest
    ./mvnw test -Dtest=PubSubIntegrationTest#publishMessage

---

## Compatibility Project

Compatibility tests live in `./compatibility-tests/` and validate floci-gcp against real GCP tooling (SDK clients and Infrastructure-as-Code providers), not just handcrafted HTTP.

### Layout

Each subdirectory is a self-contained suite with its own `Dockerfile`:

- `sdk-test-java`: GCP SDK for Java. **Default / reference suite**; preferred for management-plane validation when it covers the affected API.
- `sdk-test-node`: GCP SDK for Node.js
- `sdk-test-python`: GCP SDK for Python
- `sdk-test-ruby`: locked Ruby 3.4.5 Google SDK clients with Minitest and JUnit output
- `sdk-test-php`: locked GCP SDK for PHP, over gRPC and REST
- `sdk-test-go`: GCP SDK for Go
- `sdk-test-rust`: official Rust client
- `sdk-test-gcloud`: gcloud CLI (bats-based)
- `compat-terraform`: Terraform `hashicorp/google` provider (bats-based)
- `compat-opentofu`: OpenTofu `hashicorp/google` provider (bats-based)

Use another official SDK or gcloud suite when it better represents the changed client path.

`compatibility-tests/justfile` provides per-suite recipes (`just test-java`, `just test-terraform`, …) for running a suite locally against a running floci-gcp instance.

Sources of truth: the `compatibility-tests/` subdirectories and `matrix.test` in `.github/workflows/compatibility.yml`. Update this list when you add or remove a suite.

### How suites run in CI

`.github/workflows/compatibility.yml` builds the floci-gcp image once, then runs one matrix job per suite:

1. Start floci-gcp as a container on a shared Docker network (`compat-net`), reachable as `http://floci-gcp:4588`.
2. Build the suite image from `compatibility-tests/<suite>`.
3. `docker run` the suite against the emulator with `/results` mounted.
4. Each suite writes JUnit XML to `/results`, consumed by the test-summary step; emulator logs are dumped on failure.

Every suite receives the same endpoint variables: `FLOCI_GCP_ENDPOINT`, `FLOCI_ENDPOINT`, `FLOCI_HOST` and `FLOCI_PROJECT`. The SDK suites and `sdk-test-gcloud` read `FLOCI_GCP_ENDPOINT`; only `compat-terraform` and `compat-opentofu` read the other three.

The Java job additionally starts an isolated native emulator with IAM enforcement on and runs
`IamEnforcementTest`, `IamServiceAccountIamEnforcementTest`, `IamCustomRoleIamEnforcementTest`,
`CloudRunIamEnforcementTest`, `PubSubIamEnforcementTest`, `LoggingExportIamEnforcementTest`,
`LoggingSinkIamEnforcementTest`, `LoggingSinkRestIamEnforcementTest`,
`SchedulerIamEnforcementTest`, `FirebaseAuthIamEnforcementTest`, and `BigtableIamEnforcementTest` with
`FLOCI_GCP_IAM_TEST_ENFORCEMENT=true`. Its JUnit XML is stored
under `/results` in a separate `test-results/iam` host directory. The ordinary Java suite
still runs with enforcement disabled.

A separate `compat-image-gcplocal` job builds the `tools` stage of `docker/Dockerfile.compat` (gcloud,
the Python client libraries and `bin/gcplocal`) and runs `gcplocal` as the image's user 1001 against the
same native emulator: storage, Secret Manager and KMS round trips, `bq version`, and checks that
gcloud runs on `/usr/bin/python3.12`, that `gcplocal env` keeps caller-set variables and that `gsutil`
is absent.

Source of truth: `.github/workflows/compatibility.yml`. Update this section when you change the network, the results mount, or the endpoint variables.

### Adding a suite to CI

1. Give the suite directory a `Dockerfile` whose entrypoint runs the tests and writes JUnit XML to `/results`.
2. Add the directory name to the `matrix.test` list in `compatibility.yml`.
3. Keep test output visible: do not silence the runner (e.g. avoid `mvn test -q`); a hanging test must be diagnosable from the streamed log.

### IaC suites (Terraform / OpenTofu)

- Configure each google provider `*_custom_endpoint` with the base path required by that endpoint's provider contract. Do not apply one path rule to every service. For example, Storage uses `${var.endpoint}/storage/v1/`, Secret Manager uses `${var.endpoint}/v1/`, and IAM intentionally uses the versionless `${var.endpoint}/`. Follow the checked-in Terraform and OpenTofu provider configurations when adding coverage.
- Auth is bypassed with a fake `GOOGLE_OAUTH_ACCESS_TOKEN`; the emulator ignores it.
- A provider resource is testable only when the provider can target an implemented compatible HTTP API. Do not infer IaC compatibility merely because a service exposes some HTTP or gRPC transport.

### Guidelines

- Prefer GCP SDK clients over raw HTTP for management-plane validation.
- Validate any change that may affect real SDK behavior against this suite.
- Java-based tests (`sdk-test-java`) are preferred for management-plane API validation.
- If the suite is unavailable locally, state that limitation explicitly (e.g. in the PR description).

---

## Testing Rules

### Conventions

- Unit tests: `*ServiceTest.java`
- Integration tests: `*IntegrationTest.java`
- Prefer package-private constructors for testability
- Integration tests may use ordered execution when stateful behavior requires it

### Expectations

- Test any behavior affecting GCP compatibility
- Do not rely only on manual HTTP testing
- Prefer SDK-based validation where possible

### When touching protocol behavior

If a change affects request parsing, response shape, error handling, persistence semantics, URL generation, or service enablement:

1. Add or update automated tests
2. Prefer SDK-based verification where possible
3. Check compatibility across alternate protocol paths (gRPC and REST where both exist)
4. Document intentional deviations clearly

---

## Error Handling

- Services should throw `GcpException`
- REST flows use `GcpExceptionMapper` → `{"error": {"code": N, "message": "...", "status": "..."}}`
- gRPC flows use `GcpGrpcController.grpcError(observer, t)` → `StatusRuntimeException`
- Controller return types must remain reflection-safe

---

## Service Implementation Pattern

When adding functionality:

1. Identify the GCP protocol (gRPC or REST)
2. Reuse an existing service pattern
3. Keep controllers thin
4. Use `GcpException` for domain errors
5. Reuse shared utilities (`GcpResourceNames`, `XmlBuilder`, etc.)
6. Update config, storage, docs, and tests together
7. Validate behavior against GCP SDK expectations

---

## Adding a New GCP Service

1. Create a package under `services/`
2. Add:
   - Controller (extends the generated `*Grpc.*ImplBase`, or implements `BindableService`, for gRPC; JAX-RS resource for REST)
   - Service
   - `model/`
3. Register the service in `ServiceRegistry`
4. Add config to `EmulatorConfig` (enabled flag, storage key)
5. Add YAML config in main and test config files
6. Wire storage through `StorageFactory`
7. Add tests
8. Update documentation

### Tenancy touchpoints

`ServiceRegistryConsistencyTest` fails until a new service does each of these, or adds an
entry with a one-line reason to the matching exemption map in that test:

- Name the API on the descriptor: `.api("<svc>.googleapis.com", "<API title>")`. Without it
  Service Usage enforcement never gates the service (`NO_API_NAME`).
- List every JAX-RS resource and every gRPC controller in `.resourceClasses(...)`. REST
  resources gated only by Service Usage go in `.api(name, title, extra...)`.
  `GrpcServerManager.bind` and `ServiceEnabledFilter` look classes up in the registry, so a
  missing class is served ungated (`UNREGISTERED_ENDPOINTS`).
- Register a `ServiceUsageAdapter` when a gRPC request names its project in a field the
  generic resolution does not read (anything but an annotated resource name of the API, the
  request's `name`, `parent`, `resource`, `project`, `project_id`, a repeated string, or a field
  its `google.api.http` path binds to `projects/...`, which SDKs send as `x-goog-request-params`),
  or the default project is gated instead (`GRPC_PROJECT_RESOLUTION`).
- Check locations through `LocationCatalog.requireLocation`, `requireListLocation` or
  `requireParentLocation` when the service serves `projects/*/locations/*` resources, so
  `floci-gcp.locations.strict` applies (`NO_LOCATION_CHECK`).
- Keep an `IamAuthorizationAdapter`'s `restControllers()` and `grpcServices()` in step with the
  registered controllers.

An exemption that no longer applies also fails the test, so remove it when the gap is fixed.

### Services with container sidecars

If the service launches real Docker containers (sidecars / data planes), it
**must** expose a single root-level `mock` flag on its `*ServiceConfig`
(`boolean mock();`) that keeps the service metadata-only without Docker.
mirroring `kafka.mock`, `cloudsql.mock`, and `cloudrun.mock` (env var
`FLOCI_GCP_SERVICES_<SVC>_MOCK`). Gate every container interaction in the
service layer on `!mock()` (keep the Docker driver/manager class free of the
flag). Do not add a separate `enabled`-style opt-in for the container path: the
`mock` flag is the only toggle, defaulting to `false` (`kafka.mock`,
`cloudsql.mock`, `cloudrun.mock` all default `false`). Always set `mock: true`
in `src/test/resources/application.yml` so the suite never starts containers.

---

## Code Style

### General

- Use constructor injection
- Prefer self-explanatory code over comments
- Avoid unnecessary comments
- Always use braces in conditionals
- Never leave a `catch` block empty. Four `catch (... ignored) {}` blocks predate this rule
  (`ProjectAwareStorageBackend`, `GcsUploadController`, and two in `CloudTasksController`); they
  name the variable correctly but carry no comment, and are stragglers rather than the pattern.
  If an exception is intentionally tolerated, log it with
  enough context to diagnose it later. When swallowing really is correct and logging would be
  noise, name the variable `ignored` or `expected` and say in a comment why it is safe. A bare
  `catch (Exception e) {}` is never acceptable.
- Follow existing project patterns
- Use modern Java features only when they improve clarity

### Types and names

- **Do not use `var`. Write the explicit type.** floci-gcp reproduces GCP wire contracts, so the
  concrete type at a call site is usually the thing under review: whether a value is a
  `LinkedHashMap` or a `Map`, a generated protobuf type or floci's own model, is exactly what a
  reviewer needs to see. This covers local declarations, enhanced-for
  (`for (TableFieldSchema field : fields)`), classic for-init, and try-with-resources. The one
  exception is a record deconstruction pattern (`case Node(var left, var right) ->`), where
  naming the component types is pure noise.
- **Import the classes you use. Do not write fully-qualified names inline.**
  `new ArrayList<>()`, never `new java.util.ArrayList<>()`. The only reason to qualify inline is
  a genuine name collision inside one file: import the type used more often, qualify the other,
  and leave a short comment naming the clash. The real example in this repo is `io.grpc.Status`
  qualified inline in `FirestoreController` and `EventarcService`, both of which import
  `com.google.rpc.Status`. Generated protobuf types collide with floci's own models often enough
  that this comes up whenever a service grows a gRPC surface beside its REST one.

### Imports

- No wildcard imports in `src/main`. Static wildcards stay fine in tests, where
  `Assertions.*`, `Mockito.*` and `Matchers.*` are the established idiom.
- Import order: non-`java`/`javax` imports alphabetically, then `java.*` and `javax.*` last.
  This is the IntelliJ default layout and what most of the tree already uses.

### Conventions the codebase already follows

Written down so they stay true. New code should match them without thinking. A violation you
find in the tree is a straggler, not a precedent.

Counts below are measured on `src/main` at 206719d, with the command that produced them, so they
can be re-run rather than trusted:

```bash
git grep -hoE '(^|[^A-Za-z_."])var[[:space:]]+[A-Za-z_]' 206719d -- 'src/main/*.java' | wc -l   # 56, in 17 files
git grep -c '^import .*\.\*;' 206719d -- 'src/main/*.java' | wc -l                              # 31 wildcard imports
git grep -lP '^\t' 206719d -- 'src/main/*.java' | wc -l                                         # 19 tab-indented files
git grep -nE '(^|[^a-zA-Z0-9_."])java(x)?\.[a-z]+\.[A-Z]' 206719d -- 'src/main/*.java' \
  | grep -v ':import ' | wc -l                                                                  # 76 lines, 21 files
```

The `var` and wildcard counts are being taken to zero file by file. `src/test` is out of scope
for now, at 127 uses of `var` and 41 wildcard imports. Of the 76 inline fully-qualified names, 29
are `java.lang.Object` in `GcsGrpcMapper`.

- 4-space indentation, K&R braces. Do not indent with a tab. This one is aspirational rather than
  already true: 19 files still use tab indentation, `CredentialAccessBoundaryParser` (196 lines)
  and `GcsAuthorizationService` (94) worst among them.
- JBoss Logging, in a field named `LOG` (79 of the 80 files that log; `CloudSqlContainerDataPlane`
  injects an instance `log` so a test can capture it). Both parameterized forms are in use: 459
  `...f()` calls and 155 `...v()`. Prefer `...f()` in new code, and never concatenate strings in a
  log call: there are none, keep it that way.
- No `printStackTrace`, anywhere, and no `System.out` or `System.err` in `src/main`. There are
  none today. A test may print a failure repro just before failing, which is the only good
  reason to print from a test: an assertion message usually says it better.
- `java.time` for everything floci owns. `Calendar` and `SimpleDateFormat` appear nowhere and
  must not be introduced. A `Date` survives only at a third-party boundary that forces one;
  convert there with `Date.from(instant)` and keep `java.time` on floci's side of it.
- Constructor injection in `src/main`. Field injection is fine in tests.
- `Optional` as a return type, and rarely as a field: two exist, a cache in
  `CurrentContainerNetworkResolver` and the injected `appVersion` in `EmulatorLifecycle`. Do not
  add more, and prefer not to take one as a parameter, which `ContainerBuilder.resolveImage` and
  `normalizeImageRegistryBase` still do.
- Switch expressions over switch statements. Pattern-matching `instanceof` over
  cast-after-check.
- `GcpException` for domain errors, mapped by `GcpExceptionMapper` (REST) and
  `GcpGrpcController.grpcError` (gRPC).
- `final` on service fields, but not on locals or parameters.

### Tests

These describe `src/test`. `compatibility-tests` is a separate module with the opposite idiom,
AssertJ rather than JUnit assertions. Follow the module you are in.

- Unit tests are `*ServiceTest`, integration tests `*IntegrationTest` (see Testing Rules).
- Name test methods as a camelCase sentence (`publishMessageRoundTripsThroughPull`) or as
  `method_scenario_expectation`. `testX` names are not the pattern to copy.

---

## Documentation Style

- No em-dashes anywhere, in any content. Use colons, commas, or periods.

## Logging

- Use JBoss Logging
- Keep logs structured
- Avoid noisy logs in hot paths

---

## Pull Request Guidelines

- Keep changes focused
- Avoid unrelated refactors
- Preserve behavior unless the task explicitly requires change
- Update docs when necessary
- Explain missing tests when behavior changed but no automated coverage was added

Conventional commits:

- `feat:`
- `fix:`
- `perf:`
- `docs:`
- `chore:`

Do not add `Co-Authored-By` trailers for AI tools in commit messages. Keep attribution limited to human contributors.

---

## Release Awareness

- Changes merged into `main` do not automatically imply a stable release
- Releases are cut from `main` via the "Release Cut" workflow (`workflow_dispatch`
  on `.github/workflows/release-cut.yml`), which runs semantic-release: it bumps
  `pom.xml`, writes `CHANGELOG.md`, commits, tags, and creates the GitHub Release
- `release/x.y.x` branches are retired for now
- Tags still trigger the publishing workflows (`release.yml`)

Treat release workflows as critical infrastructure.

---

## Agent Workflow

### Before editing

1. Identify service and protocol (gRPC or REST)
2. Locate an existing implementation to mirror
3. For infrastructure code, check floci-core first ([Shared Code](#shared-code-floci-core))
4. Check config impact
5. Check storage impact
6. Check documentation impact
7. Define the minimal useful test plan

### Before finishing

1. Run relevant tests
2. Validate protocol behavior
3. Ensure no custom endpoints were introduced
4. Verify config and docs updates

---

## Common Mistakes

- Creating non-GCP endpoints
- Bypassing `StorageFactory`
- Writing infrastructure code that floci-core already has
- Changing wire formats without tests
- Forgetting YAML updates
- Producing inconsistent resource names (must match `projects/{project}/...` pattern)
- Testing only with raw HTTP (use SDK clients)
- Using `@ApplicationScoped` + `@ConfigProperty` for config. Use `@ConfigMapping` interfaces instead
- Introducing unnecessary new patterns

---

## Human Handoff

If behavior is unclear:

1. Prefer GCP behavior
2. Then existing floci-gcp behavior
3. Then compatibility test expectations

If a task would require broad architectural changes, stop and surface the tradeoffs instead of refactoring across services blindly.

---

## GCP SDK Source as Reference

Don't try to look into jars from `~/.m2/repository`: they are not source code. Refer to the actual GCP SDK source code for accurate behavior and protocol details.

The proto definitions for each gRPC service are the authoritative source for request/response shapes and field semantics.

Pre-compiled stub artifacts used (do not add raw `.proto` codegen), all under `com.google.api.grpc`:
- `grpc-google-cloud-pubsub-v1`
- `grpc-google-cloud-firestore-v1`
- `grpc-google-cloud-secretmanager-v1`
- `grpc-google-cloud-tasks-v2`
- `grpc-google-cloud-scheduler-v1`
- `grpc-google-cloud-kms-v1`
- `grpc-google-cloud-logging-v2`
- `grpc-google-cloud-monitoring-v3`
- `grpc-google-cloud-storage-v2`
- `grpc-google-cloud-bigquerystorage-v1`
- `grpc-google-cloud-bigtable-v2`
- `grpc-google-cloud-bigtable-admin-v2`
- `grpc-google-iam-v1`
- `proto-google-cloud-artifact-registry-v1`
- `proto-google-cloud-datastore-v1` (protos only; Datastore implements `BindableService` directly)
- `proto-google-cloud-eventarc-v1`
- `proto-google-cloud-ftp-v1`
- `proto-google-cloud-functions-v2`
- `proto-google-cloud-run-v2`
- `proto-google-cloud-service-usage-v1`
- `proto-google-cloud-service-usage-v1beta1`
- `proto-google-common-protos`

Source of truth: the `com.google.api.grpc` dependencies in `pom.xml`. Update this list when you add or remove one.
