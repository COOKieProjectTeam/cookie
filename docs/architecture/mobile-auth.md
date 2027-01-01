# Mobile auth coordinator

Generated Kotlin Multiplatform code is an HTTP transport client. It does not
own authentication state, secure persistence, request serialization or deep
link lifecycle. Mobile UI calls a stateful auth coordinator; it must not call
the generated auth endpoints directly.

## Security boundary

Common code defines coordinator and storage interfaces. Platform adapters use:

- an Android Keystore key to encrypt one atomic session record stored outside
  the Keystore;
- an iOS Keychain item configured as device-only and non-synchronizing.

Registration proofs and refresh tokens must not appear in ordinary preferences,
cloud/device backup, clipboard, analytics, crash reports, URLs or logs. Access
tokens may remain in memory and be recreated through refresh after process
restart. A diagnostic representation always redacts every bearer value.

The secure registration store is a map keyed by `registrationAttemptId`, not a
single global slot. More than one attempt can legitimately be pending while
messages are delayed or a user restarts registration.

## Current registration

`EmailFlow` stores only the purpose, challenge ID and expiry in the injected
secure store. Accept exactly six ASCII digits as text. For signup and reset,
enter them on the original device or use a link from the email on another device.
Validate the exact HTTPS origin and path before parsing the fragment.
Require explicit submission before setting a password. Do not retain codes,
TOTP input or passwords. Reset requires the enrolled factor when enabled.
For an address change, restore the pending receipt in an authorized client and
call `PendingEmail.verification` with the code entered from the new mailbox.
This applies with or without an authenticator. Ignore change links.
Notify `AuthCoordinator`
after a credential change and purge the affected account's private state.

## Legacy registration lifecycle

```text
IDLE
  -> persist(attemptId, proof)
  -> REGISTERING
  -> AWAITING_EMAIL
  -> CONFIRMING
  -> CONFIRMED
  -> LOGIN
```

Before the first register request, the coordinator generates a random UUID and
an independent 32-byte proof and durably stores them as one record. An in-process
network retry repeats the same id, proof, email, password and locale. The proof
is retained after `202`; it is deleted only after a definite, possibly retried,
confirmation `204`.

The coordinator does not persist the plaintext password for crash recovery. If
the process dies while the register result is unknown, it must not reuse the old
attempt id with a newly entered or changed payload. It asks for the password and
starts a new attempt with a new id/proof. A deliberately abandoned local attempt
has its proof deleted, making delayed links for that attempt unusable.

An incoming verification token contains the public attempt id. The coordinator:

1. validates the expected token shape and never logs it;
2. reads the matching proof from the map;
3. calls confirm with the token and proof;
4. retries an uncertain response with the identical pair;
5. removes the record only after `204`.

Missing proof is not silently replaced and does not fall back to a different
attempt. The UI explains that verification must continue in the app installation
that owns the attempt, or offers an explicit restart which sends a new email.

Notification renders a configured HTTPS link with only the verification token
in its fragment. Local Mailpit exposes the same message for development. A verified
domain and OS association are still required for native routing.
Registration proof is never placed in the link.

## Session and refresh lifecycle

The secure session record contains the current refresh token and, while a
rotation is unresolved, its in-flight operation:

```text
SessionRecord(
  owner,
  generation,
  refreshToken,
  inFlightRefresh = null | (predecessorToken, idempotencyKey, retryPause),
)
```

Each successful login creates a fresh local UUID for that login. Keep it through
refresh and restart. Delayed credential changes and rejected requests must
match both the owner and the login generation.

Only one coroutine may refresh a session at a time. The coordinator enforces
this with a process-wide mutex and performs the following sequence:

1. load the current secure session record;
2. if there is no in-flight operation, generate a cryptographically random
   UUIDv4 `Idempotency-Key` and atomically persist it with the predecessor
   refresh token before HTTP I/O;
3. if a `RetryPause` is active, report the original status and the remaining
   seconds rounded up, without network I/O. Otherwise call refresh with exactly
   that token and key;
4. for `429` or retryable `503`, keep the in-flight pair. For a positive
   `Retry-After` in seconds, persist the status and absolute deadline with
   that pair before releasing the mutex. Queued and restarted callers check
   the same deadline. A proxy may have received a success upstream, so the
   next attempt always uses the same predecessor and key;
5. for an uncertain network result, repeat exactly the same pair after bounded
   backoff, including after process restart;
6. on success, atomically replace the record with the successor refresh token
   and clear the in-flight operation;
7. on an unrecoverable `401`, clear the unusable local session and require login.

A generic Ktor retry plugin must not create a new idempotency key, and UI
callers never supply one. Concurrent requests wait for the same refresh result
instead of starting independent rotations. A repeated response may carry a new
access JWT, but its successor refresh token is identical. Exact recovery has no
wall-clock replay deadline: it remains available while that immediate successor
is current and the family is active and unexpired. It is nevertheless bounded
by state: after the successor rotates, or the family is revoked or expires, the
old pair cannot return bearer material. The coordinator stops eager retries when
its foreground/network budget is exhausted and leaves the in-flight pair
durably stored for a later resume; it must never spin indefinitely.

