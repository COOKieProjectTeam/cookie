# ADR 0030 — Synchronous goal acceptance and asynchronous initial weight

> Изменения в части владения целями, подтверждения и источника данных для потребителей описаны в [ADR 0031](0031-health-goals.md).

Status: accepted. Supersedes the acceptance protocol in [ADR 0016](0016-health-data-service.md).

## Context

Onboarding must finish after User saves the profile and accepted nutrition
outcome. Waiting for the first weight delayed both onboarding and recalculation
when Health or the broker was offline. Health already calculated the preview
and can attest to the exact result the user saw.

## Decision

1. Health calculates once at `POST /v1/health/nutrition-assessments`. The
   opaque ES256 receipt includes the recommendation as JSON, hashes of input
   and result, account, purpose, profile and goal revisions, policy and local
   date. INITIAL also binds the measurement and its offset. The receipt is
   valid for up to 30 minutes and expires by local midnight. It is signed
   but readable. Keep it out of logs, traces and analytics. A maintenance
   suggestion needs its own preview before acceptance.
2. The client sends the original input, receipt and a UUIDv4 Idempotency-Key
   to `POST /v1/me/onboarding` (INITIAL) or `POST /v1/me/goals/acceptances`
   (RECALC). Under the account lock User verifies ownership, signature,
   expiry, local day, purpose, inputs and revisions. It accepts the signed
   policy result for the life of the preview, even across a formula release.
   The transaction writes the profile, preferences, allergies, versioned
   goal, optional initial water, command reply, Progress facts and outbox.
   A valid NO_CALORIE_GOAL outcome completes onboarding too. Recalculation
   preserves water. [ADR 0017](0017-progress-day-boundaries.md) still governs
   which goal applies to an open day.
3. HTTP 200 returns `onboardingCompleted`, `outcome`, optional `reason`,
   `goalRevision` and `hydrationRevision`. Both status endpoints are removed.
   Retry a lost response with the same body and key to obtain the committed
   result, even after expiry. Reusing the key with a different body conflicts.
   A stale, incompatible or already accepted receipt under a fresh key
   requires a new preview (409). A missing required key is retryable (503).
4. Only INITIAL appends `user.initial_weight.requested.v1`. Its payload
   contains accountId, receiptId and a Health-encrypted message with the
   receipt, time of acceptance, measured weight, instant and offset. Grant
   publish access on this subject exclusively to User. The signature proves
   the preview came from Health. The publisher attests to its acceptance.
   Health validates the measurement against the receipt at acceptance time,
   even after delayed delivery. Within the account lock it commits inbox,
   first weight and `health.weight.changed.v2` together before broker ACK.
   A first weight already present, edited or soft-deleted is never replaced.
   Account tombstones prevent resurrection. No reply to User is needed.
5. Health pulls initial weights independently of account activation and deletion.
   The two subscriptions have separate pending ACK limits. A missing decryption
   key can delay weights without blocking lifecycle delivery. Both handlers
   still serialize writes for the same account under the database lock.
6. Bound each key ID to 128 UTF-8 bytes, with no blank IDs or control characters.
   Health checks the signed receipt against 8192 characters. User checks the
   full serialized command against 65536 bytes before committing. If an output
   exceeds its limit the request returns 503 and no partial acceptance survives.

The client can see the profile before the weight appears in history. User can
accept a valid receipt during a broker or Health outage using local keys.
Monitor unpublished outbox rows, both Health durables and quarantine. Preserve
verification and decryption keys across the full recovery horizon. After
stream retention expires, reconcile outstanding published requests using
authorized operator evidence before resuming consumption. Never synthesize a
new acceptance, discard a tombstone or bypass the original measurement time.

## Cutover and recovery

This breaks the former HTTP 202 and Location contract. Release compatible
clients with the new User API. A hash-only receipt requires a fresh preview.
For an existing deployment use a coordinated maintenance window.

1. Block new confirmations and pause preview issuance. Check all active and
   retained key IDs. Keep the previous consumers and publishers running until
   all work needing incompatible IDs has finished. Replace incompatible keys
   before starting the new services. Drain both assessment subjects, including
   unacknowledged deliveries, pending User rows and unpublished requests and
   results. Resolve quarantined messages before proceeding. Stop old writers
   and take a coordinated restore point including broker and capture state.
2. Apply User V009 **before** Health V006. Outstanding work blocks migration.
   User replaces attempt references with receipt IDs and converts saved
   replies for idempotent retries. Health retains the weight rows and removes
   obsolete executions. If a guard fails, keep traffic closed and resolve the
   backlog on the previous stack. Restore the coordinated checkpoint first if
   either database has already advanced.
3. Update existing consumers in place to preserve their cursors. Use the
   [User](../../deploy/production/config/user-consumer.json) and
   [Health lifecycle](../../deploy/production/config/health-consumer.json) filters.
   Create the separate [initial weight consumer](../../deploy/production/config/health-initial-weight-consumer.json)
   with delivery from the start of retained history. Apply the
   corresponding [User](../../deploy/production/config/user-nats-permissions.json)
   and [Health](../../deploy/production/config/health-nats-permissions.json)
   permissions. Install verification keys in both services, the signing and
   decryption keys only in Health and its public encryption key in User.
4. Start Health and verify both subscriptions before enabling User and updated clients.
   Both services refuse readiness on the previous schema.
   Confirm the committed response and one weight per initial acceptance.
   After new writes prefer a forward repair. Old binaries require restoring
   both databases, clients, broker state, keys and capture position together.

If upgrading a test environment that already used the combined Health
subscription for initial weights, pause writes and drain its outstanding
deliveries before narrowing its filter. Keep the existing lifecycle cursor
and inbox. The new weight consumer replays retained commands and checks
the previous inbox before decryption. Confirm both queues drain before
reopening confirmations. Reconcile any gaps beyond stream retention first.
