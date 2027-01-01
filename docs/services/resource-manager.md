# Resource Manager

floci-gcp emulates the Cloud Resource Manager v1 projects API
(`cloudresourcemanager.googleapis.com/v1`) over REST JSON. This is the API the Terraform
`google_project` resource and the `google_projects` and `google_project_ancestry` data
sources use, and the one IaC providers call to look up a project before they manage
project-scoped resources.

Projects live in a shared project registry. It maps project IDs to project numbers,
records name, labels, parent, lifecycle state and billing account, and persists with the configured storage
mode.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_GCP_SERVICES_RESOURCEMANAGER_ENABLED` | `true` | Enable/disable the Resource Manager API |
| `FLOCI_GCP_PROJECTS_STRICT` | `false` | Only known projects exist (see [Strict mode](#strict-mode)) |

## Endpoints

| Method | Path | Notes |
|---|---|---|
| `POST` | `/v1/projects` | Create. Returns an Operation that is already `done` |
| `GET` | `/v1/projects/{projectIdOrNumber}` | Get by project ID or project number |
| `PUT` | `/v1/projects/{projectId}` | Update `name`, `labels` and `parent` |
| `DELETE` | `/v1/projects/{projectId}` | Moves the project to `DELETE_REQUESTED` |
| `POST` | `/v1/projects/{projectId}:undelete` | Moves it back to `ACTIVE` |
| `GET` | `/v1/projects?filter=&pageSize=&pageToken=` | List |
| `POST` | `/v1/projects/{projectId}:getAncestry` | The project, then its parent if set |
| `GET` | `/v1/operations/cp.{id}` | Project-creation operation |
| `POST` | `/v1/projects/{projectId}:getIamPolicy` | Project IAM policy |
| `POST` | `/v1/projects/{projectId}:setIamPolicy` | |
| `POST` | `/v1/projects/{projectId}:testIamPermissions` | |
| `POST` | `/v1/projects/{projectId}:setOrgPolicy` | Stores an organization policy (see [Project organization policies](#project-organization-policies)) |
| `POST` | `/v1/projects/{projectId}:getOrgPolicy` | |
| `POST` | `/v1/projects/{projectId}:listOrgPolicies` | |
| `POST` | `/v1/projects/{projectId}:clearOrgPolicy` | |

### Create

`projectId` must be 6 to 30 lowercase letters, digits or hyphens, start with a letter and
not end with a hyphen. When `name` is set it must be 4 to 30 letters, digits, hyphens,
quotes, spaces or exclamation points. `parent` must be `{"type": "organization" | "folder",
"id": "..."}`. Creating an ID that was already created returns `409 ALREADY_EXISTS`.

The response is an Operation named `operations/cp.{projectNumber}` with `done: true`. Its
`metadata` is a `ProjectCreationStatus` (`gettable`, `ready`) and its `response` is the
Project, both carrying the `@type` URLs the Google clients expect.

### Lifecycle

`DELETE` only marks the project `DELETE_REQUESTED`. The project stays visible to get and
list, updates fail with `FAILED_PRECONDITION`, and `:undelete` restores it. The emulator
never purges it.

### List filter

The filter follows the v1 syntax. It takes space-separated `field:value` terms that are
OR'd together and matched case-insensitively. `*` is a wildcard, so `name:how*` is a prefix
match and `labels.color:*` matches any project with that label. The supported fields are
`name`, `id`, `labels.<key>`, `parent.type`, `parent.id` and `lifecycleState`. Any other
field returns `400 INVALID_ARGUMENT`.

## Project IAM policy

`setIamPolicy` applies the request's `updateMask` (REST `updateMask`, a comma-separated string; gRPC
`update_mask` on the shared IAM policy mixin). Without one it uses the API's default, `bindings, etag`
([projects.setIamPolicy](https://docs.cloud.google.com/resource-manager/reference/rest/v1/projects/setIamPolicy)):
the bindings are replaced and anything else the policy holds is kept. Mask paths are `version`,
`bindings`, `etag` and `auditConfigs` (`audit_configs` over gRPC); any other path fails with
`INVALID_ARGUMENT`, as [AIP-161](https://google.aip.dev/161) asks of writes.

The policy's `auditConfigs` (`service`, `auditLogConfigs` with `logType` and `exemptedMembers`) is stored
and returned by `getIamPolicy` on projects, and on folders, organizations and billing accounts through the
mixin. It changes only when `auditConfigs` is in the mask; "If you remove the auditConfigs section entirely
from your new policy, then setIamPolicy doesn't change the existing Data Access audit logs configuration"
([Enable Data Access audit logs](https://docs.cloud.google.com/logging/docs/audit/configure-data-access)).
An `auditConfigs` entry with an unknown field or log type fails with `INVALID_ARGUMENT`. Policies of other
resources (service accounts, topics, buckets) keep no `auditConfigs`. The configuration is stored only:
the emulator writes no Data Access audit logs.

## Project organization policies

`setOrgPolicy`, `getOrgPolicy`, `listOrgPolicies` and `clearOrgPolicy` are the methods the Terraform
`google_project_organization_policy` resource calls. A project holds one policy per constraint, stored as sent
(`booleanPolicy`, `listPolicy` or `restoreDefault`) and persisted with the configured storage mode.

- `setOrgPolicy` takes `{"policy": {...}}`, needs `policy.constraint`, and returns the policy with a server-set
  `etag` and `updateTime`. A write replaces the earlier policy for that constraint. A supplied
  `policy.etag` must be the stored policy's, otherwise the call fails with `409 ABORTED`; without one the write is
  unconditional. `clearOrgPolicy` compares its `etag` the same way. An `etag` that is not base64 returns
  `400 INVALID_ARGUMENT`.
- `getOrgPolicy` takes `{"constraint": "..."}`. A constraint with no policy set returns `200` with only the
  constraint and the fixed `etag` `BwVUSr8Q7Ng=`, as GCP does. Sending that `etag` to `setOrgPolicy` writes the
  policy only if none has been set in the meantime.
- `listOrgPolicies` returns the project's policies ordered by constraint, and no `policies` field when there are none.
  `pageSize` and `pageToken` are ignored, as the API documents.
- `clearOrgPolicy` takes `{"constraint": "..."}` and returns an empty object, also for a constraint with no policy.
- A constraint name must have the form `constraints/[service].[name]`, for example
  `constraints/compute.disableSerialPortAccess` or `constraints/custom.myRule`. Any other name, or none, returns
  `400 INVALID_ARGUMENT` with the reason `INVALID_CONSTRAINT_NAME`. Version 0.17.0 stored other names too, so
  `clearOrgPolicy` still removes a policy that is already stored under one.
- `setOrgPolicy` also returns `400 INVALID_ARGUMENT` for a policy that does not match the
  [`Policy`](https://docs.cloud.google.com/resource-manager/reference/rest/v1/Policy) shape: exactly one of
  `booleanPolicy`, `listPolicy` and `restoreDefault`, no undefined field, and no listed values beside an
  `allValues` of `ALLOW` or `DENY`.

Policies are stored only. Constraints are not enforced, the constraint name is not checked against the catalog of
available constraints, and `getEffectiveOrgPolicy` and `listAvailableOrgPolicyConstraints` are not implemented.
Folder and organization policies are not modelled. With [IAM enforcement](#iam-enforcement), `getOrgPolicy`
and `listOrgPolicies` check `orgpolicy.policy.get` and `setOrgPolicy` and `clearOrgPolicy` check
`orgpolicy.policy.set`, the permissions the API reference documents.

## Projects you never created

By default, every project ID that appears in a request is registered as an `ACTIVE`
project on first use. This covers Resource Manager calls and any REST request that names a
project in its path, `project` query parameter or `x-goog-request-params` header. These
projects report the same values as before the registry existed: `name` equals the ID, the
project number is stable, and `createTime` is a fixed per-project timestamp. You can still
`POST /v1/projects` an ID that was only used implicitly; the create adopts it and keeps its
project number.

A project number resolves to the project it belongs to on Resource Manager. On REST requests to
other services, a known project's number in the path is replaced by its ID before the request is
routed, and the request's project context maps it too, so every service sees the same data under
either form and responses name the project by ID. The default project's number always resolves. A number that
belongs to no known project returns `403 PERMISSION_DENIED` with `The caller does not have
permission`, which is how GCP answers for a project you cannot see.

## Strict mode

With `FLOCI_GCP_PROJECTS_STRICT=true`, only the default project
(`FLOCI_GCP_DEFAULT_PROJECT_ID`) and projects created through `POST /v1/projects` exist. A
REST request for any other project, whether it is a Resource Manager call, a project IAM
policy call or a request to another service, returns:

```json
{"error": {"code": 403, "message": "The caller does not have permission", "status": "PERMISSION_DENIED"}}
```

The wildcard projects `-` and `_` are never checked.

## IAM enforcement

Set `FLOCI_GCP_SERVICES_IAM_AUTHORIZATION_MODE=enforce` to enforce project metadata
reads and policy reads/writes for Floci-issued service-account tokens.
`testIamPermissions` evaluates the caller. Project policies also use the shared
IAM gRPC mixin. Project metadata has no gRPC endpoint.

Update, delete and undelete check `resourcemanager.projects.update`, `.delete` and
`.undelete`. `roles/owner` holds all three, `roles/editor` and
`roles/resourcemanager.projectMover` hold update, and `roles/resourcemanager.projectDeleter`
holds delete. The organization policy read methods are granted by `roles/orgpolicy.policyViewer`,
`roles/orgpolicy.policyAdmin`, and the basic roles `roles/viewer`, `roles/editor` and `roles/owner`.
`setOrgPolicy` is granted only by `roles/orgpolicy.policyAdmin`.

Service adapters can use the shared framework to inherit project policies.
Pub/Sub resources, Cloud Run services, and Secret Manager secrets and versions
inherit applicable project bindings.

Default `disabled` mode stores policies without restricting requests. Anonymous
and external credentials bypass Resource Manager IAM in both modes. Project grants
can authorize supported GCS, Pub/Sub, Cloud Run, Secret Manager, and IAM operations
through inheritance. They do not enforce permissions on unsupported services.
A known project's number and its ID share one project policy: `GET /v1/projects/{number}`
is authorized by the grants on `projects/{id}`. Organization and folder inheritance are not
implemented.
A project whose recorded parent is an organization can use that organization's
[custom roles](iam.md#custom-roles).
See [IAM enforcement and limitations](iam.md#opt-in-enforcement).

## Scope and deviations

- Strict mode applies to REST and gRPC requests. A number maps to its ID as the project of the
  request on both. Over gRPC the resource names in the request are mapped too (see
  [Multi-project](../configuration/multi-project.md#project-ids-and-project-numbers) for which fields), so
  `projects/{number}/...` and `projects/{id}/...` address the same data; over REST, services that
  key on the resource name in the path still keep them apart. See
  [Multi-project: known gaps](../configuration/multi-project.md#known-gaps).
- Deleted projects are never purged, so a deleted project ID cannot be reused, just as in
  GCP.
- A deleted project keeps its organization policies.
- `getAncestry` returns the project and its direct parent only. Folders and organizations
  are not modelled, so the chain above the parent is unknown.
- The creation operation is rebuilt from the current project each time it is read, so it
  reflects later updates.
- Resource Manager v3, folders, organizations, tags and org policies are not implemented.

## Quick Start

=== "Terraform"

    ```hcl
    provider "google" {
      resource_manager_custom_endpoint = "http://localhost:4588/v1/"
      cloud_billing_custom_endpoint    = "http://localhost:4588/v1/"
    }

    resource "google_project" "app" {
      project_id      = "my-app-project"
      name            = "My App Project"
      deletion_policy = "DELETE"
      labels          = { env = "dev" }
    }
    ```

    `google_project` reads the project's billing info on every refresh, so the provider also
    needs the [Cloud Billing](cloud-billing.md) endpoint. Export a fake token first:
    `export GOOGLE_OAUTH_ACCESS_TOKEN=fake-token`.

=== "curl"

    ```bash
    curl -X POST http://localhost:4588/v1/projects \
      -H 'Content-Type: application/json' \
      -d '{"projectId":"my-app-project","name":"My App Project"}'

    curl http://localhost:4588/v1/projects/my-app-project
    curl 'http://localhost:4588/v1/projects?filter=labels.env:dev'
    ```

See also [Cloud Billing](cloud-billing.md) for project billing links.
