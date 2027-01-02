# Notification

Kotlin/JDK 25 Spring MVC service with framework-free `domain` and `application`
modules. Its PostgreSQL database owns inbox, preferences, device bindings,
minimal projections, deadlines and delivery state; Redis is a disposable index.

The authoritative behavior and event contracts are documented in
[Notification architecture](../../../docs/architecture/notification.md) and
[ADR 0013](../../../docs/adr/0013-notification-service.md).
The public contract is [notification.yaml](../../../contracts/openapi/public/notification.yaml).
Run commands below from the repository root.

```bash
make dev-up
./gradlew :backend:services:notification:check
./gradlew :backend:services:notification:integrationTest
```

Compose starts Identity, Notification, independent databases/roles in PostgreSQL,
JetStream, Redis and Mailpit. Notification is on `127.0.0.1:8082`, Mailpit on
`127.0.0.1:8025`. An explicit timezone is required before scheduled push is enabled.
Both Android and iOS push use FCM and require Firebase project/service-account
credentials. For iOS, configure the APNs authentication key in Firebase, not in
Notification. Both platforms register opaque FCM tokens; V006 disables legacy iOS
APNs bindings until the client re-registers. Local email uses Mailpit.
V007 enforces one active FCM-token owner across platforms. V008 grants runtime
only named application tables, append-only account tombstones and age-bounded
quarantine retention; privileged replay uses a separate database role.
V009 indexes the attempt history by delivery and push jobs by occurrence.
Lease recovery commits independently of the 30-day history cleanup. A timed-out
account or token lock defers the push for one second before any provider call.
The worker repeats eligibility and quiet-hour checks after acquiring the FCM
access token. Only a still-eligible push can record a submission and send HTTP.
An FCM sender mismatch fails only the affected job. General authentication
failures still pause the channel.
Production runtime and replay never receive the migrator password. A one-shot
`--cookie.notification.mode=migrate` process applies Flyway using only migration
credentials, after old workers stop and before the new runtime starts. It loads
`notification-migrate.yaml` and exits nonzero on failure; it creates no web server,
consumer, scheduler or delivery provider. Production runtime disables Flyway.
`--cookie.notification.mode=replay` loads `notification-replay.yaml` and only the
JDBC/event-handler/operator-NATS beans: it needs no SMTP, FCM, JWE or workload NATS
credentials and never applies migrations. The local `dev` profile keeps startup
migrations for `make dev-up`.

Review regressions cover cross-platform ownership and concurrent transfer,
key-specific email failure isolation, timezone changes for queued/expired daily
jobs, and actual runtime permissions after migration and permission reconvergence.
`NotificationReviewRegressionIntegrationTest` normally starts disposable PostgreSQL.
For a test-owned local PostgreSQL only, `COOKIE_NOTIFICATION_TEST_DATABASE_URL`
can point to a database accessed as `postgres` with no password; the fixture creates
roles and temporary schemas. Never point it at a shared or production database.

The integration task requires a working Docker-compatible daemon. It builds and
starts the real Identity and Notification artifacts, then checks registration,
encrypted event consumption, SMTP, confirmation, JWT API access and deletion.
It also verifies rollback before ACK, duplicate events, independent accounts,
token transfer, versioned projections, concurrent workers, Redis recovery,
delivery leases and terminal SMTP `UNKNOWN`. Future domain producers use synthetic
contract fixtures; no replacement producers are deployed.

Deployment, channel enablement, operator replay, key rotation and independent
image rollback are in the [production runbook](../../../deploy/production/README.md).
Production requires real SMTP credentials and a verified HTTPS link origin with
the mobile handler. Provider acceptance is recorded as `ACCEPTED`; it does not
prove that a message was displayed or read.

## Identity email delivery

Upgrade the consumer before Identity issues new [mailbox actions](../identity/EMAIL_ACTIONS.md).
Each code contains six ASCII digits, including any leading zeroes. Signup and
password reset messages also include a link that works across devices. The
configured HTTPS origin must handle both these fragments and legacy tokens.
For email changes, the new address receives only a code for manual entry, even
when two-factor authentication is off. After confirmation the old address gets
a notice without a code or link. The integration task verifies these paths
against Mailpit. Retain the updated decoder during rollback until all new jobs
have drained or expired.

## Key compatibility and recovery isolation

Issuer and consumer share `IdentityAccessKeyPolicy`: nonblank signing kid up to
128 characters and at most 16 active/retiring public signing keys in JWKS. Cache
refresh, expiry, URL restrictions and signature validation remain unchanged.

A failed quarantine write, recovery ACK or delayed NAK leaves the message for
broker redelivery and increments `notification.inbox.recovery.failures` without
aborting healthy independent fetched messages. Quarantine must commit before
its ACK. Interruption stops traversal and preserves the thread flag; it is not
converted into an ordinary retry or a poison decision.

## Settings write guarantees

- GET returns the account's current positive version. Only a verified subject
  can change its settings. Deletion blocks even previously accepted commands.
- PATCH requires one UUID Idempotency-Key per user intent and If-Match-Version
  from the observed settings. A new accepted intent consumes that version even
  if its values already match. Conflicting writes cannot both commit.
- An exact retry returns the **current** settings without changing the version,
  scheduling baselines, deadline generation or pending deliveries. Reusing the
  key with another patch or version, or sending a stale new intent, returns
  409 with current settings. Refresh and obtain a new user decision before retrying.
- Command recognition, partial merge and schedule updates commit together.
  A rollback leaves the key available. Account deletion removes command history.
