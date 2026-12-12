# Nutrition

Autonomous Kotlin service on the Identity/platform foundation from main. Owns
meals, editable food snapshots, saved dishes and hydration. No Food Catalog read
is needed to record a client-provided snapshot. Media attachments are optional.
Recipe import remains planned.

## Behavioral invariants (implementation acceptance criteria)

1. One Bearer credential selects the account. The shared Identity verifier checks
   ES256, issuer, audience, session claims, signing key and a maximum 24-hour
   lifetime against the current mounted public JWKS. A foreign object returns
   404. A deletion tombstone prevents recreation.
2. A write and all resulting outbox events commit in one PostgreSQL transaction.
   Per-account transaction locks serialize read/modify/write, deduplication and
   deletion; no broker/network request occurs under that lock.
3. Meal/water client IDs are account-scoped. Exact retries return the current
   record, changed requests conflict, and deleted keys cannot resurrect data.
4. Updates/deletes require the current version. Child edits increment the meal
   version; meal deletion publishes a strictly newer tombstone.
5. Quantities/nutrients are finite, bounded and nonnegative (amounts positive).
   PIECE uses a positive serving base amount, G/ML must match the base unit.
   Raw JSON and JSONB reads use exact decimals; trailing zeros do not consume
   the six-place input limit. Totals round half-up to three places. Public
   nutrient values are decimal strings. Round each entry before summing.
   Unknown macros stay null, including earlier carbohydrate values without
   known fibre semantics, from the item through the day. Source records immutable
   provenance. Recent foods use name and source, comparing UUIDs by value.
   A transaction-scoped cursor scans live meals and retains at most the requested
   1–100 results by exact instant, then meal UUID and array position.
6. Local dates match timestamps in an explicit IANA timezone. Validate the literal
   zone ID against the same set used by Progress. The zone stays fixed per record.
   Moving a record emits fresh snapshots for both old and new days.
   Empty water days publish
   totalMl=0, an explicit null lastConsumedAt and two empty arrays.
   Versions survive empty days. The v1 snapshot adds the sorted distinct first and
   last instants per occupied UTC hour in hourlyConsumptionTimes (at most 120
   instants per local date). hourlyConsumptionMl contains one total per occupied
   UTC hour in order, counting all drinks, even those at identical instants.
   Notification uses them to preserve two-hour reminder windows across future entries.
   Every affected day is capped at 2147483647 ml for Notification compatibility;
   overflow rejects and rolls back the entire mutation.
7. Saved-dish consumption creates independent item/dish IDs and snapshots;
   later template changes never mutate diary history.
8. Outbox leases fence stale workers. Broker ACK precedes published state;
   recovery may redeliver with the same event ID. Consumers must deduplicate and
   reject older aggregate versions. Independent events continue after failure,
   including errors in release/quarantine/TERM/NAK recovery. Lease expiry or
   broker redelivery retries the failed item; interruption stops traversal.
9. Only Identity deletion events for the account aggregate whose ID matches
   payload.accountId may erase data. Account deletion commits inbox deduplication,
   a minimal append-only tombstone and removal of all owned diary data before
   broker ACK. Both timestamps require seconds, and occurred_at must be UTC.
   Nutrition does not emit a deletion-completion event.
10. HTTP request IDs are passed explicitly into persisted event correlation_id.
    Retries do not replace the original correlation or create additional events.
11. Attaching images requires Media to confirm the caller, delegated owner, purpose
    and readiness for all requested IDs. A failed check cannot commit diary data.
    Nutrition only persists IDs. Read failures leave diary facts available without
    expired links. Media checks occur outside local transactions, with version,
    replay and account checks repeated before writing. A committed attachment
    publishes a single nutrition.media.attached v1 via the same outbox. Failed
    batches, transaction rollbacks and idempotent replays emit no confirmation.
    Invalid signed URLs fail attachment checks and are omitted on reads.

Previously accepted zero-offset spellings such as UTC+00:00 are normalized
to their Java zone ID when reading stored records. Exact retries look up the
original request hash first. Existing journal facts stay immutable. If a
noncanonical fact already blocked a projection, reconcile that history
separately before relying on its certified prefix.

Text fields reject NUL and unpaired surrogates before JSONB storage. Length
limits count Unicode code points. On food edits, an explicit null brand or
`clearBrand: true` clears the brand. Use the flag with the generated KMP client,
which omits default nulls. A non-null brand conflicts with that flag.

## Media attachments

See [ADR 0018](../../../docs/adr/0018-media-service.md). Enable by setting
`COOKIE_NUTRITION_MEDIA_ORIGIN` to the internal HTTPS origin and
`COOKIE_NUTRITION_MEDIA_WORKLOAD_TOKEN_PATH` to a mounted rotating workload JWT
file for Nutrition with audience Media. The JWT is read on each batch. Plain
HTTP is restricted to loopback in dev/test. The generated client forwards the
delegated access JWT and traceparent separately. Connect and read timeouts are
two seconds each, without retries or redirects.

