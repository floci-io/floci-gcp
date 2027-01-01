# Pub/Sub

floci-gcp emulates Google Cloud Pub/Sub over gRPC using the real `google.pubsub.v1` protocol.
It also exposes the Pub/Sub REST v1 JSON surface used by tools such as Terraform.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_GCP_SERVICES_PUBSUB_ENABLED` | `true` | Enable/disable Pub/Sub |
| `FLOCI_GCP_SERVICES_PUBSUB_STREAM_DELIVERY_DELAY` | `10ms` | How long after Publish a message stays out of StreamingPull. `0` delivers it at once |

## Emulator Variable

```bash
export PUBSUB_EMULATOR_HOST=localhost:4588
```

GCP Pub/Sub SDK clients use this variable to route requests to floci-gcp instead of `pubsub.googleapis.com`.

## IAM enforcement

With `FLOCI_GCP_SERVICES_IAM_AUTHORIZATION_MODE=enforce`, Floci-issued
service-account credentials are checked against topic, subscription, snapshot, schema,
and inherited project policies. Anonymous and external credentials retain the
emulator's setup bypass. The default `disabled` mode leaves operations permissive.

REST JSON and gRPC topic and subscription data methods check the corresponding
`pubsub.topics.*` or `pubsub.subscriptions.*` permission. Policy reads and writes
check the resource's `getIamPolicy` or `setIamPolicy` permission; `testIamPermissions`
filters its response. Both transports check the snapshot methods, `Seek`,
`ListTopicSubscriptions`, `DetachSubscription`, `ModifyPushConfig`, and
`ModifyAckDeadline`. The gRPC transport also checks `StreamingPull`. Topic creation checks
`pubsub.topics.create` using the proposed topic name and its inherited project
policy, so a condition on `resource.name` can scope creation. Subscription creation checks
`pubsub.subscriptions.create` on the containing project and
`pubsub.topics.attachSubscription` on its topic. Snapshot creation checks
`pubsub.snapshots.create` on the containing project and
`pubsub.subscriptions.consume` on its subscription. A snapshot created without a
name is contained in the project of its subscription. Seek requires
`pubsub.subscriptions.consume` and, when seeking to a snapshot,
`pubsub.snapshots.seek`. `ListTopicSubscriptions` and `ListTopicSnapshots` require
`pubsub.topics.get`; `DetachSubscription` requires
`pubsub.topics.detachSubscription` on the subscription's topic. `StreamingPull`
requires `pubsub.subscriptions.consume` on the subscription named in its first
message. Later messages must omit the subscription name. Floci checks active
streams again before delivering newly available messages and closes a stream
if its grant has been revoked. This stream-closing behavior is an emulator
choice, not a verified behavior of Google Cloud Pub/Sub.

Both transports check the schema methods. `CreateSchema` checks `pubsub.schemas.create`,
`ListSchemas` checks `pubsub.schemas.list`, and `ValidateSchema` and `ValidateMessage` check
`pubsub.schemas.validate`, each on the containing project. On the schema itself, `GetSchema`
checks `pubsub.schemas.get`, `ListSchemaRevisions` checks `pubsub.schemas.listRevisions`,
`CommitSchema` checks `pubsub.schemas.commit`, `RollbackSchema` checks `pubsub.schemas.rollback`,
and `DeleteSchema` and `DeleteSchemaRevision` check `pubsub.schemas.delete`. A name with a
revision is checked on its schema. When the body of `CommitSchema` names another schema than the
request, that schema gets the revision, and the permission is checked on both. Creating or updating
a topic with schema settings does not check `pubsub.schemas.attach`.

Supported predefined roles are `roles/pubsub.admin`, `roles/pubsub.editor`,
`roles/pubsub.viewer`, `roles/pubsub.publisher`, and `roles/pubsub.subscriber`.
Admin grants the implemented Pub/Sub permissions. Editor excludes IAM policy
read and write, except that it reads the policy of a schema; viewer grants implemented
metadata reads and lists, and schema validation; publisher
grants topic publish; subscriber grants subscription consume, topic attachment,
and snapshot seek. Project basic roles contribute corresponding supported
Pub/Sub permissions.

Version 3 policy conditions can use the shared restricted profile: `resource.name`,
`resource.type`, `resource.service`, and `request.time`, with supported string,
logical, and time comparisons. Pub/Sub resource names are
`projects/{project}/topics/{topic}`, `projects/{project}/subscriptions/{subscription}`,
`projects/{project}/snapshots/{snapshot}`, and `projects/{project}/schemas/{schema}`. Types are
`pubsub.googleapis.com/Topic`, `pubsub.googleapis.com/Subscription`,
`pubsub.googleapis.com/Snapshot`, and `pubsub.googleapis.com/Schema`. A list call evaluates its
project resource, so a condition limited to one child name does not grant listing. Schema
creation and validation evaluate the project resource too.

Permission names and multi-resource checks follow Google's
[Pub/Sub access-control reference](https://cloud.google.com/pubsub/docs/access-control).
Role slices follow the [Pub/Sub predefined-role catalog](https://cloud.google.com/iam/docs/roles-permissions/pubsub).
Request fields and StreamingPull's first-message rule follow the
[Pub/Sub v1 proto](https://github.com/googleapis/googleapis/blob/aa87617d67/google/pubsub/v1/pubsub.proto#L2248-L2250).

## REST / Terraform Endpoint

Terraform's Google provider can use the REST endpoint with:

```hcl
provider "google" {
  pubsub_custom_endpoint = "http://localhost:4588/v1/"
}
```

The REST surface supports topic, subscription and snapshot create/read/list/update/delete, publish, pull, acknowledge, modifyAckDeadline, modifyPushConfig, seek, and detach:

- `PUT /v1/projects/{project}/topics/{topic}`
- `GET /v1/projects/{project}/topics/{topic}`
- `GET /v1/projects/{project}/topics`
- `PATCH /v1/projects/{project}/topics/{topic}?updateMask=...`
- `DELETE /v1/projects/{project}/topics/{topic}`
- `POST /v1/projects/{project}/topics/{topic}:publish`
- `GET /v1/projects/{project}/topics/{topic}/subscriptions`
- `PUT /v1/projects/{project}/subscriptions/{subscription}`
- `GET /v1/projects/{project}/subscriptions/{subscription}`
- `GET /v1/projects/{project}/subscriptions`
- `PATCH /v1/projects/{project}/subscriptions/{subscription}?updateMask=...`
- `DELETE /v1/projects/{project}/subscriptions/{subscription}`
- `POST /v1/projects/{project}/subscriptions/{subscription}:pull`
- `POST /v1/projects/{project}/subscriptions/{subscription}:acknowledge`
- `POST /v1/projects/{project}/subscriptions/{subscription}:modifyAckDeadline`
- `POST /v1/projects/{project}/subscriptions/{subscription}:modifyPushConfig`
- `POST /v1/projects/{project}/subscriptions/{subscription}:seek`
- `POST /v1/projects/{project}/subscriptions/{subscription}:detach`
- `PUT /v1/projects/{project}/snapshots/{snapshot}`
- `GET /v1/projects/{project}/snapshots/{snapshot}`
- `GET /v1/projects/{project}/snapshots`
- `GET /v1/projects/{project}/topics/{topic}/snapshots`
- `PATCH /v1/projects/{project}/snapshots/{snapshot}?updateMask=...`
- `DELETE /v1/projects/{project}/snapshots/{snapshot}`

REST subscription responses include `"pushConfig": {}` for pull subscriptions, including those
created over gRPC with the push configuration omitted.

IAM policy methods are served for topics, subscriptions, and snapshots:

- `GET /v1/projects/{project}/topics/{topic}:getIamPolicy`
- `POST /v1/projects/{project}/topics/{topic}:setIamPolicy`
- `POST /v1/projects/{project}/topics/{topic}:testIamPermissions`
- `GET /v1/projects/{project}/subscriptions/{subscription}:getIamPolicy`
- `POST /v1/projects/{project}/subscriptions/{subscription}:setIamPolicy`
- `POST /v1/projects/{project}/subscriptions/{subscription}:testIamPermissions`
- `GET /v1/projects/{project}/snapshots/{snapshot}:getIamPolicy`
- `POST /v1/projects/{project}/snapshots/{snapshot}:setIamPolicy`
- `POST /v1/projects/{project}/snapshots/{snapshot}:testIamPermissions`

The schema methods are served too, see [Schemas](#schemas):

- `POST /v1/projects/{project}/schemas?schemaId=...`
- `GET /v1/projects/{project}/schemas/{schema}`
- `GET /v1/projects/{project}/schemas`
- `GET /v1/projects/{project}/schemas/{schema}:listRevisions`
- `POST /v1/projects/{project}/schemas/{schema}:commit`
- `POST /v1/projects/{project}/schemas/{schema}:rollback`
- `DELETE /v1/projects/{project}/schemas/{schema}@{revision}:deleteRevision`
- `DELETE /v1/projects/{project}/schemas/{schema}`
- `POST /v1/projects/{project}/schemas:validate`
- `POST /v1/projects/{project}/schemas:validateMessage`
- `GET /v1/projects/{project}/schemas/{schema}:getIamPolicy`
- `POST /v1/projects/{project}/schemas/{schema}:setIamPolicy`
- `POST /v1/projects/{project}/schemas/{schema}:testIamPermissions`

## Quick Start

=== "gcloud CLI"

    ```bash
    export PUBSUB_EMULATOR_HOST=localhost:4588
    gcloud config set project floci-local

    # Create topic and subscription
    gcloud pubsub topics create my-topic
    gcloud pubsub subscriptions create my-sub --topic=my-topic

    # Publish a message
    gcloud pubsub topics publish my-topic --message="hello from floci-gcp"

    # Pull messages
    gcloud pubsub subscriptions pull my-sub --auto-ack --limit=10
    ```

=== "Java"

    ```java
    ManagedChannel channel = ManagedChannelBuilder
        .forTarget("localhost:4588")
        .usePlaintext()
        .build();

    TransportChannelProvider channelProvider =
        FixedTransportChannelProvider.create(GrpcTransportChannel.create(channel));
    CredentialsProvider credentialsProvider = NoCredentialsProvider.create();

    // Create topic
    TopicAdminClient topicAdminClient = TopicAdminClient.create(
        TopicAdminSettings.newBuilder()
            .setTransportChannelProvider(channelProvider)
            .setCredentialsProvider(credentialsProvider)
            .build());

    topicAdminClient.createTopic(TopicName.of("floci-local", "my-topic"));

    // Create subscription
    SubscriptionAdminClient subscriptionAdminClient = SubscriptionAdminClient.create(
        SubscriptionAdminSettings.newBuilder()
            .setTransportChannelProvider(channelProvider)
            .setCredentialsProvider(credentialsProvider)
            .build());

    subscriptionAdminClient.createSubscription(
        SubscriptionName.of("floci-local", "my-sub"),
        TopicName.of("floci-local", "my-topic"),
        PushConfig.getDefaultInstance(),
        10);

    // Publish
    Publisher publisher = Publisher.newBuilder(TopicName.of("floci-local", "my-topic"))
        .setChannelProvider(channelProvider)
        .setCredentialsProvider(credentialsProvider)
        .build();

    PubsubMessage message = PubsubMessage.newBuilder()
        .setData(ByteString.copyFromUtf8("hello from floci-gcp"))
        .build();

    publisher.publish(message).get();

    // Pull
    SubscriberStubSettings subscriberSettings = SubscriberStubSettings.newBuilder()
        .setTransportChannelProvider(channelProvider)
        .setCredentialsProvider(credentialsProvider)
        .build();

    try (SubscriberStub subscriber = GrpcSubscriberStub.create(subscriberSettings)) {
        PullRequest pullRequest = PullRequest.newBuilder()
            .setMaxMessages(10)
            .setSubscription(SubscriptionName.of("floci-local", "my-sub").toString())
            .build();

        PullResponse response = subscriber.pullCallable().call(pullRequest);
        response.getReceivedMessagesList().forEach(msg ->
            System.out.println(msg.getMessage().getData().toStringUtf8()));
    }
    ```

=== "Python"

    ```python
    import os
    os.environ["PUBSUB_EMULATOR_HOST"] = "localhost:4588"

    from google.cloud import pubsub_v1

    project_id = "floci-local"

    # Create topic
    publisher = pubsub_v1.PublisherClient()
    topic_path = publisher.topic_path(project_id, "my-topic")
    publisher.create_topic(request={"name": topic_path})

    # Create subscription
    subscriber = pubsub_v1.SubscriberClient()
    sub_path = subscriber.subscription_path(project_id, "my-sub")
    subscriber.create_subscription(request={
        "name": sub_path,
        "topic": topic_path,
    })

    # Publish
    future = publisher.publish(topic_path, b"hello from floci-gcp")
    future.result()

    # Pull
    response = subscriber.pull(request={"subscription": sub_path, "max_messages": 10})
    for msg in response.received_messages:
        print(msg.message.data.decode())
    ```

## Subscription Filters

A subscription can declare a `filter` so it only receives messages whose attributes match it.
Non-matching messages are never delivered to that subscription. As in GCP, the service acknowledges
them automatically on your behalf. Subscriptions without a filter receive every message published
to the topic.

```java
subscriptionAdminClient.createSubscription(Subscription.newBuilder()
    .setName(SubscriptionName.of("floci-local", "invoices").toString())
    .setTopic(TopicName.of("floci-local", "events").toString())
    .setAckDeadlineSeconds(10)
    .setFilter("attributes.event_type = \"ocr-invoice\"")
    .build());
