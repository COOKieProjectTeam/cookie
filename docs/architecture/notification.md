# Notification Service

Notification owns email/push delivery, devices, preferences and reminder state.
Its runtime has independent API, consumer, scheduler and delivery roles in one
deployable application. PostgreSQL is authoritative; Redis is recoverable.

## Public API

`contracts/openapi/public/notification.yaml` generates server interfaces/models
and the active mobile client. The operations are `registerDevice`,
`unregisterDevice`, `unregisterDeviceByRegistrationId`, `getNotificationSettings` and `updateNotificationSettings` under
`/v1/notifications`. Only a verified Identity JWT `sub` selects an account.
Probes remain `/healthz` and `/readyz` outside the public API/gateway.

Use an installation UUID as `deviceId` and save the returned `PushDevice.id`.
Registration now rejects IDs outside the contract's single literal ASCII path
segment, including slashes, escapes, matrix parameters and dot segments.
The existing `DELETE /devices/{deviceId}` still accepts legacy client IDs.
For a previously registered ID that cannot be routed, use
`DELETE /device-registrations/{registrationId}` with the server UUID.
Both methods require the account lock and verify ownership. Missing and
other-account registrations return 404. Removing a registration prevents
subsequent submissions for the old binding.

GET lazily creates default settings unless a deletion tombstone exists. PATCH
merges supplied nested fields and rejects unknown fields, scalar type coercion,
empty sections, explicit nulls, invalid
IANA timezones, invalid `HH:mm` times and food intervals outside 1..10080 minutes.
Timezone is absent until explicitly set; all scheduled push remains paused until
then. Locale supports `ru` and `en`, with Russian fallback. Devices are scoped to
their account, and an enabled FCM token is bound to only one account across both
platforms at a
time. Both IOS and ANDROID register opaque, case-sensitive FCM registration tokens;
tokens are never lowercased, including hexadecimal-looking strings. A trigger-maintained
SHA-256 digest bounds the unique index entry while preserving the 4096-character
API limit. Migration V006 disables existing IOS APNs registrations and cancels their
active push jobs; the client must re-register with an FCM token. Android registrations
are preserved. Invalid-token provider responses are conditional on the submitted token
revision, so a delayed response cannot disable a newly registered token.

Android and iOS mobile apps must obtain Firebase Messaging registration tokens,
register them after sign-in and token refresh, and request OS notification permission.
The generated client exposes the device/settings API; native push SDK integration
is a separate mobile prerequisite. For iOS, upload the Apple APNs authentication key
to the Firebase project. Notification stores only FCM credentials and sends both
platforms through FCM HTTP v1; Firebase delivers the iOS message through APNs.

### Editing settings across devices

Read `version` with GET and send it as `If-Match-Version` on PATCH. Generate
one UUID `Idempotency-Key` per user action. Keep the same account, key,
version and partial body across transport retries. The response always
describes the current snapshot at the time of the operation. Clients should
ignore older responses if they have already seen a higher version.

Under the account lock, a recognized retry returns 200 without touching
settings, jobs, deadlines or Redis. A key reused with another version or
different supplied fields, or an unrecognized command against a different
version, returns 409 with current settings. Show them before accepting a new
user action. Never automatically rebase a stale action. Each accepted action
advances the version once, even when values already match. An actual change to
the default locale from User also advances it. Delivery timestamps have no effect.

Migration V011 starts existing rows at version 1 without resetting schedules.
The same transaction records the account-scoped command UUID, expected version
and digest of normalized patch fields. Receipts live until settings are deleted
by account erasure. The runtime can select and insert receipts only. The key
cannot be reconstructed from a legacy PATCH, so missing headers return 400.
See the [rollout requirements](../../deploy/production/README.md).

## Reminder rules

Defaults enable each type, with food inactivity 240 minutes, water inactivity
120 minutes, weigh time 08:00, and quiet hours `[23:00,08:00)`. Equal quiet start/end
disables the quiet interval. First timezone configuration records a scheduling
baseline; existing historical records never trigger an immediate catch-up burst.

