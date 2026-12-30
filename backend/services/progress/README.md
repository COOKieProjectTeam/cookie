# Progress Service

Progress owns diary, weight and achievement projections in its PostgreSQL
database. See [ADR 0017](../../../docs/adr/0017-progress-day-boundaries.md)
for commit evidence, ownership and calendar semantics.

- Inbox and projections commit together under an account lock. A source's
  sequence advances across complete commit groups only.
- A delayed event may correct a displayed fact after closing. A confirmed
  result remains immutable and counts once per account and calendar date.
- Closing waits for User and Nutrition evidence. Health and Notification
  are independent of achievement certification.
- Each committed broker message has one receipt per stream position and
  broker generation. Normal retention of a verified interval, including
  subjects outside the durable, permits reads. Missing receipts or an
  expired interval without evidence require operator reconciliation.
- Food coverage and calorie reminders require at least one recorded food item.
  Removing the last item retracts intake evidence. A logged zero-calorie item
  still contributes a known zero when its timezone matches the open day.
- An incomplete User or Nutrition group can hide calorie intake but cannot
  clear the last confirmed water total for the open date and zone. The snapshot
  uses the latest confirmed water and effective target from their respective
  sources. Confirmed corrections and deletions replace that day's water.
- Progress keeps the full water total. When hourly volumes are available and a
  goal is met, the Notification snapshot includes `water.reminderSuppressionFrom`.
  The first drink of the hour that reaches the goal starts a two-hour quiet
  interval covering the rest of that hour. Moving drinks can therefore change
  reminder timing even when the daily total stays the same.
- Account deletion uses the same locks as writes, workers and authenticated
  reads. Data erasure and the deletion tombstone commit together.

Domain tests run with `./gradlew :backend:services:progress:domain:test`.
Run the PostgreSQL tests with `./gradlew :backend:services:progress:integrationTest`.

## Local runtime

Build the service with `./gradlew :backend:services:progress:bootJar`.
The local Compose overlay provisions an owned database, runs migrations,
and gives public Progress routes a loopback ingress on port 8086.

```bash
docker compose -f deploy/docker/compose.yaml -f deploy/docker/progress.compose.yaml up --build progress-gateway
```

Run User and Nutrition with their separate capture workers, and join them
and Health to the same JetStream stream to populate the projection. See the
owner READMEs for slot initialization and credentials. Public reads use
Identity access JWTs. The gateway allows only the three public Progress
routes. Probes belong to the service network.

## Mobile BFF

The generated JVM client is in `backend/clients/progress`. It targets
`GET /internal/v1/progress/today` directly and sets two-second connection
and read timeouts. Configure `COOKIE_PROGRESS_WORKLOAD_ISSUER` and
`COOKIE_PROGRESS_WORKLOAD_JWKS_PATH` on the callee. Use independent
short-lived ES256 `workload+jwt` credentials for subject `mobile_bff` and
audience `progress`. Forward the delegated Identity access JWT separately.
The internal endpoint stays within the operator/service network.

See [recovery and operations](ops/recovery.md) for owner cut/replay, broker
retention and the read guard. Run the process acceptance path with
`./gradlew :backend:services:progress:processE2e`.