```

```python
subscriber.create_subscription(request={
    "name": sub_path,
    "topic": topic_path,
    "filter": 'attributes.event_type = "ocr-invoice"',
})
```

### Supported syntax

| Form | Example | Matches |
|---|---|---|
| Attribute exists | `attributes:name` | messages that carry a `name` attribute |
| Quoted key | `attributes:"iana.org/language_tag"` | keys with characters other than hyphens, underscores or alphanumerics |
| Equality | `attributes.name = "com"` | `name` is exactly `com` |
| Inequality | `attributes.name != "com"` | `name` differs from `com`, **including when the attribute is absent** |
| Prefix | `hasPrefix(attributes.name, "co")` | `name` starts with `co` |
| Conjunction | `attributes:a AND attributes.b = "1"` | both operands match |
| Disjunction | `attributes.a = "1" OR attributes.a = "2"` | either operand matches |
| Negation | `NOT attributes:a` / `-attributes:a` | operand does not match |

Rules that mirror GCP:

- Keys and values are **case-sensitive**; `AND`, `OR` and `NOT` must be **uppercase**.
- `NOT` has the highest precedence; `-` is a unary alias for it.
- `AND` and `OR` **cannot be combined without parentheses**. `a AND b OR c` is a syntax error;
  write `a AND (b OR c)`.
- `hasPrefix` is the only function: there is no regular-expression support.
- String literals may contain unicode, hexadecimal and octal escape sequences, for example
  `attributes:"みんな"`. Escapes outside a string literal are invalid.
- A filter must be at most **256 bytes**.

An unparseable filter, or one over the byte limit, is rejected with `INVALID_ARGUMENT` at creation
time, rather than being accepted and silently ignored.

### The filter is immutable

As in GCP, the filter is a property of the subscription that cannot change after creation. A
`subscriptions.patch` that names `filter` in its update mask is rejected with `INVALID_ARGUMENT`,
whatever value it carries. GCP rejects on the presence of the field in the mask, not on whether the
value differs, so restating the current filter fails too. A patch that does not name `filter` in its
mask succeeds and leaves the filter untouched, even when the request body carries one. The update
mask governs, so clients that echo a whole subscription back keep working.

To change a filter, follow the same path as in GCP: snapshot the subscription, create a new one with
the desired filter, `Seek` to the snapshot, move subscribers over, then delete the old subscription.

## Push Subscriptions

floci-gcp supports push subscriptions: it delivers messages to an HTTP endpoint you configure:

```java
subscriptionAdminClient.createSubscription(
    SubscriptionName.of("floci-local", "my-sub"),
    TopicName.of("floci-local", "my-topic"),
    PushConfig.newBuilder()
        .setPushEndpoint("http://my-app:8080/pubsub/push")
        .build(),
    0);
