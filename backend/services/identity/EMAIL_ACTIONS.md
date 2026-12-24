# Mailbox verification and account notices

Use these flows for new clients. Continue supporting the existing registration
attempt and device proof until old versions are retired. A legacy verification
token must be redeemed with its original proof.

All paths below are relative to `/v1/auth`. Send JSON with POST and apply the
[public Identity contract](../../../contracts/openapi/public/identity.yaml).

| Path prefix | `/start` | `/complete` |
|---|---|---|
| `email/signup` | Email and optional locale | Challenge ID, code and initial password |
| `password/reset` | Email and optional locale | Challenge ID, code, new password and a second factor when enabled |
| `email/change` | Active session, proposed email, optional locale, current password and a second factor when enabled | Active session for the same owner, challenge ID and code |

A valid start request returns `202` with `challengeId` and `expiresAt`.
The same response applies if the address is already registered for signup or
change, or there is no active account for reset. These cases send no message.
The admission switch applies to new registrations and proposed addresses.
Owners can reset a password at a previously admitted domain.

Each code contains six ASCII digits. Enter it as text to preserve leading zeroes.
An address change always requires the code sent to the proposed mailbox, even
if the owner has no authenticator. Enter it in the signed-in client. This
message contains no verification link. The old mailbox receives a separate
notice after the change and needs no access to the code.

For signup and reset, a link also supplies the challenge ID and code in its
fragment so the owner can finish on a different device. Read and remove
the fragment before analytics or navigation. Request an explicit confirmation.
Do not act on a GET or forward the fragment to a server, log or redirect.
Choosing a password is part of completion. The server verifies the code before
hashing the password and rechecks eligibility under lock before commit.

Completion returns `204` with no session. Sign in through the usual login flow.
The requesting device gains no authority from starting the flow. A lost
success response can be resolved by signing in with the updated credentials.
A repeated or expired proof returns `400 INVALID_VERIFICATION_TOKEN`. Request a
new code if necessary. A factor challenge returns `401 SECOND_FACTOR_REQUIRED`.
The client may resubmit the same mailbox code with a fresh TOTP or an unused
recovery code while the receipt is valid. Respect `Retry-After` on throttling.

## Limits and consistency

- The database clock defines the 15-minute lifetime. A separate committed
  update charges each guess, up to five per receipt, including failed factor
  checks. For an address change, the owner must have a live session before
  a guess is charged. An expired session or another account cannot consume
  the owner's attempts. Identity rechecks the session before committing.
  Expired challenges are removed in bounded batches.
- Each recipient and purpose permits one request per minute and five per hour.
  Each repeat start produces its own receipt. A new request does not let a
  third party invalidate a code already sent. Use the code paired with its
  receipt. Signup or address acquisition cancels outstanding claims to the
  address. A successful reset or change advances the credential version,
  making pending proofs for the prior generation unusable.
- Start requests also consume an IP budget. Authenticated changes consume an
  owner budget before password verification. Completions share the confirmation
  IP budget. The code verifier uses a distinct HMAC namespace, purpose and ID.
  Rotating the rate-limit HMAC key invalidates pending proofs. Coordinate
  replica rotation and allow users to request fresh mail.
- Email changes require fresh password authentication and the current factor
  when starting, then a live session at completion. Activating an authenticator
  cancels earlier change requests. Reset checks the factor at completion.
  Affected accounts must remain active. Credential replacement revokes every
  refresh family in the same commit. Existing access tokens accepted offline
  by other services may last until their normal expiration.
- Signup scrubs pending legacy passwords for the same address. Signups publish
  one activation with the optional original locale. Login and changes to
  passwords, addresses or factors enqueue notices transactionally. Address
  changes notify the old address. Notices contain no verification link.

## Rollout and recovery

If a test installation used the earlier eight-digit preview, stop issuing new
codes there and let pending challenges expire before upgrading the services
and clients together. Request a fresh code after the upgrade. The original
registration token and device proof remain supported.

Apply Identity migrations and update all Notification consumers before enabling
the Identity producer. Deploy fragment-aware clients at the configured HTTPS
verification origin. Keep the updated Notification decoder during an Identity
rollback until all new email jobs have drained or expired. Old workers only
understand the legacy token body. Keep V011 in place on rollback.

The [Notification contract](../../../docs/architecture/notification.md) describes
the encrypted formats. Identity stores the event-to-owner mapping locally for
erasure. The mapping is removed along with the outbox row. A signup's event
becomes associated when an account claims that address. Monitor outbox lag and
SMTP failures. Provider acceptance does not prove receipt. Never use real
addresses in tests. The integration suites use disposable PostgreSQL,
JetStream, Redis and Mailpit.
