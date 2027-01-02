# Health Data Service

Manual, onboarding and imported weight writes carry the UTC offset of the
measurement location in minutes. Health derives and stores the local date
before normalizing the instant. Offset corrections are part of the weight
revision and signed assessment input. Weight v2 carries the stable date and
source. Account activation and connection transitions emit a versioned count
of active connections, independent of the presence of measurements.

Health owns observations, calculation, accepted nutrition and voluntary plain-water goals.
[ADR 0031](../../../docs/adr/0031-health-goals.md) replaces the User receipt protocol.

## Assessment guarantees

1. An authenticated preview uses the saved User profile and the latest usable measured
   weight. It writes nothing. The local proof binds the owner, input, result, profile,
   policy, goal and measurement revisions, and expires within 30 minutes or at midnight.
2. A new acceptance repeats validation. Under the exclusive account lock Health commits
   immutable versions, any first measurement, command reply and outbox together.
   A retry returns that reply even during a User outage. No command updates a profile.
3. No numbers requires explicit consent. A failure to read User is retryable.
   Planner cannot generate from a paused goal. Reaching a target never starts maintenance.
4. Goal and hydration revisions are independent. Events share one gap-free per-account
   sequence. A delayed onboarding projection never blocks the successful caller.
5. The same lock protects deletion, account reads and inbox processing. Erasure keeps
   the tombstone. Deleted weights and archived special diets are never reactivated.

## Local operation

Build with `./gradlew :backend:services:health:bootJar`. Configure a dedicated
PostgreSQL database and create the non-owner role `health_app` before migrating.
Use `SPRING_FLYWAY_URL`, `SPRING_FLYWAY_USER` and `SPRING_FLYWAY_PASSWORD` with
`java -jar backend/services/health/build/libs/health.jar --cookie.health.mode=migrate`.
If provisioning the runtime role later, the owner calls
`SELECT health_apply_runtime_grants()`.

Run the same JAR without the mode flag as `health_app`. Configure
`COOKIE_HEALTH_DATABASE_URL`, `COOKIE_HEALTH_DATABASE_USER` and
`COOKIE_HEALTH_DATABASE_PASSWORD`. Use `SPRING_PROFILES_ACTIVE=dev` locally,
point `COOKIE_IDENTITY_JWKS_URL` at the local Identity instance and set
`COOKIE_NATS_URL` to a JetStream broker. Set `COOKIE_NATS_PROVISION_LOCAL=false` in Health and
User when an administrator provisions streams and durables separately. The
Health role may publish its four descriptor subjects. It can inspect, pull
and acknowledge only `health-lifecycle-v1` and `health-initial-weight-v1` and
subscribe to `_INBOX.cookie.health.>`. User uses its own durable and inbox. Infrastructure
provisions exact publish subjects from service descriptors. Health listens on 8084 by default.
Readiness requires migrated PostgreSQL and a usable Identity key set. Only
the direct operator listener exposes `/healthz` and `/readyz`.

To use the local edge, start Identity on 8080, User on 8083 and Health on 8084.
Run Caddy with the local config:

```bash
docker run --rm --add-host=host.docker.internal:host-gateway -p 127.0.0.1:8085:8085 \
  -v "$PWD/deploy/docker/health.Caddyfile:/etc/caddy/Caddyfile:ro" caddy:2
curl --fail http://localhost:8085/v1/health/weight -H "Authorization: Bearer $COOKIE_ACCESS_TOKEN"
```

## Goal dependencies and key rotation

Set `COOKIE_HEALTH_USER_ORIGIN` and `COOKIE_HEALTH_USER_TOKEN_PATH`. Rotate the
short-lived workload JWT for subject `health` and audience `user` atomically.
User validates it with `COOKIE_WORKLOAD_ISSUER` and `COOKIE_WORKLOAD_JWKS_PATH`.
Configure `COOKIE_HEALTH_WORKLOADISSUER`, `COOKIE_HEALTH_WORKLOADJWKSPATH`,
`COOKIE_HEALTH_PLANNINGISSUER` and `COOKIE_HEALTH_PLANNINGJWKSPATH` in Health
for delegated and scheduled planning. Use distinct issuers and key sets.
See the [local example](../../../deploy/docker/meal-planner.compose.yaml).

Mount the same active ES256 private JWK with a unique `kid` on all Health
replicas at `COOKIE_HEALTH_RECEIPT_KEY_PATH`. Rotation invalidates outstanding
previews. A committed retry still returns the stored response. Development
may use an ephemeral key. Only Health needs the old public verification JWKS
at `COOKIE_HEALTH_RECEIPT_VERIFICATION_KEYS` and the RSA-OAEP-256 private JWKS
at `COOKIE_HEALTH_ASSESSMENT_DECRYPTION_KEYS` for the retained first-weight
consumer. Keep legacy keys available through replay and recovery.

Provision the [lifecycle durable](../../../deploy/production/config/health-consumer.json),
[initial weight durable](../../../deploy/production/config/health-initial-weight-consumer.json)
and [runtime permissions](../../../deploy/production/config/health-nats-permissions.json)
before enabling onboarding. Each consumer has a separate pull loop and 100
pending ACK slots. Monitor delivery lag and unacknowledged messages per durable.
If weights stall during rotation, restore the required keys and allow retries.
For existing environments follow the
[coordinated cutover](../../../docs/adr/0031-health-goals.md).

## Imports

Use UUIDv4 Idempotency-Key for mutations. An exact replay of a committed import
sequence uses its original key. Persist the complete request before sending it.
After 30 days a replay returns a minimal acknowledgement. Resume with the
existing connection ID only if the client can establish that it is the same
platform store. Start new writes in the returned generation. A single batch
accepts 1–100 operations and up to 256 KiB. An invalid operation rolls back the
batch. Deleted weight identities remain terminal until the connection is purged.
Disconnection preserves history.

An activity snapshot replaces both metrics for its local day. An omitted or
explicitly null metric is unknown. Zero is a known value. For a day without
an assignment, the highest primary revision whose effective instant has passed
and whose start date covers the day supplies the source and timezone. Later
imports keep that assignment, including after a change of timezone.

## Verification

```bash
./gradlew :backend:services:health:check :backend:services:health:integrationTest
```

Integration tests require Docker. They use a non-owner runtime role and
exercise batch rollback, fencing, cleanup, ownership, deletion and publication
against PostgreSQL and JetStream.