- Meal Planner uses one occurrence per user, kind and cycle key. The
  `mealPlanner.enabled` setting gates `FIRST_PLAN_READY`, `NEXT_PLAN_READY` and
  `PLAN_GENERATION_FAILED`. The first week also needs a separate opt-in in
  Meal Planner. Notification sends no prompt to approve a menu.
  Meal Planner supplies the UTC delivery window. Quiet hours may defer a push
  within that window. Before submission, Notification verifies the current
  setting and active intent. A newer cancellation supersedes older snapshots.
- Food: one occurrence per latest-meal cycle; changing the same meal time moves
  a pending deadline, and a newer latest meal starts another cycle. With no meals,
  one initial cycle starts from scheduling activation. A fully unsent cancelled
  occurrence can resume at the corrected deadline with the same delivery IDs;
  recorded submission evidence prevents a delivered cycle from being rearmed.
- Water: at least two hours since the latest water activity/reminder. Quiet hours
  and outages coalesce missed reminders into one current occurrence. A matching
  Progress snapshot with consumed water at or above the positive target suppresses
  reminders from `water.reminderSuppressionFrom` when supplied. An unknown target
  leaves generic water reminders enabled.
  Queue reservation and actual provider submission have separate timestamps:
  delayed delivery moves the next reminder at least two hours forward. Fanout
  to other devices of the same occurrence is allowed.
- Weigh: once per local date at the selected time, unless an extant measurement
  belongs to that date. Previous dates are not caught up.
- Calories exceeded: once per local date when known consumption exceeds the
  effective upper bound and the date is eligible for goal warnings.
- Calories under target: independently once per date from 20:00 when known
  consumption falls below the effective lower bound. Unknown consumption,
  no goal, mixed-zone diary data and cheat days suppress warnings.

Food/water use elapsed UTC durations; daily schedules and quiet hours use the
chosen IANA zone. A DST gap uses the first valid instant after the gap, an overlap
uses its first occurrence. Timezone changes recalculate future local deadlines
without resetting inactivity; daily deduplication does not include timezone.
The settings transaction also recalculates queued daily job expiry at midnight
in the new zone. Naturally expired, entirely unsent daily jobs may resume only
while their occurrence date is current; submitted/accepted work is never reopened.
Workers read the current expiry under the account lock before submission/retry.
Changing quiet hours or timezone makes pending pushes deferred for `QUIET_HOURS`
due for revalidation. A daily job reopened after natural expiry uses the last
attempt to identify this deferral. Other retry deadlines and active leases stay intact.
Delivery rechecks current preferences, quiet hours, token ownership/revision,
deletion and relevant projections. Invalidated diary data cancels pending pushes.
Fully unsent cancelled daily occurrences can resume when a correction makes them
eligible again on the same local date, reusing their occurrence and delivery IDs.
Submission evidence prevents rearming after provider submission. Daily reminders
never cross into another local date.

## Event contracts

All subjects use `cookie.events.<event_type>.v1`. Every message validates its
envelope, expected producer and matching subject before use. Unknown additive
payload fields are ignored. Required Identity events retain their existing shape:
activation, deletion request and encrypted email request. Other events require
positive monotonic `aggregate_version` and the following full snapshots:

| Event | Required Notification data |
|---|---|
| `meal.plan.notification.changed` | `userId,intentId,kind,cycleKey,notBefore,expiresAt,active` from `meal_planner`. Aggregate ID and version identify the intent and its revision. |
| `user.profile.updated` | `userId`; locale updates affect defaults, not an explicitly chosen locale; settings timezone stays authoritative |
| `nutrition.meal.created/updated` | `mealId,userId,eatenAt`; version belongs to the meal |
| `nutrition.meal.deleted` | `mealId,userId`; higher-version tombstone |
| `nutrition.water.changed` | `userId,localDate,totalMl,lastConsumedAt` and optional `hourlyConsumptionTimes,hourlyConsumptionMl`. Notification keeps the times. Progress uses both arrays. |
| `health.weight.changed` | `measurementId,userId,deleted`; live measurements also contain `measuredAt,valueKg` |
| `progress.day.updated` | `userId,localDate,timezone,calories,water`; version belongs to the daily snapshot |

Nutrition supplies the first and last drink of each occupied UTC hour, sorted
and deduplicated. Every intermediate drink's two-hour silence period is covered
by the two endpoints. Planning and pre-submission checks ignore future entries
until their time arrives. A later snapshot replaces the entire day, including
after a correction or deletion. Deploy Notification, then Progress, then Nutrition.
Older snapshots retain only `lastConsumedAt` until the next update for that day.

