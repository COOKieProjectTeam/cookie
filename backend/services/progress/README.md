# Progress Service

Progress owns diary, weight and achievement projections in its PostgreSQL
database. See [ADR 0017](../../../docs/adr/0017-progress-day-boundaries.md)
for commit evidence, ownership and calendar semantics. Follow
[ADR 0033](../../../docs/adr/0033-diary-streak.md) for the two-opening
window, the required Nutrition admission checks and marker rollout.

- Inbox and projections commit together under an account lock. A source's
  sequence advances across complete commit groups only.
- One ordinary diary date earns one credit iff its latest complete Nutrition
  v3 snapshot has `hasFoodEntries`. A zero-calorie item counts. Water, plans,
  cooking and numeric targets do not decide the streak. A move changes both
  dates together. Removing today's last item restores yesterday's length.
- Calendar close pins the goal, intake for macro statistics and cheat mark.
  The last two actual openings remain correctable for streaks. A repeat or
  travel skip never advances that window. At the third opening, certify the
  Nutrition marker prefix including admitted writes and persist the oldest
  result and streak base once. Gaps suspend scoring until replay catches up.
  Older results (including pre-upgrade rows) are never reopened.
- A cheat day freezes both streaks even if all
  macros are met. The preview and final result report `CHEAT_DAY_FROZEN`,
  zero credit and the observed `macrosMet` value. Removing the mark before
  the certified closing boundary restores ordinary scoring. A date proven
  `TRAVEL_SKIPPED` has no effective mark or achievement and preserves the
  streak. User owns the corresponding monthly allowance.
- Previously closed `CHEAT_DAY_CREDIT` results retain their original credit.
  Apply V005 and V006 and upgrade readers before resuming the calendar worker. Older
  readers cannot decode the new outcome. Do not remove the expanded check
  constraint or rewrite history during recovery.
- Health owns goal versions. User journals the Health snapshots without
  recalculation as part of its ordered calendar source. Closing uses the User
  relay commit (and the Nutrition cut), never broker arrival order. Update
  the existing durable from ops/jetstream.json before enabling Health writes.
  Preserve its creation epoch and cursor or reconcile before opening reads.
- A direct Health suspension disables the previous recommendation and calorie
  warnings immediately for the open day. Only a certified newer applicable
  revision can restore it. A water-only change cannot restore a stopped goal.
- Missing targets, personal references and point targets have no macro score and
  cause no calorie warnings. The API reports signed point differences only
  for known intake. Water never affects calorie or achievement evaluation.
- Each committed broker message has one receipt per stream position and
  broker generation. Normal retention of a verified interval, including
  subjects outside the durable, permits reads. Missing receipts or an
  expired interval without evidence require operator reconciliation.
- Food coverage and calorie reminders require at least one recorded food item.
  Removing the last item retracts intake evidence. A logged zero-calorie item
  still contributes a known zero when its timezone matches the open day.
- Health decisions for drinking water use the latest applicable revision,
  including an explicit opt-out. Pre-transfer snapshots retain the
  effective-date ordering from ADR 0017. Legacy five-digit targets remain in
  history but do not become active references.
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
