# Control Plane Endpoints

floci-gcp serves a small set of emulator endpoints for test harnesses, health checks and the web
console. Every Floci emulator (AWS, Azure, GCP, OCI) serves the same set under the same `/_floci`
prefix, so one client works against all four. They are not Google APIs.

## Endpoints

| Endpoint | Answers |
|---|---|
| `GET /_floci/health` | `200` JSON once startup loading and seeding complete (`status`: `UP`), or `503` JSON while startup seeding is pending (`STARTING`) or has failed (`DOWN`); also includes `cloud` (`gcp`), `version`, and `services`, an object of every service as `running` or `available` |
| `GET /_floci/info` | `200` JSON: the emulator manifest (see below) |
| `GET /_floci/init` | `200` JSON: init hook state, `{"completed": {"boot", "start", "ready", "shutdown"}, "scripts": {...}}`. `completed.ready` is the readiness signal for hook-aware waits |
| `POST /_floci/state/reset` | `200` `{"status": "OK"}` after wiping all emulator state |
| `GET /_floci/tls-cert` | `200` `application/x-pem-file` with the certificate to trust, or `404` JSON `{"tlsEnabled", "error", "message"}` when TLS is off or the certificate is not ready yet. See [TLS / HTTPS](advanced/tls.md) |
| `GET /_floci/ca.pem` | `200` `text/plain` with the same PEM as `tls-cert`, the trust anchor to add to a client's trust store, or the same `404` JSON when there is no certificate |

An unknown path under `/_floci` answers `404` JSON `{"error": "NotFound", "path": "<path>"}`. It never
reaches Cloud Storage, so a mistyped health check does not turn into a bucket lookup. The control
plane answers on every host, including a Cloud Run invocation host.

### Health

```bash
curl http://localhost:4588/_floci/health
```

```json
{
  "status": "UP",
  "cloud": "gcp",
  "services": {"pubsub": "running", "gcs": "running"},
  "version": "0.12.0"
}
```

Health checks never block on startup. While persisted state is loading or [startup resources](startup.md) are being seeded, `/_floci/health`, `/health` and `/_floci-gcp/health` answer `503` with `"status": "STARTING"`. If startup loading or seeding fails, they answer `503` with `"status": "DOWN"`. Once startup seeding completes, they answer `200` with `"status": "UP"` before `START` and `READY` init hooks run, so hook scripts that probe health do not deadlock. Use `completed.ready` on `/_floci/init` when you also need to wait for `START` and `READY` hooks.

The Docker image's `HEALTHCHECK` probes `/_floci/health`.

### Manifest

`GET /_floci/info` returns the Floci Console Contract v2 manifest, which a web console reads to
describe the emulator it runs against. A reader must ignore keys it does not know.

```json
{
  "manifest_version": 1,
  "console_contract": 2,
  "cloud": "gcp",
  "emulator": "floci-gcp",
  "version": "0.12.0",
  "port": 4588,
  "defaultProject": "floci-local",
  "endpoint": "http://localhost:4588",
  "health_url": "/_floci/health",
  "tls": {"enabled": false},
  "services": {"gcs": "enabled", "pubsub": "enabled"},
  "defaults": {"project_id": "floci-local"},
  "ui": {"enabled": false}
}
```

`services` lists the same services as health, as `enabled` or `disabled`. `port` and
`defaultProject` are the keys this endpoint returned before the manifest; they stay.

## Plumbing routes

floci-gcp's own sidecars call two internal routes under `/_floci/<service>`. They have no Google
API equivalent and are not part of the shared contract:

| Route | Called by |
|---|---|
| `/_floci/bigquery/*` | the DuckDB engine (floci-duck), reading table rows, load files and `INFORMATION_SCHEMA` views |
| `/_floci/gke/token-webhook` | a GKE cluster's k3s API server, for every `TokenReview` |

## Deprecated paths

`/_floci-gcp` is the prefix floci-gcp used before every Floci emulator moved to `/_floci`. Its paths
still answer exactly as before, but they are deprecated and will be removed in a future release,
once the Floci clients (floci-cli, floci-ui and the Testcontainers modules) have moved to `/_floci`.
The first call to each deprecated path logs one warning naming its replacement:

| Path | Use instead |
|---|---|
| `/_floci-gcp/health`, `/info`, `/init`, `/tls-cert`, `/ca.pem`, `/state/reset` | the same endpoint under `/_floci` |
| `/_floci-gcp/bigquery/*` | `/_floci/bigquery/*` |

An unknown path under `/_floci-gcp` also answers the JSON `404`.

`/_floci-gcp/gke/token-webhook` is the exception. Clusters created by earlier floci-gcp releases
carry it in their API server's webhook configuration, so it keeps answering, without a warning,
until a major release. New clusters use `/_floci/gke/token-webhook`.

`GET /health` is not deprecated; it stays as a permanent alias of `GET /_floci/health`.