Progress v2 `calories` contains `consumed,goalState,goalId,goalRevision,low,high,cheatDay`.
Calorie warnings use the inclusive range. Over-limit is strictly greater than
the upper bound; under-limit is strictly less than the lower bound at or after
20:00 local time. An absent goal, cheat day or unknown total suppresses calorie
warnings. Older v1 progress snapshots contribute water without calorie warnings;
a v1 message cannot replace a v2 daily projection.
Progress `water` contains `consumedMl,targetMl`. Each field is present, with explicit
null for unknown values. The daily total includes future entries. With hourly amounts,
Progress v2 also supplies `reminderSuppressionFrom` when the target is met. It is
the first drink in the first UTC hour whose cumulative total reaches the target.
The first drink already blocks reminders for two hours, covering every later drink
in that hour. This keeps reminders eligible before a future drink and works even
when Progress arrives first. Retiming can change this instant without changing the
daily total. Without the field, the previous daily-total rule applies.
Negative quantities are invalid. Only a snapshot matching Notification's timezone
and current local date can drive goal warnings or water-goal suppression. There is
no arbitrary freshness timeout on an otherwise valid same-day snapshot. Future
Progress integration must provide a matching daily projection; Notification cannot
recalculate another service's timezone-dependent totals itself.

Store only minimal allowlisted projection fields, not dishes, health values or
arbitrary event payloads. Ignore older/equal versions and retain entity tombstones.
Deletion serializes with user updates, removes owned data, cancels pending jobs and
retains a minimal lifecycle tombstone against late replay. Existing Identity JWTs
may remain valid until expiry; the local tombstone closes Notification access once
the deletion event is received. An already submitted provider request cannot be
recalled. After a missed deletion, Identity periodically replays pending requests
through JetStream from its durable ledger. Delivery can continue until local
processing commits. See [reconciliation and its limits](../adr/0020-deletion-reconciliation.md).

## Reliability and operations

Inbox uniqueness is `(consumer_name,event_id)`. Ingestion atomically updates the
inbox, projections and schedules/jobs, then acknowledges JetStream. Providers and
Redis are never called inside that transaction. Metadata-only quarantine is
operator-visible, with separately authorized original-message replay; runtime
credentials cannot fetch arbitrary messages from the shared stream.

Redis `cookie:notification:reminder_deadlines` stores opaque deadline identifiers
and versions. Startup/reconnect and bounded periodic reconciliation rebuild it.
A PostgreSQL overdue sweep reads up to 100 deadlines every 30 seconds in addition
to the 100 Redis hints per tick. When both batches contain an account, its
PostgreSQL generation takes precedence. Workers recheck authoritative deadlines
and occurrence uniqueness before issuing work.

Push delivery waits up to two seconds for each account and token lock. A timeout
acquiring either lock rolls back the transaction before submission. The worker
then releases its claim and schedules a one-second retry (`PUSH_LOCK_BUSY`) using
the current lease token. This deferral does not count as a provider failure.
After FCM authentication the worker checks the lease, owner, diary, expiry,
water interval and quiet hours again under the same locks before recording
submission. A quiet-hours deferral, cancellation or expiry sends no push and
leaves the provider retry budget intact.
Recovery of expired leases commits before the separate history cleanup transaction.
A failed cleanup cannot undo an SMTP transition to `UNKNOWN` or strand a reclaimed job.

SMTP uses mandatory production STARTTLS, certificate/hostname checks, one recipient
and a stable Message-ID. Only proven pre-submission failures/negative transient
replies can retry. Ambiguous submission is terminal `UNKNOWN`; replay never resets
it. FCM is the sole bounded push adapter for Android and iOS. Its platform-specific
payload preserves Android TTL/tag and Apple expiration/collapse ID. FCM honors
`Retry-After` as seconds or an HTTP date, with a one-minute minimum for throttling,
a ten-second minimum for server errors and a one-day maximum.
An HTTP 403 with a typed `SENDER_ID_MISMATCH` fails only that job and leaves the
registration enabled. General FCM authentication failures pause both platforms.
Apple credential failures pause only iOS, keeping Android delivery available.
Neither authentication failure disables the device.
`UNREGISTERED` disables only the submitted token revision.
Only retryable provider failures consume the persistent ten-failure budget and
advance exponential backoff. Queue claims, unavailable channels, authentication or
key outages, quiet hours and water-interval deferrals do not consume that budget.
Provider acceptance does not prove display or reading. Templates never put diary
details into push payloads, logs or broker headers.

