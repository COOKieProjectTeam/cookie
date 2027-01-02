# User Service

## Progress commit capture

Provision `wal_level=logical`, the capture and replication logins, and
`ops/progress-capture.sql` before the first write. Run a separate User JAR
with `--cookie.user.mode=progress-capture`. It needs
`COOKIE_USER_DATABASE_URL`, `COOKIE_USER_CAPTURE_USER`,
`COOKIE_USER_CAPTURE_PASSWORD`, `COOKIE_USER_REPLICATION_USER`, and
`COOKIE_USER_REPLICATION_PASSWORD`. Keep the capture credentials separate
from the HTTP process. Scope the replication login to the User database
in an isolated PostgreSQL instance.

Progress requests cut and replay through the subjects in `service.yaml`.
Apply the full allowlist to the owner-managed consumer and publisher.
Journal entries cover the profile/timezone, cheat days and the ordered relay of
Health changes for the existing Progress day-cut protocol.

User owns the profile, dietary preferences, allergies, mandatory exclusions
and cheat days. Health owns measurements and all new goal versions.

## Behavioral invariants (implementation contract)

1. Every public operation derives its account exclusively from a verified Identity
   ES256 access token. Caller-supplied identifiers cannot select another account.
2. Activation or the first verified Identity request creates at most one incomplete profile. Deletion and every mutation
   serialize on the same account lock. An append-only deletion tombstone rejects
   valid but stale tokens and prevents late activation/events from restoring data.
   Existing profile reads share the lock and can run concurrently. Missing-profile
   reads release it before exclusive bootstrap, which rechecks deletion.
3. Profile updates compare the supplied version under lock. Concurrent updates
   cannot silently overwrite each other. `Profile.version` reflects only profile
   changes. Goal completion and overrides preserve it. Each successful
   mutation and its outbox events commit together.
4. Only an explicit profile PATCH may edit preferences or allergies. A profile
   saved with age 14 or above, sex, height and activity can resume at HEALTH_GOAL.
   A Health acceptance confirms onboarding once, even when broker delivery is
   reordered. The client can proceed on Health's response independently.
5. Each account can mark up to three distinct CHEAT_DAY dates per calendar month.
   The immutable SQL function user_cheat_day_limit() sets the same limit for
   reads, reservations and constraints. A move within a full month reuses the
   original slot. Only one concurrent request can reserve the last free slot.
   After each account lock, reads, changes and retries recheck the token and signing
   key expiry before accessing the calendar or command receipt.
   The list includes both spent and future days. A move keeps its ID and uses the
   current revision, as does cancellation. A full destination, stale revision,
   duplicate date or late commit leaves every original date and quota intact.
   A pending month returns 503 until WAL capture decides the whole change.
   Run the capture worker before serving mutations and retry 503 with the same key.
   See [ADR 0023](../../../docs/adr/0023-calendar-override-commit.md).
6. Retried commands with the same account, operation and idempotency key return
   the original response. A changed payload with that key conflicts. Evidence is
   deleted with the account. Tombstones still reject subsequent replay.
   Archived
   LOW, MODERATE and HIGH values replay as null, as in the migrated profile.
7. Inbox, lifecycle effects and resulting events share one PostgreSQL transaction;
   broker ACK follows commit. Invalid envelopes are quarantined as metadata only.
8. Outbox publication uses fenced leases and broker acknowledgements. Independent
   events continue after an individual failure, with bounded exponential retry.
9. user.profile.updated is a complete allowlisted snapshot with a positive
   monotonic aggregate_version compatible with Notification. Notification's
   explicitly chosen timezone/locale retain their existing ownership.
10. Runtime grants cannot rewrite/delete lifecycle tombstones or change schema,
    migrations or immutable event payloads. No cross-service database access.
11. The old acceptance and hydration commands only replay stored replies.
    A new key cannot write a goal or change the profile. Prior goal versions
    remain read-only and available to Health through getHealthProfile. Only the
    authenticated health workload may call this operation.
12. User supplies planning safety constraints and dates, Health supplies goals.
    Calendar commit evidence gates planning. Health profile lookup can continue
    before WAL capture catches up, with unavailable calendar dates omitted.