The default disabled mode permits all existing diary operations. Adding attachments
while disabled or unreachable returns 503. Foreign, missing, non-ready and
wrong-purpose IDs yield INVALID_MEDIA. Dishes have up to five DISH_PHOTO IDs
in order. Empty arrays detach all. A saved dish accepts one SAVED_DISH_PHOTO
ID. An explicit null or `clearMedia: true` detaches it. Consuming a saved dish continues to copy
its name and items only. Reads resolve fresh links in batches of up to 100 IDs
and omit missing photos. IDs remain available during Media outages.

An attachment check extends provisional Media retention for 24 hours. Successful
writes confirm all IDs in one outbox event (up to 250 distinct IDs). The event
contains userId, purpose and mediaIds only. It never advances the Progress
sequence. Monitor oldest pending confirmation age against the retention window.
If delivery takes longer, a cleaned-up photo may be unavailable. Detaching or
deleting a meal preserves shared images until explicit Media or account deletion.

## Explicit follow-ups

- Full notification delivery/scheduling and Identity HTTP → Nutrition lifecycle
  remain outside the Nutrition → Notification ingestion test. That test now runs
  the actual Notification JAR, migrations and consumer against a separate DB.
- Recipe import requires the authenticated Recipe service and its contract.
- Production rollout is outside this PR; do not deploy or merge automatically.

## Build and verification

```sh
./gradlew :backend:services:nutrition:check :backend:services:nutrition:integrationTest
./gradlew validateServiceDescriptors validateBundledPublicOpenApi compileKmpPublicClient
```

Integration tests require Docker-compatible containers and fail if unavailable.
They migrate a fresh PostgreSQL 18 database, run HTTP/business operations under
`nutrition_runtime`, and publish/consume through NATS JetStream. The E2E test
starts the real Notification JAR with its runtime role and a separate database,
then checks meal versions/deletion, duplicate and stale events, maximum and empty
water snapshots, and consumer inbox/projections. Scheduling and delivery are
disabled; no provider delivery or production readiness is claimed. HTTP replies
also pass through the generated KMP JVM client/serializer. TERM/NAK transport
faults use mocks; release/quarantine faults use real PostgreSQL triggers.
Batch interruption tests use actual persisted leases and JetStream acceptance,
then prove recovery and stable-ID deduplication. The downstream test also proves
that a claimed event published after account deletion cannot recreate state
after Notification commits its tombstone; the deletion envelope is synthetic.

## Runtime and permissions

Set `COOKIE_NUTRITION_DATABASE_URL`, `COOKIE_NUTRITION_DATABASE_USER`,
`COOKIE_NUTRITION_DATABASE_PASSWORD`, `COOKIE_IDENTITY_JWKS_PATH`, and
`COOKIE_NATS_URL`. Production NATS additionally requires the credential file,
truststore and password configured in `application.yaml`; peer names are verified.
The Identity public JWKS mount is read on each verification, so an atomic file
replacement applies key rotation without restart. Keep current and retiring
public keys. Nutrition never accepts token-controlled key URLs or private keys.

The application defaults to Flyway disabled. Apply the versioned migrations as
schema owner, create a separate `nutrition_runtime` login, then apply
`ops/runtime-grants.sql` atomically as owner. It requires a non-owner login
without elevated role flags, memberships or PUBLIC/runtime default grants.
It rejects PUBLIC table and column grants and checks for permissive policies
that could bypass the Progress journal deletion and insertion guards. Unsafe
preexisting grants fail provisioning; inspect and correct them before retrying.
Runtime cannot change schema, Flyway history, or update/delete account
tombstones. UPDATE privileges cover mutable columns only. Owner, creation
key and hash, event content and subject cannot be updated by the runtime role.
Reapply the grants as owner in one transaction on existing V002 databases.
No table migration is needed. Deploy the server before clients send clearBrand.
To roll back, first stop sending the flag. The previous server works with the
narrower grants and the same schema. Keep the grants and the journal intact.
The `dev` profile permits automatic migration and local stream/consumer
provisioning. Use it only for local development.

