# Cloud Storage (GCS)

floci-gcp emulates Google Cloud Storage using the real GCP wire protocols:

- **gRPC v2**, bucket and object management plus streaming reads and writes
- **REST XML**, object operations (upload, download, delete, list objects)
- **REST JSON**, bucket and object management, IAM, ACLs, notifications, HMAC keys, and uploads

## IAM enforcement scope

With `FLOCI_GCP_SERVICES_IAM_AUTHORIZATION_MODE=enforce`, supported REST bucket
metadata, bucket IAM-policy, retention-lock, storage-layout, and notification
operations evaluate stored bucket and owning-project policies. Bucket
`testIamPermissions` returns only granted permissions. Anonymous and unrecognized
external credentials are evaluated as anonymous, so `allUsers` bindings work.

Supported REST JSON and XML object reads, writes, updates, deletes, listing,
compose, copy, rewrite, move, restore, resumable uploads, and XML multipart
uploads use the same evaluator. GCS applies Credential Access Boundary checks
before IAM and retains the source principal for valid downscoped credentials.
ACLs and GCS v2 data methods are not IAM-enforced. See
[IAM enforcement and limitations](iam.md#opt-in-enforcement).

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_GCP_SERVICES_GCS_ENABLED` | `true` | Enable/disable Cloud Storage |
| `FLOCI_GCP_SERVICES_GCS_UPLOAD_SESSION_IDLE_TIMEOUT_SECONDS` | `604800` | Idle time before an unfinished resumable or streaming upload session is dropped, matching the real GCS seven-day session window. Lower it on long-lived instances to reclaim buffered bytes sooner |
| `FLOCI_GCP_SERVICES_GCS_UPLOAD_SESSION_SWEEP_INTERVAL_SECONDS` | `3600` | How often abandoned upload sessions are swept; `0` disables the sweeper |
| `FLOCI_GCP_SERVICES_GCS_SOFT_DELETE_SWEEP_INTERVAL_SECONDS` | `3600` | How often soft-deleted objects and buckets past their `hardDeleteTime` are deleted for good; `0` disables the sweeper |
| `FLOCI_GCP_SERVICES_GCS_VERIFY_SIGNED_URLS` | `false` | Verify the signature of V4 signed URLs (`GOOG4-RSA-SHA256`) on the XML API against the signing service account's keys; when `false`, only expiry is checked |
| `FLOCI_GCP_BASE_URL` | `http://localhost:4588` | Base URL embedded in object URLs and pre-signed URLs |

## Emulator Variable

```bash
export STORAGE_EMULATOR_HOST=http://localhost:4588
export STORAGE_EMULATOR_HOST_GRPC=localhost:4588
```

REST clients use `STORAGE_EMULATOR_HOST`. The Go gRPC client uses
`STORAGE_EMULATOR_HOST_GRPC` without a URL scheme. Java gRPC clients configure
the endpoint through `StorageOptions.grpc()`.

## Service Account Authentication

Clients can exercise the normal service-account OAuth flow by setting the
credential's `token_uri` to the emulator:

```json
{
  "type": "service_account",
  "project_id": "floci-local",
  "private_key_id": "test-key",
  "private_key": "-----BEGIN PRIVATE KEY-----\n...\n-----END PRIVATE KEY-----\n",
  "client_email": "test@floci-local.iam.gserviceaccount.com",
  "client_id": "123456789",
  "token_uri": "http://localhost:4588/token"
}
```

floci-gcp implements the standard OAuth JWT bearer exchange and returns a
short-lived Bearer token. With the default IAM authorization mode, as with other
emulator credentials, JWT signatures and Bearer tokens are not validated. In
`enforce` mode the assertion is verified against the service account's keys and
the token acts as that service account; see
[OAuth token exchange](iam.md#oauth-token-exchange).

The exchange is served at `/token` (Google's `oauth2.googleapis.com/token`) and
at `/oauth2/v4/token` (the legacy `www.googleapis.com/oauth2/v4/token`), and
accepts the request as `application/x-www-form-urlencoded` or `application/json`.

## Quick Start

=== "gcloud CLI"

    ```bash
    export STORAGE_EMULATOR_HOST=http://localhost:4588

    # Create a bucket
    gcloud storage buckets create gs://my-bucket

    # Upload an object
    echo "hello from floci-gcp" | gcloud storage cp - gs://my-bucket/hello.txt

    # List objects
    gcloud storage ls gs://my-bucket

    # Download
    gcloud storage cp gs://my-bucket/hello.txt -

    # Delete
    gcloud storage rm gs://my-bucket/hello.txt
    ```

=== "Java"

    ```java
    Storage storage = StorageOptions.newBuilder()
        .setHost("http://localhost:4588")
        .setProjectId("floci-local")
        .setCredentials(NoCredentials.getInstance())
        .build()
        .getService();

    // Create bucket
    Bucket bucket = storage.create(BucketInfo.of("my-bucket"));

    // Upload object
    Blob blob = storage.create(
        BlobInfo.newBuilder("my-bucket", "hello.txt").build(),
        "hello from floci-gcp".getBytes());

    // Download object
    byte[] content = storage.readAllBytes("my-bucket", "hello.txt");

    // List objects
    Page<Blob> blobs = storage.list("my-bucket");
    blobs.iterateAll().forEach(b -> System.out.println(b.getName()));

    // Delete object
    storage.delete("my-bucket", "hello.txt");
    ```

=== "Java gRPC"

    ```java
    Storage storage = StorageOptions.grpc()
        .setHost("http://localhost:4588")
        .setProjectId("floci-local")
        .setCredentials(NoCredentials.getInstance())
        .build()
        .getService();

    storage.create(BucketInfo.of("my-bucket"));
    storage.create(
        BlobInfo.newBuilder("my-bucket", "hello.txt").build(),
        "hello from floci-gcp".getBytes());
    ```

=== "Go gRPC"

    ```go
    os.Setenv("STORAGE_EMULATOR_HOST_GRPC", "localhost:4588")
    client, err := storage.NewGRPCClient(ctx)
    if err != nil {
        log.Fatal(err)
    }
    defer client.Close()
    ```

=== "Python"

    ```python
    import os
    os.environ["STORAGE_EMULATOR_HOST"] = "http://localhost:4588"

    from google.cloud import storage

    client = storage.Client(project="floci-local")

    # Create bucket
    bucket = client.bucket("my-bucket")
    client.create_bucket(bucket)

    # Upload object
    blob = bucket.blob("hello.txt")
    blob.upload_from_string("hello from floci-gcp")

    # Download object
    content = blob.download_as_text()

    # List objects
    for b in client.list_blobs("my-bucket"):
        print(b.name)

    # Delete
    blob.delete()
    ```

=== "Node.js"

    ```javascript
    import { Storage } from "@google-cloud/storage";

    const storage = new Storage({
      apiEndpoint: "http://localhost:4588",
      projectId: "floci-local",
    });

    // Create bucket
    await storage.createBucket("my-bucket");

    // Upload object
    await storage.bucket("my-bucket").file("hello.txt")
        .save("hello from floci-gcp");

    // Download
    const [content] = await storage.bucket("my-bucket").file("hello.txt").download();

    // List objects
    const [files] = await storage.bucket("my-bucket").getFiles();
    files.forEach(f => console.log(f.name));
    ```

## Multipart Upload

floci-gcp supports multipart (resumable) upload, the standard GCS mechanism for large objects. The GCP SDK uses this automatically for objects above a threshold.

## Resumable Upload Sessions

`POST /upload/storage/v1/b/{bucket}/o?uploadType=resumable` opens a session and returns
the session URL in the `Location` header. Chunks go to that URL with a `Content-Range`
header, using either `PUT` or `POST`, the Java, Node and Python SDKs send `PUT`, the Go
SDK sends `POST`, and both are handled the same way.

The session URL is an authorization token. After the opening request is authorized,
status queries and chunks need only the session URL and may omit the `Authorization`
header. Keep session URLs secret and share them only with clients that may complete
the upload.

A browser that receives the session URL sends a CORS preflight (`OPTIONS`) before its
first chunk. The session URL is a JSON API route, so the preflight gets the JSON API
defaults described under [CORS](#cors), whatever the bucket's `cors` configuration says.

Session behavior matches GCS:

| Request to the session URL | Response |
|---|---|
| Chunk that leaves bytes missing | `308` with `Range: bytes=0-<last received byte>` |
| Chunk that completes the object | `200` with the object metadata |
| Status query (`Content-Range: bytes */<total>` or `bytes */*`) | `308` with the received range, or `200` with the object metadata once complete |
| Chunk already received in full | `308` with the unchanged received range, without appending it again |
| Chunk starting past the received bytes | `503` with a `text/plain` body, matching GCS |
| Any chunk or status query after completion | `200` with the stored object metadata |
| `DELETE` on an unfinished session | `499`, and the session is cancelled without creating the object |
| Any request after cancellation | `404` |
| Unknown or expired `upload_id` | `404` |
| Chunk, status query or `DELETE` on a path naming another bucket than the session's | `404`, and the session is left untouched |

A `DELETE` on a session that has already completed answers `404` and leaves the object in
place. How GCS answers that case is not documented, so this behavior is not verified
against it.

Clients send every request to the session URL exactly as `Location` returned it, so the
path always names the session's bucket. GCS does not document a session URL edited to name
another bucket; floci-gcp answers it like an unknown session, and Service Usage checks the
project that owns the bucket in the path, as on every other JSON API route. With Service
Usage enforcement on and Storage disabled for that project, the request answers `403` before
the session is looked up. A malformed `Content-Range` answers `400` before the session is
looked up, so it does not tell a session on another bucket apart from an unknown one.

The offset gap is the one session error GCS does not serve as JSON. Its body is the bare
message as `text/plain`, and the Java SDK sniffs that content type to tell a client-side
data loss apart from a transient `503`, failing fast rather than retrying. floci-gcp
reproduces the response byte for byte, down to the double space after `Invalid request.`:

```
HTTP/1.1 503 Service Unavailable
content-type: text/plain; charset=utf-8
content-length: 138

Invalid request.  According to the Content-Range header, the upload offset is 4 byte(s), which exceeds already uploaded size of 0 byte(s).
```

The Go SDK sends `X-GUploader-No-308: yes` because `308` collides with the RFC 7238
"Permanent Redirect" semantics. floci-gcp answers those requests the way GCS does: `200`
with `X-HTTP-Status-Code-Override: 308` and the same `Range` header. Other status codes
are unaffected by the header.

Documented deviations from real GCS:

- GCS requires every non-final chunk to be a multiple of 256 KiB; floci-gcp accepts any
  chunk size.
- GCS answers a chunk `POST` that carries no `uploadType` with `405`; floci-gcp accepts
  it, since the `upload_id` alone identifies the session.
- Completed sessions are remembered for the most recent 1024 uploads rather than for a
  week.

## Object Versioning

Enable versioning on a bucket:

```java
storage.update(BucketInfo.newBuilder("my-bucket")
    .setVersioningEnabled(true)
    .build());
```

Each overwrite creates a new object generation. List all versions:

```java
Page<Blob> versions = storage.list("my-bucket",
    Storage.BlobListOption.versions(true));
```

Deleting the live object by name makes it a noncurrent version with `timeDeleted` set, also when
the bucket has a soft delete policy. A delete by generation soft-deletes that generation under a
soft delete policy and removes it otherwise.

## Pre-signed URLs

Generate a pre-signed URL for temporary public access:

```java
URL signedUrl = storage.signUrl(
    BlobInfo.newBuilder("my-bucket", "hello.txt").build(),
    15, TimeUnit.MINUTES,
    Storage.SignUrlOption.withV4Signature());
```

Pre-signed URLs are generated using the `FLOCI_GCP_BASE_URL` as the base.

By default floci-gcp checks only a signed URL's expiry, not its signature. In IAM `enforce`
mode the request is then evaluated as anonymous and needs an `allUsers` grant.

An XML API `PUT` that carries `x-goog-content-length-range: MIN,MAX`, as a signed URL does
to limit an upload, is refused with `400` `EntityTooLarge` or `EntityTooSmall` when its body
is outside the inclusive range, and nothing is stored. A value that is not a pair of
non-negative integers is not enforced.

### Signature verification

With `FLOCI_GCP_SERVICES_GCS_VERIFY_SIGNED_URLS=true`, the XML API also verifies V4 signed URLs
signed by a service account key (`GOOG4-RSA-SHA256`), and refuses them as Cloud Storage does:

| Problem | Response |
|---|---|
| Missing, repeated or malformed signing parameters or headers | `400` `MissingSecurityHeader`, `ExcessHeaderValues`, `InvalidRequest` or `MalformedSecurityHeader` |
| Wrong signature, or an unknown or disabled account | `403` `SignatureDoesNotMatch`, with the `StringToSign` and `CanonicalRequest` floci-gcp computed |
| Dated more than 15 minutes ahead | `403` `AccessDenied` |
| Expired | `400` `ExpiredToken` |

In IAM `enforce` mode a verified URL is evaluated as the service account that signed it. If the
request also carries a Floci-issued credential, that credential is used and the signed URL is
not checked.

Documented deviations from real GCS:

- A URL whose signature leaves the port out of the host is accepted too, because the Node.js
  client signs that way.
- URLs signed with an HMAC key, `X-Amz-*` parameters and V2 signed URLs are not verified. Of
  these, only `X-Goog-*` HMAC URLs have their expiry checked.

## Virtual-Hosted Style URLs

floci-gcp supports virtual-hosted style GCS URLs:

```
http://my-bucket.localhost.floci.io:4588/hello.txt
```

The embedded DNS server resolves `*.localhost.floci.io` to floci-gcp's container IP when running inside Docker, so virtual-hosted URLs work from sidecar containers without extra DNS configuration.

## CORS

As in GCS, the JSON API and the XML API answer cross-origin requests differently.

The JSON API routes (`/storage/v1/...`, `/upload/storage/v1/...`, `/download/storage/v1/...`
and `/batch/storage/v1`) always allow CORS requests and ignore the bucket's `cors`
configuration:

| Request | Response headers |
|---|---|
| Preflight (`OPTIONS` with `Origin` and `Access-Control-Request-Method`) | `200` with `Access-Control-Allow-Origin` set to the request's origin, `Access-Control-Allow-Methods: DELETE, GET, HEAD, PATCH, POST, PUT`, `Access-Control-Allow-Headers` set to the request's `Access-Control-Request-Headers` (omitted when the request sends none) and `Access-Control-Max-Age: 3600` |
| Preflight without `Access-Control-Request-Method` | `404` with `Access-Control-Allow-Credentials: true` |
| Any other request with `Origin` | `Access-Control-Allow-Origin` set to the request's origin and `Access-Control-Allow-Credentials: true` |

The XML API path-style routes (`/{bucket}` and `/{bucket}/{object}`) evaluate the bucket's
`cors` rules. A preflight gets CORS headers only when a rule lists the origin and the
requested method, and a request gets them only when a rule lists its origin and method.
Without a match the response carries no CORS headers.

The JSON API rules follow the
[GCS CORS documentation](https://cloud.google.com/storage/docs/cross-origin). Points it
leaves open are not verified against GCS: whether a JSON API preflight carries
`Access-Control-Allow-Credentials`, the body of the `404` answer to a preflight without a
method, and `Access-Control-Expose-Headers` on JSON API responses, which floci-gcp does
not send. floci-gcp also sends `Vary: Origin` whenever it echoes the request's origin.

## Supported Operations

**Cloud Storage gRPC v2:**

- Buckets: `CreateBucket`, `GetBucket`, `ListBuckets`, `UpdateBucket`, `DeleteBucket`
- Objects: `ComposeObject`, `GetObject`, `ListObjects`, `UpdateObject`, `DeleteObject`,
  `RewriteObject`; object system metadata (`cacheControl`, `contentDisposition`, `contentEncoding`,
  `contentLanguage`, `customTime`, `storageClass`) round-trips with the REST path
- Data path: `ReadObject`, `WriteObject`, `BidiWriteObject`
- Resumable writes: `StartResumableWrite`, `QueryWriteStatus`, `CancelResumableWrite`

`CancelResumableWrite` drops the session and answers an empty response. Later
`WriteObject`, `BidiWriteObject` or `QueryWriteStatus` calls on that `upload_id`, and
a cancel of an unknown or already cancelled `upload_id`, answer `NOT_FOUND`. Unlike a
`DELETE` on a JSON API session URI, a cancel of a finished upload succeeds: the session
is dropped and the object stays. This follows Google's
[storage testbench](https://github.com/googleapis/storage-testbench) and has not been
checked against live GCS.

Bucket responses use `projects/{projectNumber}`, matching the REST bucket's
`projectNumber`. The number is derived from the project ID and is the same one
Resource Manager reports for `GET /v1/projects/{project}`, so each project gets
its own stable number. `ListBuckets` accepts either `projects/{projectId}` or
`projects/{projectNumber}` as the parent (REST `?project=` accepts either too).
The owning project ID is persisted with the bucket (it is not part of the JSON
bucket resource), so listing by project survives a restart. Buckets persisted by
older emulator versions, which did not record it, are assigned to
`floci-gcp.default-project-id` and report that project's number.

The v2 MVP does not implement IAM policy RPCs, retention locking,
move, restore, bidi reads, appendable objects, write handles, or redirection.
Unsupported RPCs return gRPC `UNIMPLEMENTED`.

**Bucket management (REST JSON):**

- `CreateBucket` (names validated against the GCS naming rules; a duplicate reports
  `reason: conflict`) (with `location`, `customPlacementConfig.dataLocations`, `storageClass`, `versioning`,
  `lifecycle`, `cors`, `retentionPolicy`)
- Every bucket resource (REST and gRPC) reports `locationType`: `dual-region` for the predefined
  dual-regions `ASIA1`, `EUR4`, `EUR5`, `EUR7`, `EUR8` and `NAM4` or when `customPlacementConfig` names two data locations,
  `multi-region` for `US`, `EU` and `ASIA`, otherwise `region`. `GET /b/{bucket}/storageLayout`
  reports the same value. `customPlacementConfig` is set at creation and echoed back; like
  `location`, it cannot be changed afterwards
- `GetBucket`
- `ListBuckets` (with `pageToken` pagination)
- `UpdateBucket` / `PatchBucket`. A JSON `PATCH` merges `labels` into the existing labels,
  and a label set to `null` is removed
- `DeleteBucket`
- `GetBucketIamPolicy` / `SetBucketIamPolicy`
- `TestBucketIamPermissions`, `GET /b/{bucket}/iam/testPermissions?permissions=...` (the GCS
  spelling); the Cloud IAM style `POST /b/{bucket}/iam:testPermissions` is also accepted

**Bucket ACLs (REST JSON):**

- `ListBucketAcl` / `CreateBucketAcl`
- `GetBucketAcl` / `UpdateBucketAcl` / `DeleteBucketAcl`
- `ListDefaultObjectAcl` / `CreateDefaultObjectAcl`
- `GetDefaultObjectAcl` / `UpdateDefaultObjectAcl` / `DeleteDefaultObjectAcl`
- A new bucket's default object ACL is `projectPrivate`: `project-owners-<number>` and
  `project-editors-<number>` with `OWNER`, `project-viewers-<number>` with `READER`, each with its
  `projectTeam`. Buckets created before this default existed keep the default object ACL they had

**Project resources (REST JSON):**

- `GetServiceAccount` (`/storage/v1/projects/{project}/serviceAccount`), the principal
  Cloud Storage publishes as; grant it publish rights before wiring notifications. It is
  `service-{projectNumber}@gs-project-accounts.iam.gserviceaccount.com`, the same address
  Service Usage's `generateServiceIdentity` returns for `storage.googleapis.com`, and an
  unknown project number returns 400 with `Unknown project id: {project}` and reason `invalid`
- `hmacKeys` create/list/get/update/delete (`/storage/v1/projects/{project}/hmacKeys`), the
  credentials S3-compatible clients present to GCS; the secret is returned once on create,
  and a key must be INACTIVE before it can be deleted

**Object operations (REST XML + REST JSON):**

- `PutObject` (simple and multipart/resumable upload)
- `GetObject`
- `DeleteObject`
- `ListObjects` (with `pageToken`, `prefix`, `delimiter` pagination, plus `startOffset`,
  `endOffset`, `matchGlob` and `includeTrailingDelimiter` filtering)
- Decompressive transcoding (an object stored with `contentEncoding: gzip` is served
  decompressed to a client that did not send `Accept-Encoding: gzip`, and as stored to one
  that did; `Range` is ignored on a transcoded read)
- `CopyObject` (including `sourceGeneration` to copy or restore a noncurrent version)
- `MoveObject`
- `HeadObject`
- Media reads (`alt=media` downloads, `/download/storage/v1/...`, and XML API GET and HEAD)
  carry the object's system metadata: `ETag`, `Last-Modified` in IMF-fixdate form,
  `x-goog-generation`, `x-goog-metageneration`, `x-goog-storage-class`, `x-goog-hash` and the
  `x-goog-stored-content-*` pair, plus the custom metadata as `x-goog-meta-*`. A client that
  reads an object's update time from the response header rather than the resource body relies
  on `Last-Modified`. `x-goog-hash` is one field per algorithm on the XML API and a single
  comma-separated field on the JSON API, which also omits it from a partial read
- `Content-Length` on a media read is the length of the bytes that read returns: the stored
  size, the range length on a `206`, or the decompressed size when the read is transcoded. HEAD
  reports the same value the matching GET would
- The XML API advertises `Accept-Ranges: bytes` on a media read, except on a transcoded one,
  which GCS does not advertise ranges on. JSON API media responses do not advertise ranges at
  all, as on GCS. A `Range` the emulator cannot make sense of is ignored and the whole object is
  served with a `200`: an unknown unit, an empty or unparseable set, a range whose last byte
  precedes its first, a position beyond the signed 64-bit integer range, and a set of ranges
  that does not walk forward, wherever the unreadable element sits in the set. A set whose every
  range begins after the previous one ends returns `400` `InvalidArgument`. A first byte at or
  past the end, or a suffix length of zero, returns `416` `InvalidRange`
- `PatchObject` (update metadata: `contentType`, `contentDisposition`, `contentEncoding`, `contentLanguage`, `cacheControl`, `customTime`, custom metadata)
- System metadata at upload time (`contentEncoding`, `contentDisposition`, `contentLanguage`,
  `cacheControl`, `customTime`, `storageClass`) in the JSON metadata part of a
  multipart/resumable upload; on the upload URL only `contentEncoding` is honoured, as on GCS
- `customTime` follows the GCS rules: rendered in UTC, never removed once set (a `null`
  patch or an unset gRPC `custom_time` under an explicit mask is a no-op; on `PUT` it is a
  `400`), and a decrease is rejected with `400` / `INVALID_ARGUMENT`
- `objects.update` (JSON `PUT`) replaces the resource: `contentType`, `contentDisposition`,
  `contentEncoding`, `contentLanguage`, `cacheControl` and `metadata` left out of the body are
  cleared, and once the object has a `customTime` the body must carry one that is equal or
  later, or the request fails with `400` / `INVALID_ARGUMENT`. A body-less `PUT` is a `400`.
  `temporaryHold` and `eventBasedHold` left out of the body are kept; that choice is not
  verified against GCS. Each custom `metadata` value on `PUT`, `PATCH` and JSON uploads must be a
  string (or `null`, which removes the key on `PATCH`); a number, boolean, object or array is a
  `400` / `INVALID_ARGUMENT` and leaves the object unchanged. `acl` in the body is not applied on `PUT` or `PATCH` (use the
  `objectAccessControls` endpoints), and object `retention` and `contexts` are not modelled.
  gRPC `UpdateObject` with the mask `*` follows the same rules: unset content fields and
  metadata are cleared, an unset `custom_time` on an object that has one is
  `INVALID_ARGUMENT`, an unset `event_based_hold` is kept, and `temporary_hold` is applied only
  when `true` (proto3 cannot tell unset from `false`; name `temporary_hold` in an explicit mask
  to release it)
- `ComposeObject` (concatenate 1 to 32 source objects; 0 or more than 32 is a 400)
- `RewriteObject` (REST `objects.rewrite` and gRPC `RewriteObject` share the same rewrite
  session: multi-call when the source and destination span storage classes or bucket
  locations: a `maxBytesRewrittenPerCall` / `max_bytes_rewritten_per_call`, which must be a
  multiple of 1 MiB, below the object size returns `done: false` with a `rewriteToken` /
  `rewrite_token` and the client loops until it completes; a same-class, same-location copy
  finishes in one call whatever limit is sent, as in GCS)
- `hmacKeys` are stored through the emulator's storage backend, so they survive restarts in
  persistent mode and are cleared by the reset endpoint
- Soft delete (`softDeletePolicy` on the bucket, `?softDeleted=true` listing, `objects.restore`).
  A bucket created without a policy gets the GCS default of `retentionDurationSeconds: "604800"`
  (7 days), REST and gRPC alike. `0` turns soft delete off, and any other value must fall between
  3 and 90 days, otherwise the request fails with `400` and `reason: invalid`. Without Object
  Versioning, an object replaced by an upload, compose, copy, rewrite or move is soft-deleted, as a
  deleted one is; with versioning it becomes noncurrent. `effectiveTime` is
  set by the server and moves forward when the retention grows. Buckets saved by older emulator
  versions keep the policy they had. `objects.restore` creates a new live generation with
  `metageneration: "1"`, `storageClass: "STANDARD"` and `timeCreated` set to the restore time, publishes `OBJECT_FINALIZE`,
  and leaves the soft-deleted generation listed until it expires. The restored `mediaLink` keeps the
  archived download URL's host and path and names the new generation; `selfLink` is unchanged. A restore over a live object
  is notified as a replace (`overwroteGeneration` / `overwrittenByGeneration`). The
  `ifGenerationMatch`, `ifGenerationNotMatch`, `ifMetagenerationMatch` and
  `ifMetagenerationNotMatch` preconditions apply to the live object, so `ifGenerationMatch=0`
  restores only when nothing is live, and a failed one returns `412 conditionNotMet` without
  changing anything. Restoring a live or noncurrent generation returns `412 objectNotSoftDeleted`,
  and restoring in a bucket whose policy is `0` returns `400 SoftDeletePolicyRequired`.
  `copySourceAcl` is described under Object ACLs. Once its
  `hardDeleteTime` passes, a soft-deleted object leaves the listing and can no longer be restored, and a background sweep frees its bytes
- Bucket soft delete (`buckets.restore`, `softDeleted=true` on `buckets.list` and `buckets.get`).
  Deleting a bucket whose soft delete policy is on, over REST or gRPC, soft-deletes it, still only
  when it holds no live or noncurrent object. It keeps its `generation`, gets a `softDeleteTime` and
  a `hardDeleteTime` no earlier than that of any object in it, and its name is free for a new
  bucket, which sees none of the old bucket's objects, ACLs or IAM policy. `buckets.get` with
  `softDeleted=true` requires `generation`. `buckets.restore` brings back the metadata, ACLs and IAM
  policy under the same `generation`; its objects stay soft-deleted until `objects.restore`. It
  returns `409 conflict` while a live bucket has the name, and `404` for a generation that is not
  soft-deleted. Listing or restoring objects needs the bucket restored first. After its
  `hardDeleteTime`, the sweep deletes the bucket and its objects for good. With a policy of `0`, a
  deleted bucket is gone at once. Notification configs stay with the bucket name, not with the
  generation. The gRPC v2 API has no way to list, read or restore a soft-deleted bucket
- Pre-signed GET/PUT URLs (V4 signature via IAM `SignBlob`)
- Batch requests (`/batch/storage/v1`), including when the container's published port
  differs from its internal one (`docker run -p 9000:4588`)
- Customer-supplied encryption keys (CSEK)

Object names containing `/`, spaces, `+`, or percent-encoded sequences round-trip correctly, the emulator preserves URI-encoded names exactly as real GCS does.

**Pub/Sub notifications (REST JSON):**

- `CreateNotification` / `ListNotifications` / `GetNotification` / `DeleteNotification` (`/storage/v1/b/{bucket}/notificationConfigs`), object changes publish to the configured Pub/Sub topic in the local backend
- Event types: `OBJECT_FINALIZE` (upload, copy, rewrite, compose, restore), `OBJECT_METADATA_UPDATE` (JSON `objects.patch` / `objects.update`, gRPC `UpdateObject`), `OBJECT_DELETE`, and `OBJECT_ARCHIVE` when the bucket has versioning enabled. Replacing an object sends `OBJECT_FINALIZE` with `overwroteGeneration` plus `OBJECT_DELETE` or `OBJECT_ARCHIVE` with `overwrittenByGeneration`
- Every message carries `notificationConfig` (`projects/_/buckets/{bucket}/notificationConfigs/{id}`), `eventType`, `payloadFormat`, `bucketId`, `objectId`, `objectGeneration`, `eventTime` (RFC 3339) and the config's `custom_attributes`

**Object ACLs (REST JSON):**

- `ListObjectAcl` / `CreateObjectAcl`
- `GetObjectAcl` / `UpdateObjectAcl` / `DeleteObjectAcl`
- Each generation has its own ACL. The `generation` parameter selects a noncurrent version (the
  live one by default), and a generation that does not exist is `404`. A noncurrent or
  soft-deleted generation keeps its ACL; it is dropped once the generation is permanently deleted
- Every new object generation (upload, copy, rewrite, compose, move) starts with a copy of the
  bucket's default object ACL. The uploader is not added as `OWNER`, because the emulator has no
  caller identity by default
- `objects.restore` gives the restored object the bucket's default object ACL, or the
  soft-deleted generation's ACL with `copySourceAcl=true`; `copySourceAcl` is ignored on a bucket
  with uniform bucket-level access
- On a bucket with `iamConfiguration.uniformBucketLevelAccess.enabled: true`, every bucket ACL,
  default object ACL and object ACL method returns `400` with reason `badRequest`, and so does an
  `objects.update` or `objects.patch` that carries a non-empty `acl` or a `predefinedAcl`
  parameter (nothing on the object changes). An empty `acl` is accepted. Elsewhere `predefinedAcl`
  is not applied yet

## IAM allow-policy enforcement

Set `FLOCI_GCP_SERVICES_IAM_AUTHORIZATION_MODE=enforce` to evaluate supported
bucket IAM allow policies for REST JSON and XML bucket and object operations.
GCS gRPC v2 remains outside IAM allow-policy enforcement; its existing Credential
Access Boundary checks still apply. The default remains `disabled`, preserving the
emulator's no-auth behavior. See the [IAM service](iam.md) for supported principals,
roles, conditions, bootstrap administration, and intentional exclusions.

**Conditional requests (preconditions):**

- `ifGenerationMatch` / `ifGenerationNotMatch`
- `ifMetagenerationMatch` / `ifMetagenerationNotMatch`
- `ifSourceGenerationMatch` / `ifSourceGenerationNotMatch` for object moves
- `ifSourceMetagenerationMatch` / `ifSourceMetagenerationNotMatch` for object moves
- Returns HTTP 412 on precondition failure
- Enforced atomically on object mutation paths under object locks, with a monotonic generation sequence, concurrent writers with `ifGenerationMatch=0` race safely (exactly one wins)

## XML multipart uploads

Native XML object routes support POST `?uploads`, PUT `?uploadId=...&partNumber=...`,
GET parts, POST completion and DELETE abort. Parts and sessions use StorageFactory
and survive graceful restarts in persistent, hybrid and WAL modes. Incomplete
uploads do not appear in ordinary object inventory.

Bucket GET `?uploads` answers with `ListMultipartUploadsResult` the way GCS does, as
`text/html`: `Bucket`, `KeyMarker`, `UploadIdMarker`, `NextKeyMarker`, then `Prefix` and
`Delimiter` when they were sent, `NextUploadIdMarker`, `MaxUploads`, `IsTruncated`, every
`Upload` entry (`Key`, `UploadId`, `StorageClass`, `Initiated`), every `CommonPrefixes` entry,
and `EncodingType` under `encoding-type=url`. A page holds at most `max-uploads` entries,
uploads and common prefixes together, in key order. The default and the ceiling are 1000.
`max-uploads=0` returns an empty page that is not truncated. A negative, empty or
non-numeric `max-uploads`, an empty `upload-id-marker` and any `encoding-type` other than
the lower-case `url` return HTTP 400 `InvalidArgument`. `key-marker` skips every upload up to
and including that key. With `upload-id-marker` it skips only the uploads of that key up to
that ID. An `upload-id-marker` without a `key-marker` is ignored. `encoding-type=url` encodes
`KeyMarker`, `NextKeyMarker`, `Prefix`, `Delimiter`, every `Key` and every common prefix the
way [object listing](#xml-api-object-listing) does. When a truncated page would end on a
common prefix, GCS answers HTTP 400 `InvalidArgument` without `Details`, and so does the
emulator. An empty `key-marker`, which GCS answers with HTTP 500, is treated as not sent.

Part numbers range from 1 to 10000. Completion validates increasing order, ETags
and the 5 MiB minimum for every non-final part. Retrying a part replaces that part;
a failed completion preserves the session. A part receipt in the completion is accepted
with or without its quotes. A receipt that names a part that was not uploaded, or a
wrong ETag, returns HTTP 404 `NoSuchPart`. The initiation result is sent as `text/html`,
as GCS sends it. The completion result is sent the way GCS
sends it: as `text/html`, with the ETag in the body only, a `Location` that is the XML
URL of the object, and the `x-goog-stored-content-length`, `x-goog-hash`,
`x-goog-generation` and `x-goog-metageneration` headers. Completed objects have CRC32C
and the multipart ETag described under [XML API entity tags](#xml-api-entity-tags),
but no MD5 hash. Customer-supplied encryption, upload preconditions and lifecycle expiry
of incomplete sessions are unsupported. The
emulator buffers parts and completed bytes in memory. Object publication and session
removal are separate checkpoints; crash-atomic completion across those stores is not
guaranteed.

Authentication retains the existing emulator credential acceptance and CAB checks.
In IAM `enforce` mode, every XML multipart request also evaluates its documented
`storage.multipartUploads.*` and object permissions; an upload ID is not an
authenticator. For signed URLs, see [Signature verification](#signature-verification).
The SDK suite uses only synthetic credentials and fixture signing keys.

Multipart object metadata is finalized before storage publication and Pub/Sub or
Eventarc finalization events. The event and stored generation agree on the
ETag, CRC32C, content metadata and absence of MD5. Ordinary uploads continue to
include their MD5. Object publication and multipart-session removal still use
separate checkpoints; crash-atomic multipart completion is not guaranteed.

## XML API entity tags

The XML API writes the `ETag` header of PUT, GET and HEAD, the `ETag` element of
ListObjects and the result of a multipart completion the way GCS does, in quotes.
An object with an MD5 carries that MD5 in hex. A multipart upload carries the MD5
of its part digests, a dash and the part count. A composite object, which has no
MD5, carries a dash followed by its resource etag. The JSON API, including
`alt=media` downloads, keeps the resource `etag` of the object.

## XML API object listing

`GET /{bucket}` answers with `ListBucketResult` the way GCS does. Without `list-type`, or
with any value other than `2`, the result has the version 1 shape: `Name`, `Prefix`, `Marker`,
`NextMarker` when the page is truncated, `MaxKeys` when `max-keys` was sent, `Delimiter`
when `delimiter` was sent, `IsTruncated`, then every `Contents` entry and then every
`CommonPrefixes` entry. `list-type=2` replaces `Marker` and `NextMarker` with `StartAfter`,
`ContinuationToken` and `NextContinuationToken`, and adds `KeyCount`, the number of
`Contents` entries on the page. A `continuation-token` wins over `start-after`. An empty
`start-after` or `continuation-token`, with or without `=`, is echoed as an empty element and
does not move the page. A `marker` with a value sent with `list-type=2` returns HTTP 400
`NotImplemented`, an empty one is ignored. A token the emulator did not issue returns HTTP 400
`InvalidArgument`.

A page holds at most `max-keys` entries, objects and common prefixes together, in name
order. `max-keys=0` returns an empty page that is not truncated. A negative `max-keys` is
ignored, and a value that is not a number returns HTTP 400 `InvalidArgument`. Without
`max-keys` the emulator returns every entry on one page.

Each `Contents` entry carries `Key`, `Generation`, `MetaGeneration`, `LastModified`, `ETag`
and `Size`. `encoding-type=url` URL-encodes `Prefix`, `Marker`, `NextMarker`, `StartAfter`,
`Delimiter`, every `Key` and every common prefix the way GCS does: a space becomes `+`, the
characters `! $ ' ( ) * , ; : @ / ?` stay as they are, and everything else outside letters,
digits, `-`, `.`, `_` and `~` becomes a percent escape. The result then carries
`Encoding-Type` in version 1 and `EncodingType` in version 2. The response carries the bucket
metageneration in `x-goog-metageneration`. The `versions` listing is not supported over XML.

## XML API error responses

Failures from supported XML object transfers, listings, and multipart operations use
`application/xml` with an `Error` root, a machine-readable `Code`, and a `Message`.
This does not depend on the request's `Accept` header. Missing buckets, objects
(including generations), and multipart uploads return distinct `NoSuchBucket`,
`NoSuchKey`, and `NoSuchUpload` codes with HTTP 404. A completion that names an unknown
part or a wrong part ETag returns `NoSuchPart` with HTTP 404. Other multipart receipt
and checksum errors retain their specific codes. Signed URL errors retain their optional
`Details` and `ParameterName` fields.

Anonymous permission denial returns HTTP 403 `AccessDenied`. A denied request
whose credentials resolve as external or unsupported returns HTTP 401
`AuthenticationRequired`. Unknown Floci tokens also return `AuthenticationRequired`;
expired Floci tokens return `InvalidAuthentication` on every retry. HTTP 401 XML
responses include a `WWW-Authenticate: Bearer` challenge. These failures use a
fixed message and a separate `Details` element for the failure explanation.
Valid credentials rejected by IAM or their Credential Access Boundary return
HTTP 403 `AccessDenied`.

The emulator still accepts external credentials when an operation is allowed by
its configured authorization mode and policies. This remains an intentional
emulator behavior, rather than cryptographic validation of external credentials.
Expired Floci credential records are retained until credential state is cleared,
so repeated lookups can distinguish expiry from an unknown token; they never
authorize a request.

Unexpected storage and backend failures return a sanitized HTTP 500
`InternalError`. Their diagnostic exceptions are logged on the server. GCS JSON
and gRPC errors keep their existing contracts.

This mapping covers failures raised while executing the selected XML resource.
Pre-resource routing, filters that abort a request, and response serialization
failures remain separate framework boundaries. Service Usage retains its existing
XML denial response. Exact messages for all upstream failures have not been
validated against live GCS; the status and code mappings follow the
[Cloud Storage XML status reference](https://docs.cloud.google.com/storage/docs/xml-api/reference-status),
and credential distinctions follow the live observations recorded in
[issue #282](https://github.com/floci-io/floci-gcp/issues/282).