```

The endpoint must be an `http` or `https` URL. Anything else is `INVALID_ARGUMENT`. Pub/Sub itself takes `https` only.
The host may contain an underscore, as a Docker Compose service name can. The `Host` header of such a push has the
address of the host instead of its name.

Messages are delivered as HTTP POST requests to the configured endpoint. Any response other than
102, 200, 201, 202 or 204, and a request not answered within the subscription's ack deadline
(`ackDeadlineSeconds`, 10 seconds by default), is a failed attempt.

A failed push is retried after Pub/Sub's push backoff: 100 milliseconds, doubling on each attempt up to
60 seconds. With a `retryPolicy`, each retry waits the larger of the push backoff and the policy's own
backoff, whose minimum (10 seconds by default) doubles on each attempt up to the maximum (600 seconds by
default), so a `minimumBackoff` of `0s` still waits the push backoff. With a dead-letter policy, the
message is forwarded to the dead-letter topic once it has failed `maxDeliveryAttempts` times, exactly as
for pull subscriptions. The request body then also carries `deliveryAttempt`, the number of this attempt
starting from one, beside `message` and `subscription`.

With `PushConfig.oidc_token` set, each request carries `Authorization: Bearer <ID token>`. The token
is an RS256 JWT with `iss` `https://accounts.google.com`, `aud` from `oidc_token.audience` (the push
endpoint when unset), `email` set to `oidc_token.service_account_email` with `email_verified` true, and
`sub` and `azp` set to the account's numeric unique ID; it expires after one hour. For an account floci IAM
does not know, the ID is derived from the email, so it is the same on every token. The service account does not have to exist in floci
IAM, and IAM enforcement does not apply. A token with an audience but without an account, and a token on a
subscription without a push endpoint, are `INVALID_ARGUMENT`. The token is signed with a key of floci's own; floci does not
publish its public key, so a receiver has to skip signature verification locally.
floci does not check `iam.serviceAccounts.actAs` when a push `oidcToken` is configured, unlike Scheduler, which
rejects restricted callers configuring OIDC targets in enforce mode.

