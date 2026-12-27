# Identity Service

Identity v1 supports email/password registration, email confirmation, login,
idempotent refresh rotation, idempotent logout, asynchronous account-deletion
requests and ES256 JWKS. The public transport is generated from the service-owned
`contracts/openapi/public/identity.yaml`; generated sources live under
`build/generated` and are never committed.

The generated request models accept JSON strings for text fields and the standard
hyphenated UUID representation for registration attempts. Numbers and booleans
are never converted to passwords or other text. Locale tags must fit 255
characters both before and after canonicalization. Identity preserves stored
private-use tags on reload so retry fingerprints remain valid.

## New account flows

Use the [email actions](EMAIL_ACTIONS.md) for signup, password reset and
address changes. The owner chooses a password **after** receiving the email.
Enter the six-digit code in the waiting window. For signup or password reset,
you can also follow the link and finish in another browser. Both routes
require explicit submission. An address change always requires manual entry
of the code from the proposed address, even when the owner has chosen to
leave [two-factor authentication](TWO_FACTOR.md) off.

`GET /v1/auth/account` returns the signed-in owner's canonical email and factor
state. `GET /v1/auth/sessions` lists active families, newest activity first with
the current one pinned. Device names are untrusted display hints. To revoke,
send either a session ID or `all: true` to `POST /v1/auth/sessions/revoke`.
This and `POST /v1/auth/password/change` require a live session, the current
password and any enrolled second factor. Supply a JSON boolean for `all` or
omit it when targeting a single session. Nulls, numbers and strings are invalid.
Decoded requests spend the IP budget before validation. Identity checks
session liveness before debiting the owner and hashing, then checks again
under lock before changing settings. An already revoked session returns
`INVALID_ACCESS_TOKEN` regardless of the password. A changed password revokes every
family. Other services verifying a JWT offline may accept it until expiry.

## Live domain policy

V009 creates one policy row. All valid public domains are admitted by default.
The HTTP role can only read this row. Use a preconfigured libpq connection to
the Identity database as the deployment owner. The operator command accepts
exactly one boolean. Never pass a password on the command line.

```sh
backend/services/identity/ops/set-domain-policy.sh true
backend/services/identity/ops/set-domain-policy.sh false
```

The first command restricts new registrations and proposed addresses to
`.ru` and `.рф` including their IDNA representation. The second restores
worldwide admission. Every replica reads the committed value from PostgreSQL.
`GET /v1/auth/config` returns `russianDomainsOnly` without caching. A missing row
is a configuration error. Existing logins, reset, pending confirmation and
exact retries remain available. No operator endpoint or client-provided switch
can change the value.

## Legacy registration and session compatibility

Email confirmation is an idempotent state transition and does not issue a
session. After a successful `204`, the client uses the regular email/password
login endpoint. Repeating the same successfully redeemed confirmation token is
a no-op `204` while its audit record is retained for at least 30 days, so a lost
response cannot strand an unrecoverable refresh secret. After that bounded
retention window the token is invalid again.

The canonical BCP 47 locale selected at registration is part of one pending
`RegistrationAttempt`, so verification resends add child tokens without copying
the password hash and keep the original language. The attempt lives for 24 hours;
each email token lives for 30 minutes and expiry checks never depend on cleanup.
On natural expiry, or when another attempt for the same email wins, the attempt
becomes an abandoned tombstone: password hash and locale are scrubbed atomically,
while id/proof fingerprint and token evidence remain for at least 30 days. Thus
maintenance cannot turn an exact retry into a new email during that bounded window.

Registration for an existing account persists the same id/proof fingerprint as
an abandoned attempt, without retaining the supplied password hash or locale
and without requesting email delivery. Until the ordinary attempt expiry,
abandoned attempts retain unsent token verifiers to apply the same resend
cooldown and email limits as pending attempts. These tokens cannot confirm an
account. Abandoned evidence is retained for at least 30 days after both
abandonment and the original attempt expiry.

