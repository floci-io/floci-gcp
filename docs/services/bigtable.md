# Cloud Bigtable

floci-gcp emulates Cloud Bigtable over gRPC: the data API (`google.bigtable.v2.Bigtable`) and table administration (`google.bigtable.admin.v2.BigtableTableAdmin`), on the shared port `4588`. Unlike the gcloud Bigtable emulator, it can keep tables and rows across restarts.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_GCP_SERVICES_BIGTABLE_ENABLED` | `true` | Enable/disable Cloud Bigtable |
| `FLOCI_GCP_SERVICES_BIGTABLE_GC_SWEEP_INTERVAL_SECONDS` | `60` | How often column-family GC rules are applied to rows nobody writes; `0` disables the sweep |
| `FLOCI_GCP_STORAGE_SERVICES_BIGTABLE_MODE` | unset (follows `FLOCI_GCP_STORAGE_MODE`) | Storage mode of Bigtable's tables and rows |
| `FLOCI_GCP_STORAGE_SERVICES_BIGTABLE_FLUSH_INTERVAL` | unset (follows `FLOCI_GCP_STORAGE_HYBRID_FLUSH_INTERVAL`, 5 seconds) | How often Bigtable's hybrid stores write their files, as a duration (`PT5S`, `5s`, `500ms`) |
| `FLOCI_GCP_MAX_GRPC_MESSAGE_SIZE` | `10485760` | Largest gRPC request message, in bytes, for every service (see [Limits](#limits)) |

### Storage

Bigtable can use its own storage mode, independent of the other services (see [Per-service Overrides](../configuration/storage.md#per-service-overrides)):

- `memory`: nothing survives a restart. The fastest choice for CI.
- `hybrid`: rows live in memory and are written to disk every flush interval. Writes since the last flush are lost if the emulator is killed.
- `wal`: every write is appended to a log before it returns, so nothing acknowledged is lost. Use it when a test or a local application depends on data surviving a crash.
- `persistent` works but rewrites the whole store file on every write, which gets slow as tables grow. Prefer `hybrid` or `wal`.

```bash
FLOCI_GCP_STORAGE_SERVICES_BIGTABLE_MODE=wal
```

Rows are held in memory in every mode, one serialized row per row key, so the heap must fit the data set.

All tables share one rows file. In `hybrid` mode, each flush after a write rewrites the file with the rows of every table. `DropRowRange`, dropping a column family and deleting a table change their rows one at a time; like Bigtable's `DropRowRange`, they are not atomic, so a concurrent read can see some rows already gone. A crash part way through leaves the rest for a repeat of the call (`DropRowRange`, a family drop) or for the cleanup at the next start (a deleted table). `persistent` mode makes each of them one batch instead.

### Limits

floci-gcp accepts gRPC requests of up to 10 MiB by default. Bigtable clients send larger ones: the Java client batches bulk writes up to 20 MB, and Bigtable accepts cells of up to 100 MB. Raise the limit when a test writes large cells or large batches; a request over it fails with `RESOURCE_EXHAUSTED` before it reaches Bigtable:

```bash
FLOCI_GCP_MAX_GRPC_MESSAGE_SIZE=268435456
```

256 MiB covers one mutation of Bigtable's largest size, 200 MB, and is the limit Google's Bigtable emulator (`gcloud beta emulators bigtable`) sets for requests and responses.

floci-gcp applies Bigtable's limits on cells and rows, with Bigtable's status codes and messages:

- A `SetCell` value over 100 MiB fails the request with `INVALID_ARGUMENT`. A `ReadModifyWriteRow` append that would grow a cell past 100 MiB fails with `FAILED_PRECONDITION`.
- Writes do not limit the size of a row. A read fails with `FAILED_PRECONDITION` when the cells it returns for one row pass 256 MiB, with or without a filter, so a filter that strips values or picks fewer columns or versions can still read such a row. floci-gcp counts a family, qualifier and value plus 64 bytes per cell, and its message gives that count rounded to the nearest MiB, as Bigtable's message rounds its own count. The error ends the read: the client gets the rows of the responses sent before it, not the rows of the response being filled. Like Bigtable, floci-gcp sends a response once its chunks take 64 KiB, so a response ends with the row that passes that size.

## Emulator Variable

```bash
export BIGTABLE_EMULATOR_HOST=localhost:4588
```

Bigtable clients and `cbt` use this variable to connect to floci-gcp without TLS or credentials. Instances are implicit: any `projects/{project}/instances/{instance}` works without creating it first.

## Quick Start

=== "Java"

    ```java
    BigtableTableAdminClient admin = BigtableTableAdminClient.create(
        BigtableTableAdminSettings.newBuilderForEmulator("localhost", 4588)
            .setProjectId("floci-local").setInstanceId("local-instance").build());
    BigtableDataClient data = BigtableDataClient.create(
        BigtableDataSettings.newBuilderForEmulator("localhost", 4588)
            .setProjectId("floci-local").setInstanceId("local-instance").build());

    admin.createTable(CreateTableRequest.of("events")
        .addFamily("cf", GCRules.GCRULES.maxVersions(1)));

    data.mutateRow(RowMutation.create(TableId.of("events"), "user#1")
        .setCell("cf", "name", "Ada"));

    Row row = data.readRow(TableId.of("events"), "user#1");
    System.out.println(row.getCells("cf", "name").get(0).getValue().toStringUtf8());
    ```

=== "Python"

    ```python
    import os
    from google.cloud import bigtable
    from google.cloud.bigtable import column_family

    os.environ["BIGTABLE_EMULATOR_HOST"] = "localhost:4588"

    client = bigtable.Client(project="floci-local", admin=True)
    table = client.instance("local-instance").table("events")
    table.create(column_families={"cf": column_family.MaxVersionsGCRule(1)})

    row = table.direct_row(b"user#1")
    row.set_cell("cf", b"name", b"Ada")
    row.commit()

    print(table.read_row(b"user#1").cells["cf"][b"name"][0].value)
    ```

=== "cbt"

    ```bash
    export BIGTABLE_EMULATOR_HOST=localhost:4588
    cbt -project floci-local -instance local-instance createtable events
    cbt -project floci-local -instance local-instance createfamily events cf
    cbt -project floci-local -instance local-instance set events user#1 cf:name=Ada
    cbt -project floci-local -instance local-instance read events
    ```

## Supported Operations

### Data API

| RPC | Notes |
|---|---|
| `MutateRow`, `MutateRows` | Each row's mutations apply atomically, including `AddToCell` and `MergeToCell` on [aggregate families](#aggregate-column-families); `MutateRows` reports a status per entry. As on Bigtable, a malformed entry (no mutations, a bad row key or timestamp, a cell value over 100 MiB) fails the whole request, and a family the table lacks fails every entry. Timestamps the client library generates are truncated to the table's granularity; explicit ones must match it |
| `ReadRows` | Row keys and ranges, row limits, reverse scans, request stats, `last_scanned_row_key`, values over 1 MiB split across chunks, flow control. Requests are limited to 512 KiB, like Bigtable's, and a row whose cells pass 256 MiB fails the read (see [Limits](#limits)) |
| `CheckAndMutateRow` | Predicate filter and mutations run atomically on the row. The mutations of both branches are checked before the predicate runs, so a `SetCell` value over 100 MiB fails the request even in the branch not taken, as on Bigtable |
| `ReadModifyWriteRow` | Append and 64-bit big-endian increment rules; an empty value increments from 0. An append that would grow a cell past 100 MiB fails with `FAILED_PRECONDITION`, as on Bigtable. Aggregate families are refused |
| `SampleRowKeys` | Initial split keys plus a key about every 64 MiB |
| `PingAndWarm` | |

All row filter types are supported, including chains, interleaves, conditions, sinks, labels and the value bitmask filter. Regular expressions use RE2 syntax and match bytes, like Bigtable. The 256 MiB row read limit (see [Limits](#limits)) applies to the cells the filter returns. Interleaves and sinks copy cells, so a filter that holds more than 4194304 cells of one row while it runs fails with `FAILED_PRECONDITION` too; that bound is floci-gcp's own.

Clients that set the `last_scanned_row_responses` feature flag get a `last_scanned_row_key` after rows the filter drops: every 1000 such rows, and when they end the stream. The proto makes this response optional, and a live instance did not send one when this was checked.

Every data RPC except `PingAndWarm` also accepts an `authorized_view_name` instead of a `table_name`. See [Authorized Views](#authorized-views).

### Table Admin API

| RPC | Notes |
|---|---|
| `CreateTable`, `GetTable`, `ListTables`, `DeleteTable` | Column families, aggregate value types, GC rules, initial splits, timestamp granularity, deletion protection. A table with a change stream config cannot be deleted |
| `UpdateTable` | Deletion protection, change stream config, row key schema, automated backup policy; returns a completed operation. As `table.proto` documents, a backup policy needs a retention period, cannot keep backups hot for longer than that or on a table with tiered storage, cannot be disabled, and names its locations as zones, `projects/{project}/locations/{zone}`. A row key schema can be added or removed but not changed; its fields need a name that is not a column family, `_key` or `_timestamp`, and a bytes, string, int64 or timestamp type |
| `ModifyColumnFamilies` | Create, update and drop families, all or none; dropping a family deletes its cells |
| `DropRowRange` | By row key prefix or the whole table |
| `GenerateConsistencyToken`, `CheckConsistency` | Always consistent: floci runs a single cluster per instance |
| `CreateAuthorizedView`, `GetAuthorizedView`, `ListAuthorizedViews`, `UpdateAuthorizedView`, `DeleteAuthorizedView` | Subset views; create and update return completed operations. Etags, update masks and deletion protection |
| `GetIamPolicy`, `SetIamPolicy`, `TestIamPermissions` | Table and authorized view policies. `allUsers` and `allAuthenticatedUsers` cannot be granted. `TestIamPermissions` accepts the permissions that Bigtable accepts on the resource and, like Bigtable, does not check that it exists. On a table these are its own permissions, except `bigtable.tables.create`, `list` and `undelete`, and those of its authorized views; on a view, its own except `bigtable.authorizedViews.create` and `list`. It rejects the schema bundle permissions that Bigtable also accepts on a table |

### Authorized Views

A subset view lets through the rows starting with one of its row prefixes and, in those rows, the columns of its family subsets' qualifiers and qualifier prefixes. Through a view:

- Reads return only rows inside the row prefixes, without the cells of columns outside the view. A row with no cell in the view is not returned, counted in request stats or reported as `last_scanned_row_key`. Row filters and `CheckAndMutateRow` predicates see only the view's cells.
- `MutateRow`, `CheckAndMutateRow` and `ReadModifyWriteRow` fail with `PERMISSION_DENIED`, changing nothing, when the row or a column is outside the view. `CheckAndMutateRow` checks the mutations of both branches, whichever the predicate picks. `MutateRows` reports such an entry with its own `PERMISSION_DENIED` status.
- `DeleteFromRow` is always denied, and `DeleteFromFamily` needs the whole family in the view, through the empty qualifier prefix.
- `SampleRowKeys` answers, for each row prefix range, the split keys inside it and the range's end, so a view without row prefixes answers no samples. Adjacent ranges, like those of the prefixes `user1` and `user2`, count as one; what Bigtable answers for them has not been checked. It ignores `row_range`, like Bigtable. Offsets and sample keys count only the cells in the view.
- `DropRowRange` is not available: it takes a table name only.

Bigtable's limits on views apply: at most 10 qualifiers and qualifier prefixes in all, no row prefix that starts with another (floci-gcp's error lists at most 100 such pairs), every family a view names must exist (`INVALID_ARGUMENT` "Column family doesn't exist", also with `ignore_warnings`), an update that may narrow the view needs `ignore_warnings`, and a family a view names cannot be dropped.

`GetAuthorizedView` without a `view` returns the full view; `ListAuthorizedViews` returns names only unless asked for more. A protected view cannot be deleted, and neither can its table. Deleting a table deletes its views.

### Aggregate Column Families

A column family created with an Int64 `Sum`, `Min` or `Max` `value_type` holds aggregate cells. The input type must be Int64 with big-endian bytes encoding, as the Java and Go clients send it, and `GetTable` reports it as the `state_type` too. HyperLogLog++ unique counts (`HllppUniqueCount`) of Int64 inputs answer `UNIMPLEMENTED`, and so do non-aggregate value types. No family's `value_type` can change, and a family cannot gain one (`INVALID_ARGUMENT`, "Immutable fields 'value_type.aggregate_type,sql_type' cannot be updated.").

- `AddToCell` takes an `int_value`, and `MergeToCell` an 8-byte big-endian state as `bytes_value`. Bigtable refuses a state as `raw_value`, which the Java client's `mergeToCell` sends before `google-cloud-bigtable` 2.91.0. An `AddToCell` without a value adds 0; a `MergeToCell` without one, or with an empty `bytes_value`, changes nothing. An input may declare its `type` only as Int64 for `AddToCell` and as Bytes for `MergeToCell`.
- Both name the column by a `raw_value` and the cell by an explicit `raw_timestamp_micros`, neither with a `type`. The timestamp must match the table's granularity.
- An input combines with the cell at the same timestamp, or creates it. Cells at different timestamps stay separate: reads return each one, as 8 big-endian bytes, and GC rules apply to them like to any other cell.
- `SetCell` on an aggregate family, `AddToCell` or `MergeToCell` on any other family, and a `ReadModifyWriteRow` rule on an aggregate family fail with `INVALID_ARGUMENT` "Column family type mismatch".

The status codes and messages were compared with a live instance. floci-gcp leaves out the outer part of some of Bigtable's nested messages, such as "Error in field 'Mutation list' : Error in element #0 : ".

### Garbage Collection

Column-family GC rules (`max_num_versions`, `max_age`, unions and intersections) are applied to a row on every write, and by a background sweep at startup and every `FLOCI_GCP_SERVICES_BIGTABLE_GC_SWEEP_INTERVAL_SECONDS`. The sweep only visits a table when its rules changed since the last sweep or when one of its cells can have passed `max_age`, so a sweep with nothing due costs next to nothing.

Like on Bigtable, a read may still return a cell that a rule selects until a write or the sweep collects it. Reads never apply GC rules; to hide such cells, use a timestamp range filter for `max_age` and a cells per column limit filter for `max_num_versions`.

Unlike Bigtable, whose GC runs some time later, a write applies the rules of the row's families at once: cells written already past `max_age`, or beyond `max_num_versions`, are never readable.

## IAM Enforcement

With `floci-gcp.services.iam.authorization-mode=enforce`, gRPC calls made with an emulator-issued service-account credential are checked against the policies of the authorized view, the table and the project. Calls without a credential, or with an external one, are not checked, as on the other enforcing services. See [IAM enforcement](iam.md#opt-in-enforcement). The permissions are those Google's audit logging pages give each method ([admin](https://docs.cloud.google.com/bigtable/docs/audit-logging-bigtableadmin), [data](https://docs.cloud.google.com/bigtable/docs/audit-logging)).

| RPC | Permission | Checked on |
|---|---|---|
| `CreateTable` | `bigtable.tables.create` | Instance |
| `ListTables` | `bigtable.tables.list` | Instance |
| `GetTable` | `bigtable.tables.get` | Table |
| `UpdateTable`, `ModifyColumnFamilies` | `bigtable.tables.update` | Table |
| `DeleteTable` | `bigtable.tables.delete` | Table |
| `DropRowRange`, `MutateRow`, `MutateRows` | `bigtable.tables.mutateRows` | Table |
| `ReadRows` | `bigtable.tables.readRows` | Table |
| `SampleRowKeys` | `bigtable.tables.sampleRowKeys` | Table |
| `CheckAndMutateRow`, `ReadModifyWriteRow` | `bigtable.tables.readRows` and `bigtable.tables.mutateRows` | Table |
| `GenerateConsistencyToken` | `bigtable.tables.generateConsistencyToken` | Table |
| `CheckConsistency` | `bigtable.tables.checkConsistency` | Table |
| `GetIamPolicy` | `bigtable.tables.getIamPolicy` | Table |
| `SetIamPolicy` | `bigtable.tables.setIamPolicy` | Table |
| `PingAndWarm` | `bigtable.instances.ping` | Instance |
| `TestIamPermissions` | none | Table or authorized view |
| `CreateAuthorizedView` | `bigtable.authorizedViews.create`, `bigtable.tables.readRows` and `bigtable.tables.mutateRows` | Table |
| `ListAuthorizedViews` | `bigtable.authorizedViews.list` | Table |
| `GetAuthorizedView` | `bigtable.authorizedViews.get` | Authorized view |
| `UpdateAuthorizedView` | `bigtable.authorizedViews.update` | Authorized view |
| `DeleteAuthorizedView` | `bigtable.authorizedViews.delete` | Authorized view |
| `MutateRow`, `MutateRows` through a view | `bigtable.authorizedViews.mutateRows` | Authorized view |
| `ReadRows` through a view | `bigtable.authorizedViews.readRows` | Authorized view |
| `SampleRowKeys` through a view | `bigtable.authorizedViews.sampleRowKeys` | Authorized view |
| `CheckAndMutateRow`, `ReadModifyWriteRow` through a view | `bigtable.authorizedViews.readRows` and `bigtable.authorizedViews.mutateRows` | Authorized view |
| `GetIamPolicy`, `SetIamPolicy` on a view | `bigtable.authorizedViews.getIamPolicy`, `bigtable.authorizedViews.setIamPolicy` | Authorized view |

`roles/bigtable.admin`, `editor`, `user`, `reader` and `viewer`, and the basic roles `owner`, `editor` and `viewer`, grant the permissions above that Bigtable gives them. Unlike `roles/bigtable.viewer`, `roles/viewer` can read rows.

Instances are implicit and have no policy of their own: a check on an instance, and the policy a table inherits, come from the project. An authorized view inherits its table's policy; a grant on a view reaches neither its table nor its sibling views. IAM conditions see the service `bigtableadmin.googleapis.com`, the types `bigtableadmin.googleapis.com/Instance`, `bigtableadmin.googleapis.com/Table` and `bigtableadmin.googleapis.com/AuthorizedView`, and names `projects/{project}/instances/{instance}`, `projects/{project}/instances/{instance}/tables/{table}` and `projects/{project}/instances/{instance}/tables/{table}/authorizedViews/{view}`. Deleting a table deletes its policy and its views' policies; deleting a view deletes its policy.

## Compared With the gcloud Emulator

The gcloud Bigtable emulator (`gcloud beta emulators bigtable start`, the Go `bttest` package) is Google's own in-memory emulator. This comparison is against the version in Cloud SDK 596.0.2, probed over raw gRPC with the same requests sent to floci-gcp. Where the two differ, the reference is the Bigtable protos and, where it was checked, a live Bigtable instance. Later emulator versions may behave differently.

| Area | gcloud emulator 596.0.2 | floci-gcp |
|---|---|---|
| Persistence | In memory only | In memory, or kept across restarts with the `persistent`, `hybrid` and `wal` storage modes |
| Authorized views | Admin RPCs answer `UNIMPLEMENTED`; data RPCs ignore `authorized_view_name`, so a request naming only a view fails with `NOT_FOUND` | Admin RPCs, and data RPCs limited to the view's rows and columns |
| IAM | `UNIMPLEMENTED` | Table and view policies, opt-in enforcement |
| Atomicity | `MutateRow`, each `MutateRows` entry, `CheckAndMutateRow`, `ReadModifyWriteRow` and `ModifyColumnFamilies` can be partly applied when they fail | Validated before anything is applied, so a rejected request changes nothing (a family drop that crashes part way finishes when repeated, see [Storage](#storage)) |
| Status codes | Many errors are `UNKNOWN`; `MutateRows` reports failed entries as `INTERNAL` | A specific code, the entry's own in `MutateRows` |
| Validation | Accepts invalid table IDs and family names, empty modifications, an empty `row_key_prefix`, `ReadModifyWriteRow` without rules and `CheckAndMutateRow` without mutations | Rejects them with `INVALID_ARGUMENT` |
| Row filters | Ignores `sink`; accepts a sink in a condition and two labels in one chain; passes all cells for filter types it does not know; `cells_per_row_limit` and `cells_per_row_offset` can pick different cells across families from run to run | All filter types, deterministic cell order, the proto's restrictions enforced |
| GC rules | Applied by a background loop that starts with the first `ModifyColumnFamilies` call; intersections are not supported | Applied on every write and by a background sweep, including intersections |
| Table admin | Ignores `view`; `ListTables` has no paging and no stable order; one fixed operation name | Views honored, sorted pages, unique operation names |
| `SampleRowKeys` | Random samples, split keys ignored | Split keys, then a key about every 64 MiB |
| Int64 aggregates | `Sum` adds its inputs; `Min` and `Max` keep the last input ([google-cloud-go#21158](https://github.com/googleapis/google-cloud-go/issues/21158)). `SetCell` is accepted on aggregate families. In a `Sum` family, a write into a cell at the same timestamp stops the emulator process when the cell's value or the new value is shorter than 8 bytes, as after a short `SetCell` or `MergeToCell` ([google-cloud-go#21157](https://github.com/googleapis/google-cloud-go/issues/21157)); an 8-byte `SetCell` there is added to the cell | `Sum`, `Min` and `Max`, with the status codes of a live instance: `SetCell` on aggregate families, states that are not 8 bytes long and other malformed inputs fail with `INVALID_ARGUMENT`; merging `NULL` changes nothing |
| HyperLogLog++ aggregates | Families accepted; `AddToCell` takes only `int_value` inputs (others fail with `UNKNOWN`), and cells keep the last input instead of an HLL sketch ([google-cloud-go#21158](https://github.com/googleapis/google-cloud-go/issues/21158)) | `UNIMPLEMENTED` |

Where the gcloud emulator fits better:

- It is Google's own and ships with gcloud.
- Go tests can run it in process through `bttest`, without a container or a port.
- It is a single small binary, dedicated to Bigtable.
- Its gRPC message limit is 256 MiB as it ships. floci-gcp defaults to 10 MiB, so large cells and bulk writes need `FLOCI_GCP_MAX_GRPC_MESSAGE_SIZE` raised (see [Limits](#limits)).
- It accepts more. Tests written against it may fail on floci-gcp, which follows the protos more strictly.

Neither has the instance admin API, backups, change streams, `ExecuteQuery` or the session RPCs.

## Not Supported

- The instance admin API (`BigtableInstanceAdmin`): instances, clusters and app profiles.
- The REST admin API (`bigtableadmin.googleapis.com/v2`): floci-gcp serves Bigtable over gRPC only. Terraform's `google_bigtable_table_iam_*` resources call the REST API and do not work; `google_bigtable_table` and `google_bigtable_authorized_view` use gRPC but are not covered by the compatibility suites. gcloud's Bigtable admin commands use REST too and are not expected to work.
- Backups, snapshots, materialized views, schema bundles and table undelete.
- `OpenAuthorizedView` and the other session RPCs.
- HyperLogLog++ aggregate families, change streams and `ExecuteQuery` (SQL).
- Instance policies, and IAM policies on backups.
- The shared `google.iam.v1.IAMPolicy` gRPC mixin for Bigtable resources, which Bigtable does not have. With enforcement on, the mixin refuses table and view names. With enforcement off it accepts them like any other resource name, without the `allUsers` and `allAuthenticatedUsers` check; use the policy methods of `BigtableTableAdmin` instead.