With `PushConfig.no_wrapper` set, the request body is the message data alone, without the JSON envelope and
without a `Content-Type`. With `write_metadata` as well, the message attributes are sent as headers of the same
name, so a `Content-Type` attribute sets the media type, together with `x-goog-pubsub-subscription-name`,
`x-goog-pubsub-message-id`, `x-goog-pubsub-publish-time` and, for a message that has one,
`x-goog-pubsub-ordering-key`. An attribute that cannot be an HTTP header is left out. As in Pub/Sub, an update
cannot set a wrapper on a subscription without a push endpoint.

`PushConfig.attributes` can name the endpoint version as `x-goog-version`: `v1`, `v1beta1` or `v1beta2`. Any
other value is `INVALID_ARGUMENT` on `CreateSubscription`, on `ModifyPushConfig` and on an `UpdateSubscription`
whose mask names `push_config` or `push_config.attributes`. Another update does not read the version of the
request and answers with the one the subscription has. As in Pub/Sub, a push subscription keeps its version, the responses of
`CreateSubscription` and `UpdateSubscription` show it in `push_config.attributes`, and a get or a list
leaves the attributes out. An update whose mask names `push_config.attributes` also returns the attributes of
the request, for a pull subscription too. floci-gcp sends the same request body for every version.

A subscription with exactly-once delivery can only be pulled. A push endpoint, a BigQuery config or a Cloud Storage
config together with `enable_exactly_once_delivery` is `INVALID_ARGUMENT` on `CreateSubscription`, on
`ModifyPushConfig` and on an `UpdateSubscription` whose mask names one of them. One update can turn exactly-once
delivery off and set a push endpoint.

## BigQuery Subscriptions

A subscription with a `bigquery_config` is checked when it is created or updated, over gRPC and over REST.
floci-gcp does **not** write messages to BigQuery yet; that comes with a follow-up change. Until then a message
published to a BigQuery subscription behaves as it did before: it is queued for pull.

What is checked, in this order:

1. Exactly-once delivery next to a BigQuery config is `INVALID_ARGUMENT` (see above).
2. `use_topic_schema` and `use_table_schema` together, or a `table` that is not `{project}.{dataset}.{table}`
   (also read: `{project}:{dataset}.{table}`, and a domain-scoped project such as `example.com:p.d.t`), are
   `INVALID_ARGUMENT`. A project has a dot only in the domain-scoped form `{domain}:{project}`, so `p.d.t.extra`
   or `a.b.d.t` is malformed, not read as project `p.d`, and is refused before BigQuery is asked.
3. A push endpoint together with a BigQuery config is `INVALID_ARGUMENT`. On an update, the config and the endpoint
   the update leaves are checked, so one update can switch a push subscription to BigQuery by clearing the
   endpoint. `ModifyPushConfig` with an endpoint on a BigQuery subscription is `INVALID_ARGUMENT`.
