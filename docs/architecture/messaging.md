# Event delivery protocol

## Applicability

Transactional outbox обязателен для сервиса, который публикует durable events.
Idempotent inbox обязателен для сервиса, который потребляет events. Эти роли
независимы: сервис может иметь обе, одну или ни одной. Identity v1 имеет
`publishes`, но `consumes: []`, поэтому использует только outbox.

## Guarantee

NATS JetStream delivery is **at least once**. Exactly-once business effects are
achieved by the consumer's PostgreSQL inbox and idempotent domain operations,
not by assuming that the broker publishes exactly once.

## Event envelope

Every event contains at least:

```yaml
event_id: uuid
event_type: nutrition.day.changed
event_version: 3
occurred_at: RFC-3339 UTC timestamp
producer: nutrition
aggregate_type: nutrition_day
aggregate_id: string
aggregate_version: integer-or-null
correlation_id: uuid-or-null
causation_id: uuid-or-null
trace_id: string-or-null
payload: object
```

Business payloads are listed in `model/events.yaml`. Consumers must ignore
unknown additive fields. Breaking payload changes require a new
`event_version` and an explicit migration plan.

## Producer transaction

1. Begin PostgreSQL transaction.
2. Validate command and mutate service-owned domain state.
3. Insert one immutable `outbox_events` row for every emitted event.
4. Commit once.
5. Publisher worker claims pending rows safely across replicas.
6. Publish to JetStream with `event_id` as the broker message/deduplication id.
7. Mark the row published only after broker acknowledgement.

A crash between steps 6 and 7 can publish a duplicate and is expected.

## Consumer transaction

1. Receive a JetStream message.
2. Begin PostgreSQL transaction.
3. Insert `(consumer_name, event_id)` into `inbox_events` under a unique
   constraint.
4. If it already exists, commit/no-op and acknowledge the message.
5. Otherwise apply local state changes and write any resulting outbox events in
   the same transaction.
6. Commit.
7. Acknowledge JetStream only after commit.

Failures before commit are retried. Poison messages eventually require an
operator-visible dead-letter/advisory path; Notification uses delayed NAK for transient failures and durable metadata-only
quarantine for invalid events; see ADR 0013 and `notification.md`.

## Production broker TLS

Identity and Notification require TLS, workload credentials and a JKS truststore.
Both clients preserve the configured broker hostname through JNATS
`HappyEyeballs` resolution, then verify its DNS or IP SAN with HTTPS endpoint
identification. Resolving the URI to an IP before the TLS handshake would lose
the original DNS identity. This policy also applies to reconnects; tests cover
matching DNS/IP certificates and rejection of mismatches for both services.

## Identity v1 publisher profile

The first implemented publisher claims at most 100 rows across replicas with
`FOR UPDATE SKIP LOCKED`, a 30-second lease and a per-claim UUID fencing token.
Acknowledgements wait at most 10 seconds; stale workers cannot mark or release
a row claimed by a newer worker. Subjects are
`cookie.events.<event_type>.v<event_version>` in stream `COOKIE_EVENTS`.
`event_id` is sent as `Nats-Msg-Id`; the row is marked published only after the
JetStream publish acknowledgement. Failed attempts are retried indefinitely
with exponential delay from one second to five minutes plus jitter.

NATS outage не делает Identity HTTP API unready. Команда продолжает атомарно
фиксировать business state и outbox; publisher повторяет доставку после
восстановления брокера. Outbox age, attempts/failures и NATS availability должны
быть видимы в telemetry и alerts. Production stream topology provisioned by the
deployment layer has explicit retention/replication quotas and a dedicated
management credential; the Identity credential is publish-only. Identity may
create a bounded single-replica stream only in explicit `dev`/`test` profiles.
В терминах NATS ACL publisher также получает узкий subscribe grant на
`_INBOX.cookie.identity.>`: это reply subject для JetStream acknowledgement, а
не право потреблять domain events.

Verification delivery is a special security boundary: outbox/JetStream contain
only template, expiry and compact JWE (`RSA-OAEP-256` + `A256GCM`). Recipient,
locale and a legacy token or purpose-bound email code exist only inside the
encrypted payload. New security notices omit all action secrets. Roll out the
Notification decoder before enabling the [new flows](../adr/0027-identity-account-flows.md).
The account.activated metadata may include a registration locale for User.
Notification consumers discard a delivery whose payload expiry is not in the
future. They must also deduplicate `event_id`; broker acknowledgement alone does
not make the SMTP side effect idempotent.
The production Notification implementation atomically records inbox and delivery
intent before ACK. SMTP ambiguous submission becomes terminal UNKNOWN without
automatic resend, including crash recovery. The legacy sink retains process-local
deduplication and is optional development tooling only.