Before the first register call, a client must atomically persist a cryptographically
random `registrationAttemptId` together with its 32-byte `registrationProof` in
Keychain/Keystore. Network retries repeat the identical id, proof, email, password
and locale; changing payload under the same id/proof returns `409`. An email token
has the form `v1e.<attempt-id>.<token-id>.<secret>`, so a deep link can select the
matching stored proof without putting that proof into the link. After a definite
or retried `204`, the client deletes the stored pair. Loss of the proof, use on a
second device, or deliberate restart requires a new id/proof and a new verification email;
the previous attempt remains unusable without its proof and is scrubbed when it expires
or when another attempt for the same email wins.

The in-service IP limiter runs at the application boundary, after JSON decoding.
Production ingress must also limit malformed JSON, slow connections and connection-level
abuse; the 16 KiB body cap bounds parsing cost but is not a complete DDoS perimeter.

Every logical refresh attempt sends a new cryptographically random UUIDv4 in
`Idempotency-Key`; a network retry repeats that UUID with the same refresh
token. Identity returns the same successor refresh token while that immediate
successor remains current and the family remains active and unexpired. This
state-bounded recovery survives
`Retry-After` and client process death without persisting a raw response. Once
the successor rotates, the exact retry is stale and is rejected without
revoking the session. Reuse of a redeemed credential with a different key
atomically revokes the whole logical device session even when its business
rate-limit bucket is saturated. Only a new rotation spends that family bucket.
An exact retry records the time of the new access-token issue in the same
transaction. The clock cannot move behind this activity on the next issue.
Neither the absolute expiry nor the successor changes on retry.

Refresh and logout reject request tokens outside the OpenAPI 32–512 character
bounds with `400`. Refresh and account deletion each require a single UUIDv4
header in standard hyphenated form. Logout verifies the credential again under
the family lock. Its family counter commits with revocation, so a failed save
does not consume the last retry. The IP limit still applies independently.
If database time goes backwards, Identity blocks issuance but still records
verified reuse or logout at the latest known family activity.

For every supported domain, email local parts are a
case-insensitive product identifier and are stored in lower case. Providers
that distinguish local-part case are outside this contract.

## Account deletion

`POST /v1/auth/account-deletion-requests` accepts an authenticated, irreversible
request to start distributed deletion. It requires a valid access JWT, the
current password and a cryptographically random RFC 4122 UUIDv4
`Idempotency-Key`; account identity is taken only from the verified JWT `sub`.
No registered-device check, grace period or cancellation exists in v1.

The command is protected before Argon2 verification by PostgreSQL-backed limits
of `30/IP/hour` and `10/account/hour`. Both dimensions use the existing
domain-separated HMAC mechanism; account IDs use namespace `account`. Password,
access JWT and `Idempotency-Key` must never enter logs or events.

One local transaction locks the account root first, converges exact and
concurrent requests on one `AccountDeletionRequest`, moves the account to
`DELETION_PENDING`, revokes every refresh family and writes one
`account.deletion.requested` v1 outbox event. The event envelope owns `event_id`
and `occurred_at`; its PII-free business payload contains `accountId`,
`deletionRequestId` and `requestedAt`. A retry with the same account/key returns
the same accepted result after authentication, validation, rate-limit and
availability gates; a different key after acceptance returns the same active
request without a second event. A retry can still receive `429` or retryable
`503`, retains its key and follows `Retry-After`. A wrong password creates no
request row.

V005 retains a stable event UUID in the request ledger. Every 30 seconds the
reconciliation job checks up to 20 requests last checked or created at least
24 hours ago. It limits unpublished replays to 100 across replicas. The regular
publisher sends them to the same subject. This recovers missed Notification
deletions after stream expiry. See [ADR 0020](../../../docs/adr/0020-deletion-reconciliation.md)
for upgrade and retention limits.

V006 indexes published replays by original event time. Cleanup can find old
replays even after a fresh publication and use the V003 publication-time index
for regular events. V014 restricts the runtime to `prune_identity_outbox`.
Cleanup skips locked and pending rows. It removes up to 10,000 published
events per batch, enforcing at least 168 hours of retention by the database
clock even if a shorter window is configured. Only published deletion replays
can age from the original occurrence. A runtime acknowledgement requires a
claim and uses database time. The publisher remains responsible for confirming
the broker acknowledgement.

