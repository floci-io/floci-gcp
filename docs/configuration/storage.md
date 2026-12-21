# Storage Modes

floci-gcp supports four storage backends configurable via `FLOCI_GCP_STORAGE_MODE`.

## Modes

| Mode | Data survives restart | Write performance | Use case |
|---|---|---|---|
| `memory` | No | Fastest | Unit tests, CI pipelines |
| `persistent` | Yes | Synchronous disk write on every change | Development with durable state |
| `hybrid` | Yes | In-memory reads, async flush to disk every 5 seconds | General local development |
| `wal` | Yes | Append-only write-ahead log with compaction | High-write workloads |

## WAL recovery archives

When a checkpoint or background compaction recovers pending removals after a failed WAL append, it can preserve the uncertain journal as a sibling `<name>.wal.recovery-<id>` file. These diagnostic archives are not replay inputs and can contain old or deleted values. Treat them like the original stored data and include them in your retention and secure cleanup procedures.

## Global Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_GCP_STORAGE_MODE` | `memory` | Storage backend (`memory`, `persistent`, `hybrid`, `wal`) |
| `FLOCI_GCP_STORAGE_PERSISTENT_PATH` | `./data` | Base directory for all persistent data |
| `FLOCI_GCP_STORAGE_WAL_COMPACTION_INTERVAL_MS` | `30000` | WAL compaction interval (milliseconds) |

!!! tip "Use `memory` for CI"
    Use **`memory`** for fast CI pipelines. Use **`hybrid`** for local development when you want state preserved across restarts.

!!! warning "One emulator per data directory"
    With any mode other than `memory`, an emulator takes an exclusive lock on `FLOCI_GCP_STORAGE_PERSISTENT_PATH` (the `.floci-gcp.lock` file) at startup. A second emulator pointed at the same directory fails to start with `Persistent storage path '...' is already in use`, instead of silently overwriting the first one's data. Give each instance its own path or volume. The lock is released when the emulator stops, including when it is killed.

## Per-service Overrides

Cloud Bigtable can use its own storage mode and hybrid flush interval, independent of `FLOCI_GCP_STORAGE_MODE`. No other service has an override.

| Variable | Default | Description |
|---|---|---|
| `FLOCI_GCP_STORAGE_SERVICES_BIGTABLE_MODE` | unset (follows `FLOCI_GCP_STORAGE_MODE`) | Storage mode of Bigtable's tables and rows (`memory`, `persistent`, `hybrid`, `wal`) |
| `FLOCI_GCP_STORAGE_SERVICES_BIGTABLE_FLUSH_INTERVAL` | unset (follows `FLOCI_GCP_STORAGE_HYBRID_FLUSH_INTERVAL`, 5 seconds) | How often Bigtable's hybrid stores write their files, as a duration (`PT5S`, `5s`, `500ms`) |

For Bigtable data, prefer `hybrid` or `wal`. `persistent` rewrites the whole store file on every write, which gets slow as tables grow.

## Recommended Profiles

=== "Fast CI"

    All in memory: fastest possible startup and test execution:

    ```bash
    FLOCI_GCP_STORAGE_MODE=memory
    ```

=== "Local development"

    Hybrid: survive restarts without slowing down writes:

    ```bash
    FLOCI_GCP_STORAGE_MODE=hybrid
    FLOCI_GCP_STORAGE_PERSISTENT_PATH=/app/data
    ```

    Docker Compose:

    ```yaml
    volumes:
      - floci-gcp-data:/app/data
    environment:
      FLOCI_GCP_STORAGE_MODE: hybrid
      FLOCI_GCP_STORAGE_PERSISTENT_PATH: /app/data
    ```

=== "Durable development"

    Persistent: every write is immediately on disk:

    ```bash
    FLOCI_GCP_STORAGE_MODE=persistent
    FLOCI_GCP_STORAGE_PERSISTENT_PATH=/app/data
    ```

    Docker Compose:

    ```yaml
    volumes:
      - floci-gcp-data:/app/data
    environment:
      FLOCI_GCP_STORAGE_MODE: persistent
      FLOCI_GCP_STORAGE_PERSISTENT_PATH: /app/data
    ```