Account deletion uses `account.deletion.requested` version 1 and subject
`cookie.events.account.deletion.requested.v1`. The common envelope carries
`event_id` and `occurred_at`; the business payload contains only `accountId`,
`deletionRequestId` and `requestedAt`, without email, password material, JWT,
device identity or idempotency key. Identity inserts this outbox row in the same
transaction that moves Account to `DELETION_PENDING` and revokes every refresh
family. HTTP retries and competing keys for the same account return the existing
request and do not create another logical event. Broker redelivery may still
deliver that event more than once. Consumer inboxes deduplicate by event ID.

User, Food Catalog, Nutrition, Recipe, Shopping, Health, Progress, Notification,
Media and Meal Planner are target consumers because they own user-linked data.
Notification, Nutrition, User, Health, Progress and Food Catalog implement local deletion.
Media blocks new access and schedules object erasure.
Identity remains producer-only. [ADR 0020](../adr/0020-deletion-reconciliation.md)
defines bounded republication from pending requests after lost broker history.
An independent Progress reconciliation gate still applies. Without consumer
completion receipts, the account remains `DELETION_PENDING`. The
[offline verifier](../../backend/services/identity/ops/README.md) checks
signed database and object-store evidence before a privileged transaction
can replace the pending ledger with a 30-day status receipt.

## Required operational fields

Outbox records у publishers expose status, attempt count, next-attempt time,
creation time, published time and last error. Inbox records у consumers expose
consumer name, event id, event type and processed time. Retention and cleanup
must preserve enough data to cover the maximum broker redelivery window.

Identity v1 keeps published outbox rows for 7 days. Acknowledged deletion replays
can be cleaned up once the original request is that old. The ledger persists.
Identity retains completed and abandoned
registration-attempt tombstones for at least 30 days, expired refresh families
for a further 90 days and expired rate-limit buckets for a 1-day grace period.
Expired active attempts are first marked abandoned and have password hash/locale
scrubbed atomically; only aged tombstones are deleted. Cleanup polls every minute,
rotates fairly across tables, and has configurable batch-count and time budgets.
Notification retains inbox and delivery/quarantine metadata for 30 days, longer
than the current seven-day maximum stream age. Quarantine payload recovery is
limited by all stream limits (age, bytes and count), not guaranteed for seven days.

## Forbidden patterns

- Update PostgreSQL and publish directly to NATS in one request handler.
- Acknowledge a message before the DB transaction commits.
- Use Redis locks as a replacement for inbox uniqueness.
- Read another service's database to repair an event flow.
- Put secrets, tokens, email contents or health/meal detail into logs or broker
  headers.

Food Catalog получает только account.deletion.requested.v1. Nutrition публикует nutrition.meal.updated.v1 и nutrition.day.changed.v3 при добавлении группы. Повтор команды не публикует событий.

## Recipe Service

[Recipe](../../backend/services/recipe/README.md) consumes account deletion through recipe-lifecycle-v1.
It publishes `cookie.events.recipe.cooking_session.changed.v1` to COOKIE_EVENTS for planned sessions.
The aggregate is `cooking_session`, keyed by the session UUID. Its version equals payload.version.
The payload carries accountId, plannedCookId, sessionId, version and status. IN_PROGRESS is version 1.
COMPLETED includes completedAt in UTC and, only if measured, a decimal actualYield in the pinned
unit. Corrections keep completedAt. CANCELLED has neither field. Versions can skip local steps.
Planner applies the latest full state to the original cook and ignores stale versions. It checks
its own deletion tombstone even after broker redelivery. A menu replacement gets a distinct ID.

Run make recipe-test for local checks. See [ADR 0021](../../docs/adr/0021-recipe-service.md).


Recipe records a verified stream prefix separately from the durable's ACK floor. A fresh drained
observation establishes continuity. Unknown gaps block personal writes until owner reconciliation.
Production stream metadata comes from a read-only [operations report](../../backend/services/recipe/ops/recovery.md).
The application broker identity cannot inspect or change streams. Different quarantine digests on
a reused sequence are distinct records. Identical redeliveries deduplicate.