For first acceptance Identity also verifies the active family and enrolled
factor. A retry of an accepted request does not consume another factor.
Before sending, persist an independent random 32-byte `statusSecret` as canonical
unpadded base64url. Supply it with the request and reuse it on every retry.
Only the first secret is bound to the receipt. If `statusAvailable` is false
another client accepted the request first. Use that device for status checks.
Legacy requests without a capability cannot be tracked after logout.

POST the secret to `/v1/auth/account-deletion-status` without a bearer token.
If the response was lost, retry the status check before resubmitting the command.
A 404 is inconclusive. The [operator workflow](ops/README.md) requires fresh
signed erasure evidence from all implemented owners and independent Media
storage verification. Until then the email remains reserved. After finalization
the address becomes available to a new account and the DELETED receipt remains
readable for 30 days. Identity still has no event subscriptions.

Revoking refresh families does not invalidate an access JWT already issued to a
client. It remains cryptographically valid until `exp`, for up to the effective
configured TTL (15 minutes by default; configuration currently permits up to 24
hours), because this version has no access-token denylist or introspection.
Clients delete their local session after a confirmed `202`, but that action does
not remove this server-side residual window.

For mixed-version safety the additive schema gives `accounts.status` the default
`ACTIVE`. Acceptance also writes a far-future credential `locked_until`, which
makes an old binary deny login even though it does not understand the new account
state. Refresh-family rows retain the existing stored reason `LOGOUT`; introducing
a new enum value would break old readers. Public routing/mobile rollout must wait
until all old Identity pods have left service because they return 404 for the new
route.

## Local run

The complete development stack is started from the repository root:

```bash
make compose-up
```

- API: `http://localhost:8080/v1/auth/...`
- liveness/readiness: `http://localhost:8080/healthz`, `/readyz`
- Mailpit UI: `http://localhost:8025`
- NATS monitoring: `http://localhost:8222`

Local Compose binds every published development port to `127.0.0.1`; these
URLs are reachable from the development host, not from other network clients.
Direct `make identity-run` also binds Identity to loopback by default; set
`COOKIE_IDENTITY_BIND_ADDRESS` only when a deliberate non-loopback development
listener is required. Compose sets the in-container listener to `0.0.0.0` while
the host mapping remains loopback-only.
In a deployed environment Identity probes remain unauthenticated for the
orchestrator, while the public gateway and network policy must not expose them.
A gateway health probe is a separate check of the gateway itself, not a proxy
to Identity readiness. Production enforcement remains a rollout requirement
until Caddy/Kubernetes deployment manifests exist.

Identity never sends email directly. It writes an encrypted
`notification.email.requested` event to its transactional outbox; the local
Notification service decrypts the compact JWE and delivers it to Mailpit.
The default Notification service renders an HTTPS link with the verification
token in its fragment. Mailpit receives the same link locally. Verified app
association and native secure storage remain separate rollout steps. The optional
legacy development sink still exposes the raw token for manual testing.

Retention runs every minute, drains all owned tables fairly in configurable
batches, and has both batch-count and wall-time budgets. A timed-out table is
retried next poll. Polls resume from the next cleaner on the same instance.
Outbox publication,
metrics, retention and deletion reconciliation share the scheduler pool.

The code has explicit hexagonal boundaries: `domain` contains aggregates,
value objects and business invariants; `application` contains use cases and
input/output ports; the Spring service module contains HTTP, JDBC,
cryptography and messaging adapters. Domain and application do not depend on
Spring, JDBC, Jackson, Nimbus or NATS.

## Key configuration

Without the `dev` or `test` Spring profile, Identity requires deployment-owned
key material and never generates or writes it:

- `COOKIE_IDENTITY_ISSUER`: externally visible HTTPS origin used in issued and
  verified access tokens (the temporary API Gateway URL until a custom domain);
- `COOKIE_IDENTITY_AUDIENCE`: expected access-token audience, `cookie-api` by
  default;
- `COOKIE_IDENTITY_JWT_PRIVATE_KEY_PATH`: private P-256 JWK with `kid`,
  `use=sig` and `alg=ES256`;
- `COOKIE_IDENTITY_JWT_RETIRING_PUBLIC_KEY_PATHS`: comma-separated public P-256
  JWK files with `use=sig` and `alg=ES256`, retained during verification-key
  rotation;