4. The table has to exist, in the project of the table string (which can be another project than the
   subscription's): a missing table or dataset is `NOT_FOUND` ("The BigQuery table or dataset specified cannot be
   found.").
5. The table has to be a table: a view, materialized view, external table or snapshot is `INVALID_ARGUMENT`
   ("The BigQuery table {table} is a VIEW, not a table.").
6. The schema has to fit, otherwise `INVALID_ARGUMENT`. Without a table schema (`use_topic_schema` is the same,
   the schema of the topic is not compared with the table) the table needs a `data` column of type `BYTES`, `STRING` or `JSON` that is
   not `REPEATED`, and no other `REQUIRED` column. With `write_metadata`, the table must have all four metadata
   columns, each not `REPEATED`: `subscription_name` (`STRING`), `message_id` (`STRING`), `publish_time`
   (`TIMESTAMP`) and `attributes` (`STRING` or `JSON`); a missing one is an error. With `use_table_schema`, column
   names can only use letters, numbers and underscores. Names are matched without regard to case.

`UpdateSubscription` stores a `bigquery_config` its mask names, over gRPC and over REST (where the mask paths are
read in camelCase or snake_case):

- The root mask `bigquery_config` replaces the whole config, and a root mask without a config in the request
  removes it, as `PATCH` over REST does.
- A mask that names children (`bigquery_config.write_metadata`) changes only the named fields among `table`,
  `use_topic_schema`, `use_table_schema`, `write_metadata`, `drop_unknown_fields` and `service_account_email`, and
  keeps the rest of the stored config. The merged config is checked as a whole, so one that has no valid table is
  `INVALID_ARGUMENT`; on a subscription without a config the children merge onto an empty one.
- A mask that names only `bigquery_config.state` (output only) changes nothing.

The table is looked up again only when the mask names `bigquery_config` or one of its writable children.

Over REST a request body is read strictly: a `bigqueryConfig` flag has to be a JSON boolean (the strings `"true"`
and `"false"` also pass), and `table` and `serviceAccountEmail` have to be strings. Anything else is
`INVALID_ARGUMENT` with the text of Pub/Sub, for example
`Invalid value at 'bigquery_config.write_metadata' (TYPE_BOOL), "yes"` (`subscription.bigquery_config...` on an
update). The config of a subscription that is already stored is read as it is.

`state` is output only: a value a client sends is dropped. It is `ACTIVE` once the checks pass, and
`PERMISSION_DENIED` when the BigQuery service is disabled (`floci-gcp.services.bigquery.enabled=false`), in which
case the table is not looked up and the schema is not checked. On a BigQuery subscription the subscription's own
`state` is `RESOURCE_ERROR` when the BigQuery state is not `ACTIVE`, otherwise `ACTIVE`; other subscriptions
are `ACTIVE`. The state is kept in memory, so a subscription that was `PERMISSION_DENIED` reads `ACTIVE` after a
restart until it is updated.

The status codes and texts of these checks are not verified against Pub/Sub for the cases the documentation does
not settle (the check order, the message of a schema mismatch, a push endpoint next to a BigQuery config).

## Cloud Storage Subscriptions

A subscription with a `cloud_storage_config` writes its messages to files in the bucket. The config is checked with the
rules of Pub/Sub, over gRPC and REST.

- The bucket has to exist. A missing one is `PERMISSION_DENIED`, as in Pub/Sub. A `gs://` in front of the name is
  dropped.
- `max_duration` is 1 to 10 minutes, `max_bytes` 1000 bytes to 10 GiB and `max_messages` at least 1000.
  `filename_prefix` and `filename_suffix` have at most 992 bytes together.
- `filename_datetime_format` needs each of year, `MM`, `DD`, `hh`, `mm` and `ss` once. It can have one `Z` and the
  characters `-_:/T`.
- A config without a format gets `text_config`, and one without `max_duration` gets 5 minutes.
- The ack deadline of the subscription is always `max_duration`. Another value is dropped.
- A push config, a BigQuery config or exactly-once delivery next to the Cloud Storage config is `INVALID_ARGUMENT`.
- `avro_config.use_topic_schema` needs the encoding `BINARY` in the schema settings of the topic. Together with
  `write_metadata` the schema has to be a record without the fields `subscription_name`, `message_id`, `publish_time`
  and `attributes`. One such revision in the range of the topic is enough. A deleted schema is refused.
- An update mask can name the whole config or one of its fields. A mask of the whole config without a config in the
  request makes a pull subscription.
- Every update and `ModifyPushConfig` check the config again, whatever the mask names. Once the bucket is deleted they
  are `FAILED_PRECONDITION`, until an update sets another bucket or removes the config.

A file is written once `max_duration` has passed since its first message was published, or earlier when it reaches
`max_messages` or `max_bytes`. `max_bytes` counts the whole file. A change of the config, a detach and a delete write the
open file at once, with the old config.

- The object name is `filename_prefix`, the publish time of the first message in UTC, `_`, 6 random hex digits and
  `filename_suffix`.
- A text file has the data of each message and a line break. Attributes are not in it.
- An Avro file has a block for each message, with the schema that Pub/Sub uses. With `write_metadata` a record also has
  the subscription ID, the message ID, the publish time and the attributes. An ordering key is the attribute
  `ordering_key`.
- With `use_topic_schema` the messages of each schema revision get their own file. A message that was published without a
  schema gets the format without one.

`Pull`, `StreamingPull` and `ModifyAckDeadline` are `FAILED_PRECONDITION` on such a subscription.

A file that cannot be written is tried again after a backoff of at most one minute, or the one of the `retry_policy` when
it is longer. With a `dead_letter_policy` its messages go to the dead-letter topic after `max_delivery_attempts` tries.
Messages that wait for a file are in memory only, like all queued messages.

`state` is output only. It is `ACTIVE`, `NOT_FOUND` after a file failed because the bucket is gone, or
`PERMISSION_DENIED` when the Cloud Storage service is disabled (`floci-gcp.services.gcs.enabled=false`). In the last case
the bucket is not looked up, and the messages stay in the queue. The subscription's own `state` is `RESOURCE_ERROR`
unless this one is `ACTIVE`.

These differences from Pub/Sub remain:

- Pub/Sub refuses a bucket that its service agent cannot write to, and a service account that does not exist.
  floci-gcp does not check either.
- The permission `storage.objects.create` of the caller is not checked, also with IAM enforcement.
- Pub/Sub can spread messages over several files that are open at the same time. floci-gcp has one open file for each
  format.
- A message whose schema revision was deleted before its file is written cannot be written. Pub/Sub still writes it.
- Pub/Sub counts `max_duration` from the time when a message reaches its file, and that time is in the object name.
  floci-gcp uses the publish time. So after a seek it writes old messages again at once.

## Resource Names

The ID of a topic, a subscription, a snapshot and a schema has 3 to 255 characters, starts with a letter and does not
start with `goog` in any case. It contains only letters, digits and `-_.~+%`. Another name is `INVALID_ARGUMENT` in
every method, also in a lookup, over gRPC and REST. The rules are those of
[Pub/Sub](https://cloud.google.com/pubsub/docs/pubsub-basics#resource_names).

A resource that an older release stored under another name stays usable. Once it is deleted, it cannot be created again
under that name.

These differences from Pub/Sub remain:

- A subscription created over gRPC without a name is stored with the empty name. Pub/Sub generates a name.
- Percent-encoded characters in a REST path are decoded before the check, so an ID with `%40` is refused for its `@`.
  Pub/Sub keeps them encoded and accepts the ID.
- A name with an empty project, such as `projects//topics/events`, gets the same error text as other names. Pub/Sub has
  another text for it.

## Labels

A topic, a subscription and a snapshot take at most 64 labels. A key has 1 to 63 characters and starts with a
lowercase letter or a letter without case. The other characters, and those of a value of up to 63 characters, can also
be numbers, `_` and `-`. A key or a value has at most 128 bytes in UTF-8. Other labels are `INVALID_ARGUMENT`, also in
an update whose mask does not name `labels`.

## Update Masks

`UpdateTopic` and `UpdateSubscription` need an update mask, over gRPC and REST. A request without one is
`INVALID_ARGUMENT` and changes nothing. So is a mask with a path that names no field, or a field that cannot
change: `name` and `satisfies_pzs` of a topic, and `name`, `topic`, `filter`, `enable_message_ordering`, `detached`,
`state`, `analytics_hub_subscription_info` and `cloud_storage_config.state` of a subscription.

A REST body with a field that the request does not have is `INVALID_ARGUMENT`, at any depth. A REST update has its
fields inside `topic`, `subscription` or `snapshot`, so a field beside them is refused too.

## Subscription State And Topic Retention

A subscription is served with `state` `ACTIVE`, except a BigQuery or Cloud Storage subscription whose config is not
`ACTIVE`, which is `RESOURCE_ERROR` (see BigQuery Subscriptions and Cloud Storage Subscriptions). It is served with
`topicMessageRetentionDuration` while its topic has a `messageRetentionDuration`, and the value follows the topic.
A value for either field in a request is not read.

## Deleted Topics

Deleting a topic keeps its subscriptions and snapshots. They are served with the topic `_deleted-topic_`,
and a subscription keeps the messages it had not acknowledged.

A topic created again with the same name is another topic. The old subscriptions and snapshots stay on
`_deleted-topic_`, get nothing published to the new topic, and are not in its subscription and snapshot
lists. Seeking a subscription of the new topic to an old snapshot is `FAILED_PRECONDITION`.

On a subscription of a deleted topic, `CreateSnapshot` is `FAILED_PRECONDITION` and `DetachSubscription` is
`NOT_FOUND`. Pull, acknowledge, update, seek and delete still work.

A subscription that an older release stored stays on the topic with its name until that topic is deleted.

## Detached Subscriptions

`DetachSubscription` drops the messages of a subscription for good. After it, `Pull`, `StreamingPull`, `Acknowledge`,
`ModifyAckDeadline`, `Seek`, `CreateSnapshot` and a second `DetachSubscription` are `FAILED_PRECONDITION`. Get, update,
`ModifyPushConfig` and delete still work.

Detaching a subscription also ends its open streams with that error. Deleting one ends them with `NOT_FOUND`, even
if a subscription of the same name is created right after it. Pub/Sub ends them after some seconds, floci at once.

## Subscription Expiration Policy

A subscription created without an `expirationPolicy` gets a TTL of 31 days, and get and list return it.
An empty policy means the subscription never expires. A TTL under 24 hours is `INVALID_ARGUMENT`, and so
is a message retention longer than the TTL. An update checks these only when its mask names the policy
or the retention. The mask `expiration_policy.ttl` changes the TTL alone, and without a TTL in the
request it leaves a policy that never expires.

floci does not delete a subscription when its TTL passes.

## Subscription Dead-Letter Policy

A `deadLetterPolicy` names a `deadLetterTopic` of the form `projects/{project}/topics/{topic}` that exists.
`maxDeliveryAttempts` is 5 to 100, and 0 or unset stores 5. `CreateSubscription`, and an `UpdateSubscription`
whose mask names the policy, answer `INVALID_ARGUMENT` for a policy without a topic, a name that Pub/Sub does not
allow (see Resource Names) or a value out of range, and `NOT_FOUND` for a topic that does not exist.

The mask `dead_letter_policy.dead_letter_topic` or `dead_letter_policy.max_delivery_attempts` changes that
field of the policy the subscription has. The mask `dead_letter_policy` without a policy in the request
removes the policy. Over gRPC a path in JSON spelling, such as `deadLetterPolicy`, is `INVALID_ARGUMENT`.

A dead-letter topic that is deleted later stays in the policy. A message that reaches `maxDeliveryAttempts`
is then redelivered and not forwarded.

## Subscription Ack Deadline

`ackDeadlineSeconds` is 10 to 600. `CreateSubscription`, and an `UpdateSubscription` whose mask names it, answer
`INVALID_ARGUMENT` for a value out of range.

For 0 or no value they store the default. It is 60 when the request has `enableExactlyOnceDelivery: true`, and 10
otherwise. An update reads that flag from the request even when its mask does not name it. An update that turns
exactly-once delivery on and has a mask without `ackDeadlineSeconds` keeps the stored deadline.

## Snapshots

A snapshot keeps what its subscription had not acknowledged when it was created, plus every message
published to the topic afterwards. Seeking a subscription on the same topic to it makes exactly those
messages unacknowledged again, through the seeking subscription's filter; a push subscription gets them
pushed again. A message still waiting in the subscription keeps its delivery attempt count; a push
redelivery after a seek starts counting its attempts again from one.

A snapshot expires 7 days after the oldest unacknowledged message it captured (7 days after creation
when there was none), and `CreateSnapshot` fails with `FAILED_PRECONDITION` when that is less than an
hour away. Seeking to an expired snapshot returns `NOT_FOUND`, and to a snapshot of another topic
`FAILED_PRECONDITION`.

`UpdateSnapshot` changes the labels. A mask that is empty, or that names an unknown field, `name`, `topic` or
`expire_time`, is `INVALID_ARGUMENT`.

`CreateSnapshot` over gRPC without a name creates the snapshot in the project of its subscription and
names it `{subscription ID}-{16 hex digits}`.

The retained messages are kept in memory, like the subscription queues: after a restart a snapshot
still exists but seeking to it restores nothing.

Create and restore snapshots to replay messages:

```java
// Create snapshot
snapshotAdminClient.createSnapshot(
    SnapshotName.of("floci-local", "my-snapshot"),
    SubscriptionName.of("floci-local", "my-sub"));

// Seek to snapshot (replay messages from snapshot point)
subscriptionAdminClient.seek(SeekRequest.newBuilder()
    .setSubscription(SubscriptionName.of("floci-local", "my-sub").toString())
    .setSnapshot(SnapshotName.of("floci-local", "my-snapshot").toString())
    .build());
```

## Topic Message Storage Policy

A topic keeps the `messageStoragePolicy` it is given. Create, get, list and update return it, with the
regions sorted and without duplicates. A topic created without a policy has none. The policy does not
change where floci keeps messages.

Region names are not checked, so a name that Pub/Sub does not support is accepted. A policy that allows
no region is `INVALID_ARGUMENT`.

An update whose mask names `message_storage_policy` or one of its fields replaces the whole policy. When
the request has no policy, such an update removes the stored one.
`gcloud pubsub topics update --recompute-message-storage-policy` sends that request, so against floci it
removes the policy. The gcloud help says that Pub/Sub then recomputes the regions from the
organization's "Resource Location Restriction" policy. floci has no such policy and recomputes nothing.

## Topic Encryption Key

A topic keeps the `kmsKeyName` it is given. Create, get, list and update return it. A name that is not
`projects/{project}/locations/{location}/keyRings/{ring}/cryptoKeys/{key}` is `INVALID_ARGUMENT`. floci does not
encrypt messages and does not look for the key, so a key that does not exist is accepted. Pub/Sub refuses such a key.

## Schemas

The schema service keeps Avro schemas and their revisions, over gRPC and REST. A schema holds up to 20
revisions, and a commit or rollback past that answers `RESOURCE_EXHAUSTED`. `CommitSchema` compares the
new definition with the newest revision by the rules Pub/Sub applies, and answers `FAILED_PRECONDITION`
when they do not fit. `ValidateMessage` checks a JSON or binary message against a stored schema, one of
its revisions (`{schema}@{revision}`), or a definition sent with the request.

```java
// Create a schema, then add a revision
Schema schema = schemaServiceClient.createSchema(
    ProjectName.of("floci-local"),
    Schema.newBuilder().setType(Schema.Type.AVRO).setDefinition(definition).build(),
    "my-schema");
schemaServiceClient.commitSchema(
    schema.getName(),
    Schema.newBuilder().setName(schema.getName()).setType(Schema.Type.AVRO).setDefinition(nextDefinition).build());

// Check a message against it
schemaServiceClient.validateMessage(ValidateMessageRequest.newBuilder()
    .setParent(ProjectName.of("floci-local").toString())
    .setName(schema.getName())
    .setEncoding(Encoding.JSON)
    .setMessage(ByteString.copyFromUtf8("{\"name\": \"Alaska\"}"))
    .build());
```

### Schemas on topics

A topic takes `schemaSettings` on create and update: the schema, the encoding (`JSON` or `BINARY`) and an
optional range of revisions (`firstRevisionId`, `lastRevisionId`). `Publish` then checks each message
against the revisions in the range, newest first, and answers `INVALID_ARGUMENT` for the whole request
when one message fits none. A delivered message carries the attributes `googclient_schemaname`,
`googclient_schemaencoding` and `googclient_schemarevisionid`, which name the revision it fits.

Messages that floci publishes itself are checked too. A dead letter that does not fit the schema of the
dead-letter topic is not forwarded, and its subscription delivers it again.

```java
Topic topic = topicAdminClient.createTopic(Topic.newBuilder()
    .setName(TopicName.of("floci-local", "my-topic").toString())
    .setSchemaSettings(SchemaSettings.newBuilder()
        .setSchema(schema.getName())
        .setEncoding(Encoding.JSON))
    .build());
```

A topic stays bound to its schema when the schema is deleted. It then shows `_deleted-schema_` as its
schema, and `Publish` answers `NOT_FOUND`, also after a new schema takes the old name. The topic works
again once an update names a schema that exists or clears the settings. A deleted revision that the
topic names shows as `_deleted-schema-revision_` and still limits the range by the place it had.

An update with the mask `schema_settings.schema` changes the schema and keeps the revisions the topic
names. With another schema they show as `_deleted-schema-revision_` and limit the range by the time they
were made.

Not covered:

- Protocol Buffer schemas. A request with one answers `UNIMPLEMENTED`.
- The reason Pub/Sub gives for a definition that is not a valid Avro schema. The answer is
  `INVALID_ARGUMENT` and starts with `AVRO schema definition is not valid:` as in Pub/Sub, but the rest
  is the Avro library's wording, except for text that is not JSON.
- The delay of Pub/Sub. New schema settings and a deleted schema or revision apply to the next request.
  Pub/Sub can take more than a minute, and for a while shows either the name or the marker of a deleted
  schema or revision.
- `pubsub.schemas.attach`. A topic may use any schema in `enforce` mode.

## Publish Request Checks

`Publish` answers `INVALID_ARGUMENT` over gRPC and REST for a request that Pub/Sub refuses, and stores
none of its messages:

- no message, or more than 1000 messages
- a message without data and without attributes
- an attribute key that is empty, or that starts with `goog` in any case. The `googclient_` keys that the
  client libraries send for tracing and schemas are accepted
- an attribute key over 256 bytes, an attribute value over 1024 bytes, or more than 100 attributes on a
  message
- an ordering key over 1024 bytes

Messages that floci publishes itself, such as dead letters, Cloud Storage notifications and Cloud Scheduler
jobs, are not checked.

## Publish Request Size

gRPC `Publish` accepts a request of up to 10,000,000 bytes and answers `INVALID_ARGUMENT` for a larger
one, like Pub/Sub. Past the gRPC request limit (10 MiB by default, `FLOCI_GCP_MAX_GRPC_MESSAGE_SIZE`)
the gRPC server refuses the request with `RESOURCE_EXHAUSTED`, where Pub/Sub answers
`INVALID_ARGUMENT`. REST `publish` has no such check.

## StreamingPull Flow Control

A stream holds no more unacknowledged messages than the `max_outstanding_messages` and
`max_outstanding_bytes` of its first request allow. Zero or less means no limit. A stream gets
messages while it holds fewer bytes than `max_outstanding_bytes`, so the message that reaches the
limit is still sent. The stream gets more once its messages are acknowledged, nacked, expired or
dropped by a seek. Setting either field or the subscription on a later request ends the stream
with `INVALID_ARGUMENT`.

The byte count is the size of the data, the attributes and the ordering key. Pub/Sub counts a
different size, so it can stop a few messages earlier or later than the emulator does.

On a subscription with message ordering, the oldest open stream receives every message. Pub/Sub
spreads the ordering keys over the open streams.

A stream gets a message `stream-delivery-delay` after its `Publish` call has ended, 10 ms by default, so
a client that publishes and subscribes has the message ID before the message arrives. Pub/Sub does not
promise that order. Unary `Pull` and redeliveries are not delayed.

## Ack IDs

`Acknowledge` and `ModifyAckDeadline` answer `INVALID_ARGUMENT` for a request without an ack ID, with
a malformed one or with one of another subscription, and change nothing. An ack ID that expired or was
already acknowledged is accepted.

A malformed ack ID on `StreamingPull` ends the stream with `INVALID_ARGUMENT`, and nothing of that
request is applied. An ack ID of another subscription is ignored on a stream. Pub/Sub does not refuse
it either, but was seen to acknowledge the same message in the subscription of the stream.

## IAM Policies

IAM policies on topics, subscriptions, snapshots, and schemas are stored and returned.
In `enforce` mode, supported Pub/Sub methods evaluate them for Floci-issued
service-account credentials, including supported version 3 conditions.

Policy semantics:

- `getIamPolicy` on an existing resource with no policy returns an empty policy
  with the well-known etag `ACAB`, matching GCP.
- `getIamPolicy` / `setIamPolicy` against a resource that does not exist fail
  with `NOT_FOUND`.
- The etag rotates on every write. A `setIamPolicy` carrying a stale etag fails
  with `ABORTED` (HTTP 409), so read-modify-write flows such as Terraform's
  `google_pubsub_topic_iam_member` behave as they do against real GCP. Omitting
  the etag performs a blind write.
- Deleting a resource deletes its policy; recreating the same name starts empty.
- `testIamPermissions` returns the caller's granted permissions in `enforce`
  mode. In `disabled` mode and for bypass callers, it echoes the requested
  permissions. A missing resource is `NOT_FOUND`. A permission that Pub/Sub does not take for that kind of resource,
  such as `pubsub.topics.create` on a topic, is `INVALID_ARGUMENT`.
- A schema name with a revision is no policy resource and fails with `INVALID_ARGUMENT`.

Over gRPC these methods are served by the standalone `google.iam.v1.IAMPolicy`
service (Pub/Sub declares IAM as a service-config mixin), which the Pub/Sub
SDKs call transparently via `TopicAdminClient` / `SubscriptionAdminClient`.

```java
// Grant a worker publish access to a topic, then read it back
TopicName topic = TopicName.of("floci-local", "my-topic");
Policy policy = topicAdminClient.getIamPolicy(GetIamPolicyRequest.newBuilder()
    .setResource(topic.toString()).build());
Policy updated = topicAdminClient.setIamPolicy(SetIamPolicyRequest.newBuilder()
    .setResource(topic.toString())
    .setPolicy(policy.toBuilder()
        .addBindings(Binding.newBuilder()
            .setRole("roles/pubsub.publisher")
            .addMembers("serviceAccount:worker@floci-local.iam.gserviceaccount.com"))
        .build())
    .build());
```

## Supported Operations

**Publisher:**

- `CreateTopic`
- `UpdateTopic`
- `DeleteTopic`
- `GetTopic`
- `ListTopics`
- `ListTopicSubscriptions`
- `ListTopicSnapshots`
- `DetachSubscription`
- `Publish`

**Subscriber:**

- `CreateSubscription`
- `UpdateSubscription`
- `DeleteSubscription`
- `GetSubscription`
- `ListSubscriptions`
- `Pull`
- `StreamingPull`
- `Acknowledge`
- `ModifyAckDeadline`
- `ModifyPushConfig`
- `CreateSnapshot`
- `GetSnapshot`
- `ListSnapshots`
- `UpdateSnapshot`
- `DeleteSnapshot`
- `Seek` (a seek to a time only affects unacknowledged messages, because acknowledged messages are not retained here even with `retain_acked_messages`; see [Snapshots](#snapshots) for a seek to a snapshot)

**Schema service:**

- `CreateSchema`
- `GetSchema`
- `ListSchemas`
- `ListSchemaRevisions`
- `CommitSchema`
- `RollbackSchema`
- `DeleteSchemaRevision`
- `DeleteSchema`
- `ValidateSchema`
- `ValidateMessage`

**IAM (`google.iam.v1.IAMPolicy` mixin):**

- `GetIamPolicy`
- `SetIamPolicy`
- `TestIamPermissions`