### Identity mailbox actions

The subject remains `cookie.events.notification.email.requested.v1`. Its payload
contains the existing `EMAIL_VERIFICATION` template family, `encryptedPayload`
and `expiresAt`. Keep the recipient and action inside the encrypted body. The
historical field `registrationAttemptId` must match the envelope aggregate ID.
A legacy `registration_attempt` contains a token with no action. The existing
`#token` link still requires the original client proof.

New `email_action` events use their event ID as the aggregate ID. An encrypted
`signup`, `reset` or `change` action requires a string of six ASCII digits.
All three messages show the code for manual entry. Only signup and reset
include a link with `action`, `challengeId` and `code` in the fragment. A change
message goes to the proposed address without a link or challenge ID.
These jobs expire after 15 minutes. A `login`,
`password_changed`, `email_changed` or `factor_changed` action is a link-free
notice with no code and a 24-hour delivery deadline. Reject mixed legacy and
action proofs, malformed codes and unknown actions. Upgrade all workers before
Identity begins producing these events and retain the compatible decoder
through rollback. See [Identity email actions](../../backend/services/identity/EMAIL_ACTIONS.md).

JWE decrypts only in memory, requires the Identity RSA-OAEP-256/A256GCM profile,
matching attempt/expiry metadata, and accepts active/retiring keys by `kid`.
An unavailable decryption key defers only the affected job for 60 seconds and
does not pause the SMTP channel or consume the provider retry budget.
Terminal email jobs erase ciphertext. Secret mounts and key rotation procedures
are documented in the production runbook. JWKS retrieval uses a configured origin,
no redirects/token-controlled key URLs, a five-minute cache and bounded refresh.
Missing usable keys gives `503`; invalid credentials give `401`.
User and Notification share this verifier in starter-web. One refresh owns the
network call; other requests use still-valid cached keys or return `503` promptly
when their key is unavailable. Token and cache expiry are checked after discovery.
Their NATS adapters also share connection validation/lifecycle and a pull runner
with per-item recovery isolation and exponential equal jitter capped at 300s.

Deployment completes migrations in a separate one-shot process before starting
the production runtime. Readiness requires PostgreSQL, validated configuration,
usable Identity signing keys and the mounted Notification decryption key ring.
Redis, NATS and provider outages leave readiness available while their durable
backlogs and error metrics expose the degradation.

Metrics distinguish ingest failures/quarantine, scheduler lag, Redis errors,
provider outcomes, UNKNOWN SMTP and delivery backlog. Grafana remains the target
UI; selecting/deploying telemetry backends is a separate architectural decision.
Initial alerts should include `cookie.notification.delivery.unknown > 0`,
`cookie.notification.delivery.oldest.age.seconds > 60`, growing failed/attempt
counts and `cookie.notification.delivery.metrics.healthy = 0`; tune the backlog
threshold against actual load and provider rate limits.
Scheduler backlog/age is exposed as `cookie.notification.scheduler.overdue` and
`cookie.notification.scheduler.oldest.age.seconds`; NATS reports `pending`,
`unacknowledged` and `healthy` under `cookie.notification.nats`. A zero health
gauge makes the associated last known backlog value stale, not an empty queue.
The real Identity flow is integration-tested; future domain producers are covered
by contract fixtures until their implementation exists.

Runtime database permissions use explicit table grants. Account tombstones are
append-only; Flyway history and future tables receive no runtime grants.
Quarantine payload metadata is immutable to runtime: it can insert the allowlisted
columns and delete only records older than 30 days, enforced by row-level security.
The separately authorized `notification_replay` role may update only replay
bookkeeping columns. Provisioning reapplies the V008 policy and V011 receipt grants.

Production runtime and operator replay have Flyway disabled and receive no
schema-owner credential. The candidate image runs an isolated migration process
only after old Notification workers stop. Failure blocks new runtime startup;
recovery terminates an interrupted migration before restoring the previous runtime.
Replay mounts only its operator DB/broker credentials and TLS trust material.
