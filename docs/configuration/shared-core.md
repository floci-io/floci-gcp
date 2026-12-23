# Shared Core Settings

This emulator uses floci-core 0.4.1. Shared settings live under `floci-gcp.*` and use the same environment-variable prefix as the emulator's other settings.

## Canonical settings

Use these names for new configuration. Defaults below include bundled `application.yml` values, which can override the core mapping defaults. Container images and launch configuration can override them again.

| Property | Environment variable | Default | Purpose |
|---|---|---|---|
| `floci-gcp.storage.mode` | `FLOCI_GCP_STORAGE_MODE` | `memory` | Storage backend: memory, persistent, hybrid or wal. |
| `floci-gcp.storage.persistent-path` | `FLOCI_GCP_STORAGE_PERSISTENT_PATH` | `./data` | Directory for persisted state. |
| `floci-gcp.storage.memory.load-on-start` | `FLOCI_GCP_STORAGE_MEMORY_LOAD_ON_START` | `false` | Load existing JSON seed files when memory stores open; memory writes remain in memory. |
| `floci-gcp.storage.prune-volumes-on-delete` | `FLOCI_GCP_STORAGE_PRUNE_VOLUMES_ON_DELETE` | `false` | Remove named Docker volumes on resource deletion in persistent modes. Memory mode always removes them, regardless of this flag. |
| `floci-gcp.storage.wal.compaction-interval-ms` | `FLOCI_GCP_STORAGE_WAL_COMPACTION_INTERVAL_MS` | `30000` | WAL compaction interval in milliseconds. |
| `floci-gcp.storage.hybrid.flush-interval` | `FLOCI_GCP_STORAGE_HYBRID_FLUSH_INTERVAL` | `PT5S` | Fallback hybrid flush interval for stores without a per-service interval, as a duration. |
| `floci-gcp.docker.host-override` | `FLOCI_GCP_DOCKER_HOST_OVERRIDE` | `(unset)` | Address sidecar containers use to reach the emulator. |
| `floci-gcp.docker.network` | `FLOCI_GCP_DOCKER_NETWORK` | `(unset)` | Docker network used by sidecar containers. |
| `floci-gcp.docker.api-timeout` | `FLOCI_GCP_DOCKER_API_TIMEOUT` | `30s` | Docker API timeout, as a duration. |
| `floci-gcp.tls.enabled` | `FLOCI_GCP_TLS_ENABLED` | `false` | Enable TLS. |
| `floci-gcp.tls.https-port` | `FLOCI_GCP_TLS_HTTPS_PORT` | `443` | Additional HTTPS port; 0 disables it. |
| `floci-gcp.jackson.max-string-length` | `FLOCI_GCP_JACKSON_MAX_STRING_LENGTH` | `100000000` | JSON string-length limit for core-configured request mappers; see scope below. |

## Memory seed files

With `storage.mode=memory`, enable `storage.memory.load-on-start` to read an existing `<name>.json` file once when a store opens. Missing files start empty; unreadable or invalid seeds fail store initialization. Memory changes are not written back, and reset preserves the seed for a fresh process or factory to load again. WAL snapshots and journals are not seed inputs.

## WAL recovery archives

Core 0.4.0 can retain `<name>.wal.recovery-<id>` diagnostic archives while recovering pending removals after a failed WAL append. These files can contain old or deleted data and are not replay inputs. See [WAL recovery archives](storage.md#wal-recovery-archives) for retention and cleanup guidance.

## Jackson string length

Set `FLOCI_GCP_JACKSON_MAX_STRING_LENGTH` before startup to change the JSON string-length limit for the Quarkus-managed request mapper and large-payload mappers that read this setting. Its effective default is `100000000`. The shared core default is `100000000`; Azure's bundled configuration retains `536870912`.

For example, to allow longer JSON strings on those mapper paths:

```sh
export FLOCI_GCP_JACKSON_MAX_STRING_LENGTH=600000000
```

The equivalent application configuration is:

```yaml
floci-gcp:
  jackson:
    max-string-length: 600000000
```

This setting applies to those configured mappers. Ordinary standalone mapper builders retain their own defaults, so it is not an emulator-wide override for every JSON reader. HTTP request-body size limits are configured separately. Increasing it can increase memory use; choose a limit appropriate for the payloads and memory available. Restart the emulator after changing it because request mappers capture constraints when they are constructed.

## Legacy aliases

Existing names below remain accepted. Prefer the canonical names for new deployments. At equal configuration-source priority, the canonical value wins. A higher-priority legacy value, such as an environment variable, can override a lower-priority bundled canonical default.

| Legacy property | Legacy environment variable | Canonical property | Canonical environment variable | Conversion |
|---|---|---|---|---|
| `floci-gcp.services.docker-network` | `FLOCI_GCP_SERVICES_DOCKER_NETWORK` | `floci-gcp.docker.network` | `FLOCI_GCP_DOCKER_NETWORK` | Value unchanged |

Canonical durations accept values such as `5s` or `PT5S`.

The shared settings include storage, Docker, TLS, Jackson and lifecycle groups. Emulator-specific settings remain in this emulator's configuration reference. For every mapped key, declared and bundled defaults, and source locations, see the [shared configuration inventory](https://github.com/floci-io/floci-core/blob/main/contract/config-keys/config-keys.md) and [accepted alias inventory](https://github.com/floci-io/floci-core/blob/main/contract/config-keys/legacy-keys.md).