- `COOKIE_NOTIFICATION_PUBLIC_KEY_PATH`: public-only Notification Service RSA
  JWK (at least 2048 bits) with `use=enc`, `alg=RSA-OAEP-256` and a nonblank
  `kid` of at most 128 characters, matching the Notification receiver;
- `COOKIE_IDENTITY_RATE_LIMIT_HMAC_KEY`: canonical base64url encoding of a
  dedicated 32-byte secret used to pseudonymise IP, email, token and session
  rate-limit dimensions, including the account scope used by deletion;
- `COOKIE_IDENTITY_TRUSTED_PROXY_CIDRS`: optional comma-separated ingress CIDRs
  whose `X-Forwarded-For` chain may be trusted. Leave empty for direct traffic.

The rate-limit HMAC key must be identical on every Identity replica and remain
stable across restarts. Rotating it changes every bucket identifier: old rows
expire normally, but old/new replicas would temporarily enforce separate
ceilings. Coordinate key rotation with a full rollout and treat the resulting
counter reset as an explicit security operation. The key is never rendered by
configuration or hasher `toString` methods. The fixed dev/test fallback is
public, non-secret test material and must never be used in production.

Mutation request bodies are capped at 16 KiB before JSON parsing; oversized
requests receive `413 PAYLOAD_TOO_LARGE`.

Readiness waits at most the configured Hikari acquisition/validation bounds
(`COOKIE_IDENTITY_DATABASE_CONNECTION_TIMEOUT_MS`, default 2000, and
`COOKIE_IDENTITY_DATABASE_VALIDATION_TIMEOUT_MS`, default 1000) before returning
`503`, so a failed database cannot pin probe threads indefinitely.

Mutating transactions have a five-second statement/transaction deadline and a
two-second PostgreSQL lock deadline; JDBC socket reads are bounded to ten
seconds. All background JDBC statements also inherit a five-second PostgreSQL
statement deadline. Override transaction/lock bounds with
`cookie.identity.database.*` deployment properties
and `COOKIE_IDENTITY_DATABASE_SOCKET_TIMEOUT_SECONDS`, keeping the lock timeout
shorter than the transaction timeout.

Private signing/decryption material must not be committed. Ephemeral generation
and `COOKIE_DEV_NOTIFICATION_PRIVATE_KEY_OUTPUT_PATH` are available only in the
`dev` and `test` profiles; local compose enables `dev` explicitly.

Production NATS is deployment-owned: Identity neither creates nor mutates the
shared stream outside `dev`/`test`. Production startup requires a `tls://` URL,
credentials, a dedicated JKS truststore and its password via `COOKIE_NATS_URL`,
`COOKIE_NATS_CREDENTIALS_PATH`, `COOKIE_NATS_TRUSTSTORE_PATH` and
`COOKIE_NATS_TRUSTSTORE_PASSWORD`. The credential may publish only the three
subjects in `service.yaml`, including
`cookie.events.account.deletion.requested.v1`, and subscribe only to
`_INBOX.cookie.identity.>` for JetStream acknowledgements; it receives no event
subscriptions or `$JS.API` stream-management permissions.

Production Compose may mount scalar secret properties as files named
`spring.datasource.password`, `cookie.identity.rate-limit-hmac-key`,
`cookie.identity.two-factor-key` and
`cookie.identity.nats-truststore-password` under `/run/secrets`; Spring imports
that optional config tree without placing the values in container environment
metadata. Local development continues to use the explicit non-secret defaults.

An older development Notification JWK without the required `use`/`alg` metadata
is rejected intentionally. Migrate that file while preserving the RSA key, or
reset the dev key together with PostgreSQL and NATS volumes; deleting the key
alone makes already encrypted verification messages undecryptable.

This pre-release change rewrites the unpublished `V001`/`V002` baseline. An
existing local Identity database must therefore be recreated rather than
Flyway-repaired. Once the first environment is promoted, applied migrations are
immutable and every schema change must use a new migration version.
Account deletion therefore uses the forward-only `V004` migration and does not
rewrite the existing baseline.

