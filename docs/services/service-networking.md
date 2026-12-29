# Service Networking

floci-gcp serves the part of the Service Networking API v1 (`servicenetworking.googleapis.com`)
that sets up private services access: the connection between your VPC network and Google's,
which Terraform manages as `google_service_networking_connection`.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_GCP_SERVICES_SERVICENETWORKING_ENABLED` | `true` | Enable/disable the Service Networking API |

## Endpoints

| Method | Path | Notes |
|---|---|---|
| `GET` | `/v1/services/{service}/connections` | Needs `network`; returns `{}` when the network has no connection |
| `POST` | `/v1/services/{service}/connections` | Connects a network with its reserved ranges |
| `PATCH` | `/v1/services/{service}/connections/{connection}` | Replaces the ranges; `force=true` to take one away |
| `POST` | `/v1/services/{service}/connections/{connection}` | Deletes the connection of `consumerNetwork` |
| `GET` | `/v1/operations/{operation}` | Polls the operation a change returns |

`{service}` is `servicenetworking.googleapis.com`; any other returns `400`. A network is
`projects/{project}/global/networks/{network}`, with the project's number or ID. As in GCP, the
connection name in the path and `updateMask` have no effect.

## Behaviour

- Reserve the ranges first, as [global addresses](compute.md#reserved-ranges-for-private-services-access)
  in the same network. At least one must be `/24` or larger.
- A connection adds the peering `servicenetworking-googleapis-com` to the network. It is `ACTIVE` at
  once, and `networks.updatePeering` changes its route settings.
- Creating a connection again with other ranges fails; update it instead.
- Deleting a reserved range does not change the connection. Removing the peering through Compute Engine
  disconnects the network. Creating the connection again with the same ranges reconnects it; other ranges
  need an update with `force=true`.
- Deleting the network removes its connection.
- A change that Google accepts and then refuses, such as an unknown range, returns an operation whose
  `error` says why.

## Scope and deviations

- The producer's side is not modelled: no tenant project or producer subnets exist, and no traffic
  moves. Cloud SQL instances do not get an address from the ranges.
- Operations are done as soon as they are returned.
- Consumer configuration, peered DNS domains, DNS records, VPC Service Controls and the producer
  methods (`addSubnetwork`, `searchRange`, `validate`) are not implemented.

## Terraform

```hcl
provider "google" {
  compute_custom_endpoint            = "http://localhost:4588/compute/v1/"
  service_networking_custom_endpoint = "http://localhost:4588/v1/"
  resource_manager_custom_endpoint   = "http://localhost:4588/v1/"
}

resource "google_compute_global_address" "services" {
  name          = "services"
  network       = google_compute_network.main.id
  purpose       = "VPC_PEERING"
  address_type  = "INTERNAL"
  prefix_length = 16
}

resource "google_service_networking_connection" "services" {
  network                 = google_compute_network.main.id
  service                 = "servicenetworking.googleapis.com"
  reserved_peering_ranges = [google_compute_global_address.services.name]
}
```

The provider looks the project's number up in Resource Manager, so set that endpoint too.
