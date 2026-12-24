# Meal Planner service

Status: Accepted

Meal Planner owns seven consecutive calendar dates per week. Identity owns accounts, User owns
mandatory constraints and effective goals, Recipe owns reviewed versions and cooking facts.
Planner stores menu preferences, pinned snapshots, its own assignments and links to external facts.
The published template fixes the type and order of each slot. New automatic suggestions avoid
the ingredients in the current Planner preferences. User exclusions apply even to manual selections. It never writes diary or streak data.

A published week is ready for use immediately. No approval action or approval reminder exists.
Regeneration requires a future, unarchived, unused week and explicit confirmation to discard edits.
An open cooking or diary reservation blocks replacement. Prior committed use still counts after
cancellation or unlinking. These guards run at acceptance and again at publication.

User owns up to three cheat days per calendar month under ADR 0023. They affect day credit in
Progress. Planner uses the ordinary daily targets and keeps meals, manual edits and purchase
quantities when a marker moves. Only a skipped travel date suppresses automatic allocation.

The runtime uses PostgreSQL advisory account locks followed by a separate tombstone query under
READ COMMITTED. No authorization network I/O occurs inside these transactions. Subscription and
workload grants are separate from Identity. See ADR 0024. Until a trusted issuer exists production
cannot activate Planner. The dev fixture is a separate process.

All active dates are exclusive per account. Deferred triggers enforce the seven-day calendar and
whole-cook allocations. Quantities use unconstrained numeric with explicit checks to avoid assignment
rounding. Calendar order uses local dates. Active and historical revisions are separate. A receipt
is keyed by account and UUIDv4, and is readable only after renewed access and deletion checks.

The deletion durable uses explicit acknowledgement after commit. A missing durable, invalid message,
history gap or stale retention observation closes personal operations until reconciliation. Repeated
Identity publication per ADR 0020 cannot independently prove completeness. Recovery is documented
in backend/services/meal_planner/ops/recovery.md. No production ingress is enabled by this ADR.