13. health.goal.changed.v1 is applied in command sequence starting at 1 per
    account. A gap commits to a PostgreSQL buffer with the inbox before ACK.
    On a contiguous prefix the counters, completion, outbox and journal commit
    in batches of at most 30 commands (61 facts). Redelivery resumes draining
    even after an inbox hit. Deletion cascades to waiting events. Restore gaps
    from the Health outbox before resuming after retention loss.

## Handoff to Health

PATCH /v1/me/profile saves the profile with its expected version and a UUIDv4
Idempotency-Key. The nextStep field is PROFILE, HEALTH_GOAL or DONE. The
authenticated Health workload reads /internal/v1/health/profile without user
or planning grant headers. Frozen goal histories are requested separately by
includeHistory=true, 100 distinct revision numbers per page. Continue with
afterRevision=nextRevision until the cursor disappears. The snapshot excludes
the current diet and allergies. The User archive cannot serve current goals
after cutover. Use Health for all new reads and writes. Once User receives
the first Health change, both old current endpoints return 409 GOAL_MOVED_TO_HEALTH.
The frozen history and exact legacy command replays remain available.

## Run and migrate

Build: `./gradlew :backend:services:user:bootJar`. Run the resulting
`backend/services/user/build/libs/user.jar` with `COOKIE_USER_DATABASE_URL`,
`COOKIE_USER_DATABASE_USER=user_app`, `COOKIE_USER_DATABASE_PASSWORD`,
`COOKIE_IDENTITY_JWKS_URL`, `COOKIE_IDENTITY_ISSUER`, `COOKIE_IDENTITY_AUDIENCE`.
Use `PORT=8083` when running alongside Identity and Notification locally.
`SPRING_PROFILES_ACTIVE=dev` permits a local HTTP JWKS origin and non-TLS NATS;
production requires TLS, workload `.creds` and JKS broker trust configuration.

Provision a dedicated database owned by a migration role and a non-owner
`user_app` LOGIN role. Run the same artifact with `--cookie.user.mode=migrate`
and `SPRING_FLYWAY_URL`, `SPRING_FLYWAY_USER`, `SPRING_FLYWAY_PASSWORD` before
starting runtime. Migrations apply the explicit runtime grants if `user_app`
exists. If the role is created later, the owner runs
`SELECT user_apply_runtime_grants();`. Runtime has Flyway disabled and must not
receive the owner credential. A failed migration blocks runtime rollout.
Production deployment/ingress is intentionally not activated by this release.
Readiness checks the migrated health_goal_seq column and the V011 release function.
See [ADR 0032](../../../docs/adr/0032-cheat-days-and-travel.md) before upgrading.

### Operator-managed JetStream

With the `COOKIE_EVENTS` stream provisioned, use a NATS CLI context with
consumer administration rights. From the repository root, create the User
durable with the checked-in [consumer configuration](../../../deploy/production/config/user-consumer.json).

```sh
nats consumer add COOKIE_EVENTS --config deploy/production/config/user-consumer.json
```

For an existing durable, update its filters in place to preserve the cursor.

```sh
nats consumer edit COOKIE_EVENTS user-lifecycle-v1 --config deploy/production/config/user-consumer.json
nats consumer info COOKIE_EVENTS user-lifecycle-v1
```

The durable receives Identity activation and deletion requests, Health goal changes and Progress
cut and replay requests. Apply the
[User runtime permissions](../../../deploy/production/config/user-nats-permissions.json)
when issuing the workload credential. They cover every publish subject in
[service.yaml](service.yaml), including the v2 goal
events, plus INFO, NEXT and ACK for the User durable and the User reply inbox.
Use `COOKIE_NATS_PROVISION_LOCAL=false` in User and Health when testing
operator-managed topology. Production always binds to pre-provisioned durables.

## Upgrade and rollback

Run migrations with the dedicated owner. V006 builds two account indexes
inside the Flyway transaction. Reserve a write window for retained outbox and
archived override rows. The migration removes grants to user_app on future
tables and sequences created by this owner, including database-wide defaults.
Check inherited role memberships and defaults of any other owners separately.
Repeat `SELECT user_apply_runtime_grants();` as the migration owner after
creating a late runtime role. The capture role retains its separate policies.