Provision stream `COOKIE_EVENTS` with `cookie.events.>` and durable consumer
`nutrition-account-deletion-v1` with three exact filters,
`cookie.events.account.deletion.requested.v1`,
`cookie.events.progress.nutrition_cut.requested.v1` and
`cookie.events.progress.nutrition_replay.requested.v1`.
Use explicit ACK, 30-second ACK wait and max 20 unacknowledged messages. Production runtime must only publish
the exact subjects `cookie.events.nutrition.media.attached.v1`,
`cookie.events.nutrition.meal.created.v1`,
`cookie.events.nutrition.meal.updated.v1`, `cookie.events.nutrition.meal.deleted.v1`,
`cookie.events.nutrition.day.changed.v3`, `cookie.events.nutrition.water.changed.v1`,
`cookie.events.nutrition.progress_commit.recorded.v1`,
`cookie.events.nutrition.progress_cut.confirmed.v1` and
`cookie.events.nutrition.progress_fact.replayed.v1`. Use its
`_INBOX.cookie.nutrition.>` replies, pull/ACK its own consumer, and bind/read
consumer information. It does not need
stream administration or arbitrary stream-message retrieval. Operator replay
must use separate credentials; metadata-only rejection rows identify originals.

`/healthz` is process liveness; `/readyz` checks PostgreSQL and public verification
keys. Probes are excluded from the public bundle and should stay off public
ingress. Broker outages preserve readiness because writes remain durable in the
outbox; monitor pending rows/age and `cookie.nutrition.outbox.failure`,
`cookie.nutrition.outbox.published`, `cookie.nutrition.consumer.failure`,
`cookie.nutrition.consumer.retry`, `cookie.nutrition.consumer.rejected`,
`cookie.nutrition.outbox.recovery.failure` and `cookie.nutrition.consumer.recovery.failure`.
The publisher obtains one JetStream handle per nonempty batch. Every 10 seconds
it samples `cookie.nutrition.outbox.pending`, `cookie.nutrition.outbox.oldest.age.seconds`
and `cookie.nutrition.outbox.media.oldest.age.seconds`. Alert before the 24-hour
photo window expires, allowing time to recover. Monitor `outbox.metrics.failure`
for stale samples. `outbox.publish` has bounded event type and outcome labels.
Consumer counters record processed, duplicate and redelivered messages.
`consumer.pending` samples the broker's pending count at the last delivery.
All abbreviated meter names share the `cookie.nutrition.` prefix.
Prometheus/Grafana deployment remains the platform's separate telemetry decision.

API details and limits are in `contracts/openapi/public/nutrition.yaml`.
See [ADR 0014](../../../docs/adr/0014-autonomous-nutrition-service.md) for storage,
version/date semantics, retry behavior and the explicit integration deferrals.

## Local port after Notification merge

The shared Compose stack exposes Notification on localhost:8082. Run Nutrition
with `PORT=8083` when using that stack. Nutrition is not yet wired into the shared
Compose file: provide its own database and public Identity JWKS mount as above.
No additional domain service is needed for manual diary/water HTTP smoke tests.

## Decimal HTTP compatibility

The unreleased Nutrition contract now returns `Nutrition` fields as exact JSON
strings, for example `"calories":"9000000000000.001"`; nullable macros remain
JSON null. This is a breaking correction to the earlier PR contract. Generated
server/KMP models are regenerated from OpenAPI; clients must explicitly convert
strings to a decimal type for arithmetic. `NutritionInput` stays a bounded JSON
number (maximum 1000000, six fractional places after removing trailing zeros).
Database documents and domain events retain exact numeric values. Saved-dish
consumption documents both first-create 201 and idempotent-replay 200.

## Architecture atlas

The [HTML atlas](../../../docs/architecture/explorer/index.html) includes Nutrition
API flows, source-linked limits, its database, mounted public JWKS and actual
JetStream paths. Local implementation is distinguished from production wiring.
The former handwritten-map deferral is complete.
## Progress commit capture

See [ADR 0017](../../../docs/adr/0017-progress-day-boundaries.md). Before
allowing writes on a fresh Nutrition database, enable `wal_level=logical`,
provision `nutrition_progress_capture` and `nutrition_progress_replication`,
and run `ops/progress-capture.sql` as an operator. Provision replication
access only to the Nutrition database and restrict the credential to the
capture process. PostgreSQL's replication privilege can read WAL beyond a
single publication. Use a dedicated cluster or equivalent operator-enforced
credential and network isolation. Apply `ops/runtime-grants.sql` separately.

Run the same Nutrition JAR in a separate process with the single argument
`--progress-commit-worker`. Set `COOKIE_NUTRITION_DATABASE_URL`,
`COOKIE_NUTRITION_CAPTURE_USER`, `COOKIE_NUTRITION_CAPTURE_PASSWORD`,
`COOKIE_NUTRITION_REPLICATION_USER` and `COOKIE_NUTRITION_REPLICATION_PASSWORD`
for that process. Keep replication and capture credentials out of the HTTP
process. The worker persists evidence and the PostgreSQL position before
acknowledging WAL. The normal Nutrition publisher delivers the evidence.

Use the three operator-managed filters above. Publish grants come from
the descriptor, including the three Nutrition evidence/replay subjects.
Keep the slot and database position together in recovery. Creating a slot
after writes or replacing an invalidated slot cannot prove completeness.
