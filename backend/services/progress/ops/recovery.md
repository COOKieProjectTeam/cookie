# Progress recovery

Provision the durable with the filters in `jetstream.json` before first
write. The broker operator owns stream/durable changes. Progress runtime
uses the listed subjects and read-only broker metadata, with TLS and a
dedicated credential. Configure the owner publishers and pull consumers
using their service descriptors. Preserve the broker durability settings
and owner journals in both development and operator-managed environments.

1. Before restoring an owner, pause its HTTP writer. Restore the owned
   PostgreSQL backup and WAL through the intended recovery point. Verify
   the publication, slot, timeline and stored `progress_wal_cursor` together.
   Compare per-account `captured_seq` to the sequence recorded in pending
   cut markers. A replacement slot on a partially populated source leaves
   a detectable gap. If WAL is unavailable, retain affected days in
   CLOSING and investigate from the source backup and retained raw fault rows.
2. Restore Progress and JetStream consistently. Preserve both broker epochs,
   stream and delivery ACK floors, verified stream prefix, unfinished retention sample,
   epoch-scoped broker receipts, application inbox, projected facts and account
   tombstones. Test a cut/replay request for missing User and Nutrition
   versions. Confirm the source sends original event IDs and Progress
   advances only after all required groups arrive.
3. If reading is blocked, compare `progress_broker_checkpoint` with
   operator-provided stream/consumer metadata. Restore the missing broker
   prefix from backup when possible. If restoration is impossible, reconcile
   every affected account with each owner before enabling ingress.
   Specifically confirm Identity deletion and Health measurement/activity
   tombstones, reopen any missing owner group through authorized replay,
   and validate that pending requests and day results agree.
4. Pause Progress intake and owner publishers while installing the reconciled
   checkpoint. Record both creation timestamps, both ACK floors, the verified
   stream position, backup/replay positions and the evidence used. For each
   matching message still retained through that verified position, restore
   its receipt only after confirming its effect or quarantine record. Resolve
   any interior deletion by restoring the stream or waiting until the hole
   leaves retention. In one operator transaction, install the reconciled
   receipts and checkpoint for those epochs, clear the superseded sample and
   release the latch. As an alternative, restore the coordinated broker and
   database backup. Restart intake and let the monitor validate the restored
   interval before enabling ingress and resuming publication.

The monitor reads the retained counts for the durable's subjects and the
first and last stream positions. It compares that bounded sample with
distinct stream positions committed by intake or quarantine in the same
stream and consumer generation. Redelivery uses the original position.
An unfinished sample survives restart, and its receipts survive retention
until the comparison completes. A completed sample certifies its whole
interval, including unrelated publications. Receipts for its retained
messages remain available for overlapping samples.

If retention passes an interval before the monitor can sample it, the
broker can no longer identify its subjects. Reconcile this unknown prefix
before resuming reads. Interior message deletion also requires operator
reconciliation. Use a coordinated restore for every backup recovery.

Observe age and count of CLOSING days, deadline backlog, oldest outbox age,
readiness gate, source account capture faults and quarantine/retry events.
Inspect broker retention and replication slot WAL sizes during an incident.
Telemetry should contain service names, event classes, counts and durations.
Keep owner identifiers, health values and event bodies in the restricted
storage and evidence workflow.