Before cutting over an older installation, drain the previous publisher with
its original subject permissions. V004 archives custom targets and retired
activity categories. V005 introduces the Progress journal. Run this check
under the owner before enabling writers or Progress on a populated database.

```sql
SELECT count(*) AS missing_baselines
FROM profiles p
WHERE NOT EXISTS (
    SELECT 1 FROM progress_source_facts f
    WHERE f.user_id = p.user_id AND f.source_seq = 1
      AND f.envelope->>'event_type' = 'user.profile.updated'
      AND f.envelope->'payload'->>'baseline' = 'true'
);
```

A nonzero count requires reconciliation with the original history before
enabling Progress. An empty WAL slot cannot reconstruct a pre-V005 commit.
Do not fabricate commit times, reset sequences or rewrite historical payloads.
Check the replication slot and cursor against the recovery point. See
[Progress recovery](../progress/ops/recovery.md).

V009 requires a coordinated writer cutover with Health. Block both acceptance
routes and drain the old protocol before migration. Pending work or unpublished
assessment requests block V009. The migration keeps goal history and upgrades
stored command replies. See the [cutover and recovery procedure](../../../docs/adr/0030-synchronous-goal-acceptance.md#cutover-and-recovery).
Keep inbox evidence, command receipts and deletion tombstones intact.

[V010](../../../docs/adr/0031-health-goals.md) freezes old histories. Stop old writers and drain initial weights before
migrating. Update the durable filter and remove the initial-weight publish grant
before enabling new writes. Restore the coordinated checkpoint for rollback.
User no longer requires Health signing or encryption keys.

## Operational limits

No Redis or shared database is used. JDBC pool max 12, connection acquisition 2s,
validation 1s, statement timeout 5s, lock timeout 2s, socket timeout 10s. HTTP
request bodies are bounded to 16KiB. JWKS complete request 3s, connection 2s,
response 64KiB, cache 5min, refresh minimum interval 30s. API auth failures are 401;
unavailable/expired key source is 503. Responses use Cache-Control: no-store.
User and Notification share the platform verifier and bounded JWKS source. A
single refresh owns the network fetch; other requests can use still-valid keys
or return 503 promptly if the required key is unavailable. JWT and cache expiry
are checked against the time after discovery completes.

Profile reads check deletion under a shared account lock. Calendar reads use
the exclusive lock because a proven skipped date can release a reservation. Missing profiles are initialized under the exclusive lock
from the authenticated JWT, so activation stream retention cannot strand old
active accounts. Lazy bootstrap defaults to UTC and ru. A late activation
with an English registration locale (for example en-GB) can still change
ru to en and advance the profile version, even after onboarding or a timezone
edit. An explicit language choice, including ru, is preserved. If the version
changes between preview and confirmation, request a fresh assessment with
the updated profile after 409 NEEDS_NEW_PREVIEW. Notification owns its
scheduling timezone.
Bootstrap is immediate; `PROFILE_NOT_READY` is not an API state.

User and Notification share NATS connection validation/lifecycle and the pull
consumer runner. TLS credentials and truststores must be readable regular files.
Transient inbox failures retry with equal jitter between half and all of
`min(2^min(deliveredCount,9),300)` seconds. Quarantine, ACK or NAK failure cannot
abort an independent item in the fetched batch; a replaced connection rebinds
the subscription. Event handlers and quarantine storage remain service-owned.

`cookie.user.outbox.pending`, `cookie.user.outbox.oldest.age.seconds`, inbox/outbox
failure counters and quarantine count expose degraded delivery. Monitor
`cookie.user.inbox.recovery.failures` and `cookie.user.outbox.recovery.failures`
for failures while handling another failure. A stale claim cannot increment
the published count. Metrics health=0
means cached values are stale. Published payloads, inbox and quarantine are retained
conservatively; operator maintenance must preserve at least 30 days of inbox metadata
and must never remove tombstones. No retention claim implies unlimited broker replay.

## Events

User domain events use aggregate_type=user, aggregate_id=userId and positive
monotonic aggregate_version. Progress commit, cut and replay envelopes carry
protocol cursors or a placeholder version. They do not advance the profile. Health projections use v2 for nutrition and v1 for water. Cheat-day changes use v3. Profile uses v1. `user.profile.updated` contains only userId,
changedFields, timezone, locale, onboardingCompleted, baseline, goalRevision,
hasAcceptedGoal and sourceSeq. Birth date, diet and allergies stay off this event.
Goal changes carry the immutable outcome, inclusive ranges, effective date,
revision and policy version. Override changes carry the date and CHEAT_DAY or
explicit null on deletion. Hydration changes
carry id, revision, targetMl and effectiveFrom. Health relays include healthOwned=true and may clear the target with null. Each Progress fact includes
sourceSeq. Consumers compare versions; delivery may reorder.
The account-wide `aggregate_version` orders User domain events independently of
`profile_version`, `goal_revision` and `hydration_revision`. Migration V003
preserves existing profile versions and seeds counters from retained revisions
and events; existing revision numbers are never rewritten.

## Evidence

`UserPersistenceIntegrationTest`: real PostgreSQL and actual user_app grants,
concurrent optimistic writes/cheat-day/idempotency, history, isolation, deletion,
late replay, rollback and reviewer regression for immutable evidence.
`UserRuntimeIntegrationTest`: actual User Spring HTTP runtime, PostgreSQL, JetStream,
two signed fixture users, strict binding, broker pause/recovery, durable events and
quarantine, inbox-confirmed lifecycle processing, deletion/stale JWT rejection,
numeric contract replay and real User → Notification locale propagation.
`UserMigrationIntegrationTest` executes the migration JAR on a V2 database with
representative revisions, preserves version continuity and converges existing
broad runtime grants.
JWKS and Identity lifecycle producer are fixtures: this is **not** full
Identity E2E. `IdentityTokensTest` verifies token profile/cache failures;
`UserDomainTest` verifies quantity/patch/override boundaries.
`UserContractTest` compares locale and numeric boundary acceptance in the public
request/response schemas with the domain, including redundant trailing zeros.

## Обязательные исключения ингредиентов

GET /v1/me/ingredient-exclusions возвращает planningRevision и excludedIngredientIds.
PATCH по тому же адресу заменяет список целиком. Передавайте текущую ревизию
в expectedRevision, новый список из максимум 256 разных UUID ингредиентов Recipe
и UUIDv4 Idempotency-Key. Пустой список снимает все исключения. Порядок ID не влияет
на результат повтора. При конфликте ревизии обновите снимок перед новой командой.

В одной транзакции под блокировкой аккаунта User проверяет срок доступа и версию,
сохраняет список, повышает ревизию и записывает ответ для повторов. Ревизия общая
с профилем, принятыми целями и подтверждёнными читдеями. Изменение исключений
сохраняет версию профиля. Удаление аккаунта очищает список и квитанции.

Один и тот же список входит в safety для обычного и фонового планирования
и в getCookingRestrictions для Recipe. Исключения действуют и при ручном выборе.
Шаблон приёмов пищи и предпочтения для подбора блюд хранит Meal Planner.

Внутренние операции требуют COOKIE_WORKLOAD_ISSUER и COOKIE_WORKLOAD_JWKS_PATH.
Для фонового чтения дополнительно нужны COOKIE_PLANNING_ISSUER и COOKIE_PLANNING_JWKS_PATH.
Используйте разные HTTPS issuer и отдельные файлы открытых ключей. При отсутствии конфигурации
соответствующее чтение закрыто. Получение снимка не создаёт профиль и не публикует событие.
При CALENDAR_PENDING повторите чтение после подтверждения журнала WAL.

## Travel and monthly quota

A reservation counts until the next actual opening proves the date never
opened. Month reads and reservations use the same certified profile history
and exclusive account lock. A release must match the original account, month,
date and slot. The original decision and command receipt remain immutable.
A reused slot is never released by the old date. An opened day always keeps
its boundaries, even without diary entries or during a timezone change.