`V004` adds the account-status check as `NOT VALID`. The new column's constant
`NOT NULL DEFAULT 'ACTIVE'` makes all pre-existing rows valid, and PostgreSQL
still enforces the check on every later insert/update. Deferring validation
avoids holding the add-column `ACCESS EXCLUSIVE` lock through a table scan under
the service's five-second statement timeout. A later controlled migration must
validate `ck_accounts_status` with production-sized timeout and observability.

The refresh retry transition intentionally keeps the existing `retry_until`
column for mixed-version compatibility. New rotations store the family expiry
there; rows created by an older binary retain their shorter deadline and remain
conservative. Remove the compatibility column only in a later contract migration,
after every old binary is gone and every family created under the old policy has
expired.

## Upgrade and rollback

For V009–V014 use the [production sequencing and key requirements](../../../deploy/production/README.md#identity-credential-rollout).
Keep the forward migrations, Notification decoder and TOTP key across rollback.
Old binaries cannot safely serve enrolled accounts. The V010 database guard
rejects unmarked family creation and deletion of enrolled accounts.

V007 indexes pending registration attempts by email and unpublished outbox
records in claim order. Allow a write maintenance window for the index builds.
New and changed revoked families require a reason. The check is `NOT VALID`
to avoid scanning old families under an exclusive lock. Inspect historical
exceptions before validating it separately. The migration never infers a reason.

V008 limits `identity_app` in the production `identity.public` schema. The
migrator owns schema changes. The app can insert deletion receipts and maintain
their replay fields, but cannot delete receipts, rewrite outbox payloads or
modify Flyway history. New tables require explicit grants. The service process
still loads both sets of credentials at startup. Existing volumes are upgraded
by Flyway. V013 records the owner of abandoned attempts before an address
can be reused. See [preview upgrade holds](ops/README.md#upgrading-an-identity-preview-that-ran-v011-or-v012)
before applying it. V014 removes direct outbox deletion. Use a rollback
image that calls the pruning function or old cleanup statements will fail.
Keep all forward migrations and compatible keys. Rehearse
Flyway validation with the rollback image before rollout.

## Key rotation

Publish the next ES256 public key to every replica before switching the active
signer. Keep the previous public key until at least access-token TTL + JWKS
cache TTL + rollout/clock-skew margin after the final token signed with it.
Notification private keys must remain available while any outbox/JetStream
message encrypted to their `kid` can still be delivered; rotation therefore
requires a key ring or a drained queue, not overwriting the only private key.

## Key compatibility and outbox recovery

Identity startup rejects signing key IDs longer than 128 characters and sets with
more than 16 signing keys (one active plus at most 15 retiring public keys). These
bounds are shared with Notification in `IdentityAccessKeyPolicy`; active and
retiring keys are checked alike. Correct incompatible configuration before an
upgrade: this is an intentional fail-fast configuration restriction.

Deletion verification uses the same 24-hour maximum JWT lifetime, full UUIDv7
claims and locally selected key policy as the platform verifier. A shorter
configured issuance TTL does not invalidate older tokens early.
HTTP error logs and backlog diagnostics report failure types only. Publisher
failures store the exception type in `last_error` going forward. Pre-upgrade
diagnostics expire through normal processing and retention.

Outbox release/completion failures never discard durable work or abort unrelated
records in the batch. A failed release leaves its fenced 30-second lease eligible
for later recovery; `cookie.identity.outbox.publish{outcome="recovery_failure"}`
records the fault. Interruption restores the thread flag and stops traversal;
stable event IDs and consumer inboxes handle ambiguous publication.

## Administrative owners

The [owner protocol](OWNERS.md) is private to the admin Web BFF. This separate
identity realm has the following invariants.

- O1. Only a signed, short-lived admin workload credential can invoke the five
  named internal operations. Public Identity clients and the site cannot.
- O2. Only the server utility provisions either of the two fixed owner slots.
  Recovery and disable invalidate old setup attempts and sessions atomically.
- O3. A one-use activation secret starts at most one setup. Confirming TOTP
  completes setup without granting a session. A fresh factor is mandatory at login.
- O4. Session checks consult live owner and session state. Neither consumer email
  nor consumer deletion can grant or revoke administrative access.
- O5. Passwords, setup secrets, seeds, codes and session tokens are excluded from
  logs and the append-only runtime audit. Access decisions use database time.

