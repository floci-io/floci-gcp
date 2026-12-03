# Cloud DNS

floci-gcp serves the Cloud DNS API v1 (`dns.googleapis.com`) over REST JSON: managed zones, their
resource record sets and the changes that edit them. Zones are stored, not served: floci-gcp
answers no DNS queries. To resolve the records, point a DNS server that reads Cloud DNS at
floci-gcp, such as the CoreDNS `clouddns` plugin (see [Serving the records](#serving-the-records)).

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_GCP_SERVICES_CLOUDDNS_ENABLED` | `true` | Enable/disable the Cloud DNS API |

## Endpoints

All paths start with `/dns/v1/projects/{project}`. `{zone}` is the zone's name or its numeric
`id`, in every path.

| Method | Path | Notes |
|---|---|---|
| `POST` | `/managedZones` | Creates a zone and its NS and SOA record sets |
| `GET` | `/managedZones` | `maxResults`, `pageToken`, `dnsName` |
| `GET` | `/managedZones/{zone}` | |
| `PATCH` | `/managedZones/{zone}` | Changes the fields in the body; returns an `Operation` |
| `PUT` | `/managedZones/{zone}` | Replaces the mutable fields; returns an `Operation` |
| `DELETE` | `/managedZones/{zone}` | Returns `{}`; refused while the zone holds record sets other than its apex NS and SOA |
| `GET` | `/managedZones/{zone}/operations` | `maxResults`, `pageToken`, `sortBy` (`startTime` or `id`) |
| `GET` | `/managedZones/{zone}/operations/{operation}` | |
| `POST` | `/managedZones/{zone}/changes` | `additions` and `deletions`, applied as one atomic step |
| `GET` | `/managedZones/{zone}/changes` | `maxResults`, `pageToken`, `sortBy` (`changeSequence`), `sortOrder` |
| `GET` | `/managedZones/{zone}/changes/{changeId}` | |
| `GET` | `/managedZones/{zone}/rrsets` | `maxResults`, `pageToken`, `name`, `type` (`type` needs `name`) |
| `POST` | `/managedZones/{zone}/rrsets` | Creates one record set |
| `GET` | `/managedZones/{zone}/rrsets/{name}/{type}` | |
| `PATCH` | `/managedZones/{zone}/rrsets/{name}/{type}` | Changes `ttl`, `rrdatas` or `routingPolicy` |
| `DELETE` | `/managedZones/{zone}/rrsets/{name}/{type}` | Returns `{}` |

## Behavior

- A created zone gets a numeric `id` (sent as a string, as Cloud DNS sends a uint64), a
  `creationTime`, `visibility` `public` unless `private` is asked for, and four
  `ns-cloud-a{1..4}.googledomains.com.` name servers (`ns-gcp-private.googledomains.com.` for a
  private zone). `name`, `dnsName` (with its trailing dot) and `description` are required;
  the description may be empty.
- Every zone starts with an NS and an SOA record set at its apex, TTL 21600. A change may replace
  them but not remove them.
- A change is checked as a whole before anything is written. Deletions apply before additions,
  so one change can replace a record set by deleting the stored one and adding the new one. A
  deletion must repeat the stored set: same name, type, `ttl` and `rrdatas` (in any order).
- Change ids count up per zone from `0`, the change that created the zone's NS and SOA sets.
  `changes.create` answers `status: pending`; reading the change afterwards gives `done`.
- Record sets are stored in the form Cloud DNS returns: the name in lower case, an unquoted TXT
  value as one quoted string per word (`two words` becomes `"two" "words"`), an AAAA address in
  its shortest form, a CNAME target in lower case, and `ttl` `0` when none is sent. The order of
  `rrdatas` is kept.
- A name holds either one CNAME set or sets of other types. The host name that ends a CNAME, MX,
  NS, PTR or SRV value must be fully qualified, with its trailing dot.
- Lists return zones by name, record sets from the apex down by name and then type, and changes
  in sequence. A page holds at most 1000 items, also when `maxResults` asks for more.
- Projects are isolated: a zone exists only in the project it was created in.
- Zones, record sets, changes and operations are kept across restarts in the `persistent`,
  `hybrid` and `wal` [storage modes](../configuration/storage.md).

Errors, as `{"error": {"code", "message", "errors": [{"reason", ...}]}}`:

| Request | Error |
|---|---|
| A zone, change, operation or record set that does not exist | `404`, reason `notFound`: `The 'parameters.managedZone' resource named '<zone>' does not exist.` |
| Creating a zone whose name is taken | `409`, reason `alreadyExists` |
| An addition for a name and type that already exist | `409`, reason `alreadyExists`: `The resource 'entity.change.additions[<name>][<type>]' named '<name> (<type>)' already exists` |
| A deletion of a record set that does not exist | `404`, reason `notFound` |
| A deletion that differs from the stored record set | `412`, reason `conditionNotMet`: `Precondition not met for 'entity.change.deletions[<name>][<type>]'` |
| Deleting a zone that still has record sets | `400`, reason `containerNotEmpty`: `The resource named '<zone>' cannot be deleted because it contains one or more 'resource records'.` |
| A missing required field | `400`, reason `required` |
| A malformed value: a DNS name without its trailing dot, a record outside the zone, an unsupported type, a bad A or AAAA address, a host name without its trailing dot, an empty `rrdatas` | `400`, reason `invalid`: `Invalid value for '<field>': '<value>'` |
| A CNAME beside other record sets of the same name | `400`, reason `cnameResourceRecordSetConflict` |
| A change that removes the apex NS or SOA set without adding one back | `400`, reason `invalidZoneApex` |
| `maxResults` of zero or less, a malformed `dnsName` filter, or `type` without `name` | `400`, reason `invalid` |

## Using it

Cloud DNS keeps its real base path, so point a client at `<endpoint>/dns/v1/`:

```bash
# gcloud
export CLOUDSDK_API_ENDPOINT_OVERRIDES_DNS=http://localhost:4588/dns/v1/
gcloud dns managed-zones create demo --dns-name=demo.example. --description=demo
gcloud dns record-sets create www.demo.example. --zone=demo --type=A --ttl=300 --rrdatas=10.0.0.1
```

```hcl
# Terraform / OpenTofu
provider "google" {
  dns_custom_endpoint = "http://localhost:4588/dns/v1/"
}
```

```go
// Go (google.golang.org/api/dns/v1): the client appends dns/v1/ itself
svc, err := dns.NewService(ctx, option.WithEndpoint("http://localhost:4588/"), option.WithoutAuthentication())
```

A client that cannot change its endpoint, such as external-dns, reaches floci-gcp under the real
host name instead: enable [TLS](../configuration/advanced/tls.md), resolve `dns.googleapis.com`
and `oauth2.googleapis.com` to floci-gcp, and have the client trust the certificate from
`/_floci/ca.pem`. A service-account key file works as its credential: floci-gcp's token endpoint
accepts the signed JWT and the Cloud DNS scopes.

### Serving the records

CoreDNS (1.15.0 or later, for the `endpoint` option) can answer DNS queries from a zone held in
floci-gcp:

```
demo.example. {
    clouddns demo.example.:my-project:demo {
        credentials /etc/coredns/key.json
        endpoint http://floci-gcp:4588/
        refresh 5s
    }
}
```

The key file's `token_uri` must point at floci-gcp (`http://floci-gcp:4588/token`).

## Scope and deviations

- REST JSON on `dns/v1` only. `v1beta2` is not served.
- Private zones, forwarding, peering, reverse lookup, Service Directory, DNSSEC and query logging
  settings are stored and returned as sent and have no effect. A zone with a `peeringConfig`
  still gets name servers and NS and SOA sets.
- `routingPolicy` on a record set is stored and returned, not validated or evaluated.
- Not served: `projects.get` (quotas), `dnsKeys`, `policies`, `responsePolicies` and their rules,
  and IAM policies on zones.
- Besides the rules under Behavior, `rrdatas` are stored as sent: values of other record types
  are neither checked nor rewritten.
- Every public zone gets the `ns-cloud-a` name servers. Cloud DNS picks one of several sets
  (`a` to `e`) per zone.
- The SOA serial changes only when a change replaces the SOA record set, as
  `gcloud dns record-sets transaction` does.
- The `filter` parameter of `rrsets.list` is ignored; use `name` and `type`.
- Error bodies also carry a `status` field (such as `NOT_FOUND`), which Cloud DNS leaves out, and
  a `412` lacks the `location: If-Match` entry Cloud DNS adds to it.
- A zone update finishes at once: its `Operation` is `done` in the response.
- IAM is not evaluated for Cloud DNS calls with
  `FLOCI_GCP_SERVICES_IAM_AUTHORIZATION_MODE=enforce`.
