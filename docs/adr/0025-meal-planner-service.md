# Meal Planner service

> Изменения в части владения целями, подтверждения и источника данных для потребителей описаны в [ADR 0031](0031-health-goals.md).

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

## Pro access and scheduling

Planner maintains one versioned Pro snapshot per account in its own PostgreSQL. Expiration by
clock blocks access, job claims and publication even if no expiry event arrives. Preserve the
cycle and edited menu until an explicit revocation or a confirmed gap. Renewing a continuous
period can change the billing reference without changing the cycle. Compare revisions across
periods, including before the first job. A duplicate has no effect, a conflicting payload for
the same version fails and an older withdrawal cannot overwrite a renewal.

The future Subscription Service will send full snapshots via NATS JetStream. The proposed subject
is `cookie.events.subscription.pro.changed.v1`. Its standard envelope will identify the account
as aggregate and its monotonic state revision as aggregate_version. The payload contains accountId,
subscriptionPeriodId, validFrom, validUntil, revision and status. ACTIVE covers activation and
renewal, EXPIRED is the natural end and REVOKED terminates early. Use UTC instants and a
half-open interval. No duty, token or calendar dates belong in this event.

For each account, validFrom identifies the start of uninterrupted access. Every renewal,
including one effective exactly at the prior validUntil, retains the original validFrom with
nanosecond precision. A purchase after any interruption must carry a new validFrom. A changed
start therefore closes the old cycle, archives its plans and invalidates receipts even when
the new start falls before the previously announced validUntil. This lets Planner apply the
latest snapshot safely when the intermediate revocation is delayed or skipped.

Verify the envelope and matching identifiers and version. Apply the snapshot
and inbox entry under one account lock, respect the deletion tombstone and acknowledge after commit.
Reconcile from trusted snapshots before reopening access after lost history.

The producer, consumer, durable and event registry entry will land together in the subscription PR.
Until then the local fixture delivers synthetic snapshots through a separate dev/test adapter.
The scheduler uses indexed PostgreSQL deadlines. Only Planner computes weeks and creates jobs.
Grant issuance for User, Recipe and publication follows ADR 0024.
