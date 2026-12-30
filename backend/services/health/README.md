# Health Data Service

Manual, onboarding and imported weight writes carry the UTC offset of the
measurement location in minutes. Health derives and stores the local date
before normalizing the instant. Offset corrections are part of the weight
revision and signed assessment input. Weight v2 carries the stable date and
source. Account activation and connection transitions emit a versioned count
of active connections, independent of the presence of measurements.

Health owns weight, daily activity and nutrition assessments. See the
[accepted policy and invariants](../../../docs/adr/0016-health-data-service.md).
User accepts the signed result synchronously. See [ADR 0030](../../../docs/adr/0030-synchronous-goal-acceptance.md).

## Assessment guarantees

1. A preview calculates once and writes no measurement. Health signs the
   exact recommendation, input hash, owner, purpose, versions and local date.
   The receipt expires within 30 minutes or at local midnight, whichever is
   earlier. A maintenance suggestion requires a separate preview.
2. Only INITIAL binds a first measurement. Health verifies the encrypted
   command and signed measurement at the time User accepted it, including
   its offset. Broker delay and later policy releases do not change the goal.
3. Health commits the inbox, the first weight and its v2 change event together.
   A duplicate never overwrites a corrected weight or restores a deleted one.
   Account deletion prevents late delivery from restoring any measurements.
   RECALC creates no measurement, even when the submitted weight changes.
4. Account activation and deletion keep their own JetStream delivery capacity.
   Missing decryption keys can delay initial weights without consuming any
   lifecycle ACK slots. Restoring the keys must not revive erased data.
5. A successful preview fits User's 8192-character receipt limit. Before
   committing onboarding User checks the complete serialized weight event
   against Health's 65536-byte limit. Oversize output fails with HTTP 503.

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
Health role may publish its three descriptor subjects. It can inspect, pull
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

## Assessment keys

Health uses an ES256 private JWK with a `kid` at `COOKIE_HEALTH_RECEIPT_KEY_PATH`.
User and Health use the corresponding public JWKS at
`COOKIE_HEALTH_RECEIPT_VERIFICATION_KEYS`. Mount the RSA-OAEP-256 private JWKS
only in Health at `COOKIE_HEALTH_ASSESSMENT_DECRYPTION_KEYS`. User encrypts
first weights using the corresponding `COOKIE_HEALTH_ASSESSMENT_ENCRYPTION_KEYS`
public JWKS. Every signing, verification, encryption and decryption key needs
a nonblank `kid` of at most 128 UTF-8 bytes without control characters.
Validate the new key set before rotation. Order the active encryption key
first. Keep verification and
decryption keys until receipts expire and all related outbox, broker and
recovery messages have drained. Development can use an ephemeral signing
key for preview-only smoke tests.

Provision the [lifecycle durable](../../../deploy/production/config/health-consumer.json),
[initial weight durable](../../../deploy/production/config/health-initial-weight-consumer.json)
and [runtime permissions](../../../deploy/production/config/health-nats-permissions.json)
before enabling onboarding. Each consumer has a separate pull loop and 100
pending ACK slots. Monitor delivery lag and unacknowledged messages per durable.
If weights stall during rotation, restore the required keys and allow retries.
For existing environments follow the
[coordinated cutover](../../../docs/adr/0030-synchronous-goal-acceptance.md#cutover-and-recovery).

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
