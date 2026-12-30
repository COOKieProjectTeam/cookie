# Recipe recovery

1. Check /healthz and /readyz separately. Diagnose schema access and Identity JWKS when only readiness fails.
   The operator needs a configured TLS server, verified client TLS and at least one enabled principal.
2. Check COOKIE_EVENTS retention, the recipe-lifecycle-v1 durable and the single subject in jetstream.json.
   Compare pending, redelivered and pending-ACK counts from NATS monitoring with the inbox and quarantine counters.
   A short broker outage need not make catalog reads fail readiness.
3. On a durable mismatch, prolonged outage or possible gap, isolate Recipe traffic at the operational boundary.
   Preserve the stream, inbox, tombstones, quarantine and audit. Do not reset the durable or acknowledge a gap.
   Recover the broker and reconcile missing deletion requests with Identity before reopening traffic.
   No automatic cross-service reconciliation endpoint is available.
4. Redeliver original authorized events. A transaction that rolled back leaves no inbox receipt. Redelivery
   after commit observes the receipt and ACKs without recreating data. A second event ID for an erased account
   leaves the original tombstone intact. Invalid envelopes retain a digest and stream coordinates only.
5. For a database restore, verify role ownership, run the migration mode and check runtime grants before exposing
   either process. Replay deletions since the backup and reconcile retention gaps first. Confirm no rows in
   recipe_account_state for erased accounts. Never remove tombstones to recover access.

Identity owns DELETION_PENDING and global finalization. Account deletion cascades to the
cooking outbox. The receiver must ignore messages already in flight for erased accounts.
Use secret mounts for trusted TLS, JWT and broker credentials. Local CA files and dev roles are disposable.


## Transition to linked cooking events

1. Gate new planned starts and session changes. Keep the previous workers and Planner routes
   available until the following query returns zero. Investigate interrupted attempts with the
   previous worker. Never synthesize confirmation or discard a pending result.
   `SELECT count(*) FROM planned_start_attempts WHERE state='PENDING' OR confirmed_at IS NULL OR next_attempt_at IS NOT NULL`
2. Stop old writers. Apply V011. It fails on an undrained queue, carries forward rejected keys
   and preserves committed sessions, commands and their original request hashes. The historical
   attempts table is read-only for Recipe. Do not mix old and new writers after migration.
3. Provision the publisher permission in `nats-permissions.json` and Planner's durable before
   reopening traffic. Deploy Planner's assignment GET and ordered inbox, then Recipe built with
   the matching generated client. An older client cannot start new linked cooks. Retire the
   temporary compatibility extension when the new client becomes the minimum supported version.
4. Monitor unpublished `outbox_events`, oldest `occurred_at`, `available_at`, `claimed_until`,
   `attempts`, `last_error` and the `cookie.recipe.outbox` failure and recovery counters.
   A lease expires after 30 seconds. JetStream deduplicates by event ID within its configured
   window. Replay the original envelope after loss, preserving its ID and version. During
   rollback isolate writes and preserve both receipts and queued events.

## Proving delivery continuity

The API can pull and ACK its deletion durable and publish only linked cooking events. Keep stream inspection on the monitoring host.
For production, run `python3 ops/observe-retention.py /reports/recipe-retention.json` every 30 seconds
with a dedicated TLS NATS CLI context. It needs only stream INFO for COOKIE_EVENTS, consumer INFO for
recipe-lifecycle-v1 and its own reply inbox. Keep its credentials off the API host. Mount the directory
read-only in Recipe, with the file readable by the runtime group. Set COOKIE_RECIPE_RETENTION_REPORT to
the mounted file path. The collector replaces the 0640 file atomically. Use a single trusted writer
and synchronized clocks. No monitor, production credential or infrastructure is provisioned by this PR.
The dev/test topology owner samples the broker directly.

A sample brackets the consumer observation with two stream reads. Only a drained durable advances
verified_through to the earlier stream tail. The second sample must start at or before the next
unverified sequence. A pending queue cannot advance this boundary. A five-minute lack of fresh
drained observations, including a missing or malformed report, suspends writes and readiness.
After a short outage the last good observation remains usable. A fresh continuous observation
recovers a normal restart. A missing or replaced durable, mismatched filters, a new stream generation,
a newer sample with a rewound tail, an interior deletion or an unverified expired prefix latches blocked in PostgreSQL. This deliberately
errs on the side of stopping writes even if the missing messages might have concerned other services.
The consumer keeps processing deletions while blocked. The API returns 503 RECONCILIATION_REQUIRED
before replay or personal mutation. A local tombstone always takes precedence.

## Reopening after a confirmed or suspected gap

Keep ingress closed. Record the last watermark and the stream and durable generations. Restore
the exact ACL and durable settings. Reconcile requests with the Identity owner up to a recorded
stream cutoff, replay missing authorized envelopes, verify resulting tombstones and the absence of
personal rows, resolve quarantined events, then wait for the durable to drain. Do not clear the latch
on elapsed time alone. If continuity cannot be established, leave it blocked.

Only after independent confirmation of that cutoff may the database owner execute this transaction
with psql variable `reconciled_through` set to that verified sequence in the current stream.
Pause the API processes for this step so no stale sample races the reset.

```sql
BEGIN;
SELECT pg_advisory_xact_lock(91,3);
UPDATE recipe_delivery_guard SET blocked=false, generation=NULL, checked_at=NULL,
    verified_through=:'reconciled_through'::bigint
 WHERE singleton AND blocked;
COMMIT;
```

Refresh the trusted report, restart Recipe and check readiness plus the persisted generation.
Without a new drained observation the null heartbeat still rejects writes. Check the original
erased account returns 404 before reopening. Archive the incident record outside the application.