The in-flight predecessor/key pair is bearer-sensitive recovery material. While
its immediate successor remains current, possession of both values is equivalent
to possession of that successor and can mint fresh access JWTs. The random UUIDv4
contributes 122 bits of recovery-secret entropy, but neither it nor the pair may
enter logs, telemetry, crash reports, clipboard or backup.

## Logout and private state

Under the same mutex, atomically replace the login with a pending purge in
the device-only session record. Preserve deletion receipts. The purge contains
only the former owner and login generation. Older records default to no purge.
A login and a pending purge must never coexist. If the initial read or write
fails, the coordinator blocks access in memory. Report the storage error and
retry logout before switching accounts. A process restart can still recover
the old login until this write commits.

Try to purge that owner's private state before network I/O. The callback
must be idempotent. Only remove the marker after success. A failed purge or
failed acknowledgement leaves the device signed out, including after restart.
Retry the purge before sending any new login, even for the same owner.
The host must keep private views closed and suppress stale notifications.

Even when cleanup fails, attempt push removal with the outgoing account's
registration ID and access token, then attempt family revocation independently.
After a restart before logout, refresh for push if necessary. Respect refresh
pauses and still attempt logout immediately. Report the two network outcomes
separately. Offline failures do not restore the login. Do not retain tokens
or registration IDs for delayed network retries. Repeating cleanup must never
use a later login's credentials.

On cleanup failure, `LogoutCleanupFailure.result` reports the two network
outcomes. Schedule `retryPrivateStateCleanup(failure.pending)` for that owner
and generation. At startup call `retryPrivateStateCleanup()` to resume the
stored purge. Never queue `logout()` as a cleanup retry because it signs out
the current account. Cancellation or process death can interrupt network
attempts. After the local commit only the purge is recoverable.

## Account deletion lifecycle

Account deletion is an authenticated asynchronous command, not a local logout.
Before `POST /v1/auth/account-deletion-requests`, the coordinator creates a
cryptographically random RFC 4122 UUIDv4 `Idempotency-Key` and keeps it in
protected, non-synchronizing storage while the result is unresolved. Network
retry repeats the same key and the same current password. Plaintext password is
never persisted: after process death the user must enter it again and the
coordinator reuses the stored key only if it can still obtain a valid access
JWT. The key, password and access JWT never enter logs, analytics, crash reports,
clipboard, URLs or backup.

The UI does not supply account id or device id. Identity derives account id only
from the verified access-token `sub`, then applies `30/IP/hour` and
`10/account/hour` limits before password hashing. After authentication,
validation, rate-limit and availability gates, a successful or exact-retry
response is `202` with the original `deletionRequestId`, `DELETION_PENDING` and
`requestedAt`. A retry can still receive `429` or retryable `503`; it keeps the
same key and respects `Retry-After`. A lost response is retried; it must not be
replaced by an optimistic local success screen.

Before sending, `AuthCoordinator` also persists a random 32-byte status
capability in the secure record. Keep `SessionState.deletions` as a map
keyed by authenticated account ID, independent of the current login. Persist
each `PendingDeletion` with its local UUID, owner, idempotency key, secret
and optional retry pause. A retryable response stores its own deadline
using the refresh rules above. Retry the same key and secret after the pause.
A failed attempt, a new login and logout all preserve other owners' records.
When upgrading a store containing a single pending deletion, retain its owner,
key and secret, assign one persistent local UUID and migrate it into that map.

Use `deletionReceipts()` to list opaque local UUIDs. While signed in only the
current owner's handle is visible. After logout all retained handles may be
selected. Pass the selected handle to `deletionStatus(localId)` or
`forgetReceipt(localId)`. A stale or foreign selection has no effect. If
multiple receipts are visible, omitting the lookup ID returns no result.
These local handles never travel to Identity.

The original secret can query the status
even after the JWT and refresh family are gone. A 404 is inconclusive.
A different device may receive `statusAvailable=false` for the same accepted
request. In that case discard only the current owner's unusable record. The
server never replaces the initial secret. On definite acceptance clear the
session and present the request as pending. The separate operator
workflow can produce a DELETED receipt, retained for 30 days. A JWT can still
be accepted by offline verifiers until expiry or a local deletion tombstone.

## Required tests before UI integration

- process death before register, after `202`, and around confirm `204`;
- multiple pending attempts and an out-of-order verification message;
- malformed link, unknown attempt id and missing proof;
- process death immediately before and after refresh HTTP I/O;
- two API calls observing an expired access token concurrently;
- concurrent `429` and retryable `503` callers, restart before the retry deadline,
  lost success response and stale exact retry;
- secure-store write failure without partial token replacement;
- logout racing with an in-flight refresh;
- account deletion racing with refresh/login and process death around its `202`;
- exact deletion retry, competing keys and independent receipt selection and
  removal after a second account's rejected or accepted deletion;
- assertions that logs and analytics never contain proof, verification token,
  access token, refresh token, current password or `Idempotency-Key`.

## Native integration boundary

`AuthCoordinatorTest` and `EmailFlowTest` exercise the common code on the JVM
with synthetic HTTP servers. Inject one process-wide coordinator, a shared
time-bounded Ktor client, a device-only atomic store, a cryptographically
secure random capability generator and a private-state purge callback.
The host app must own push registration, association files, trusted link
routing, and Android Keystore or iOS Keychain persistence. These native
boundaries require device verification before release.
