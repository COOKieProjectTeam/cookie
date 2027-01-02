# Local planning issuer

Run the planning-fixture application only in a separate dev or test JVM. It binds to loopback
on PORT (default 8099). Set SPRING_PROFILES_ACTIVE exactly to dev or test. Mount a private
ES256 JWK with a key ID at FIXTURE_SIGNING_JWK and a random 32+ character bearer credential
at FIXTURE_CREDENTIAL. Mount only the public JWKS in Planner, User, Health and Recipe.
Use https://planning.fixture.test as the grant issuer. Never commit signing material.

## Synthetic Pro changes

FIXTURE_MANIFEST contains a JSON array with one snapshot per account. Each snapshot contains
accountId (UUIDv7), subscriptionPeriodId (UUID), validFrom and validUntil (UTC instants),
revision (positive integer, increasing across periods for this account) and status
(ACTIVE, EXPIRED or REVOKED). Preserve the exact original validFrom when renewing without a
gap, even when the billing reference changes. After an interruption use the actual new start,
including when a revoked period was originally due to end later. Changing validFrom closes
the old cycle, archives its menu and invalidates its receipts.
Replace the file atomically. Keep an explicit terminal snapshot for ended access.
Omitting an account does not signal revocation.

Authenticated GET /changes?after= returns a cursor (SHA-256 of the file) and changes
(the array of snapshots). Supply the last applied cursor as after. An unchanged manifest
returns an empty changes array. Every changed file replays all current snapshots, so Planner
must discard older revisions and tolerate duplicate delivery. This dev transport can skip
intermediate snapshots. Production delivery belongs to the future subscription service.

## Separate grant contract

POST /grant accepts accountId, subscriptionPeriodId, revision and scope. The issuer rechecks
active status, the exact period, its revision and the half-open validity interval for every call.
Only user.planning.calendar omits job details. For each other scope Planner supplies jobId,
cycleId, grantId (UUIDs), weekStart and weekEnd (inclusive ISO dates). Tokens apply to one
audience and scope for at most 240 seconds, capped at validUntil. A job that
reads a User calendar and Health targets requests separate grants for
user.planning.scheduled and health.planning.scheduled. The workload fixture
rotates separate identity tokens for each caller and audience, including
meal_planner to health and health to user.

The synthetic authorizer allows seven days starting tomorrow through three days ahead
(the next week is prepared on day five), accounting for UTC−12 through UTC+14. The first
request binds a job to its account, cycle, grant ID and week for the lifetime of the issuer
process while its window remains usable. These local checks support isolated tests. Production needs independent durable
authorization of each duty against the user's effective calendar and current access.

For linked cooking, provision a separate secret file in FIXTURE_RECIPE_CREDENTIAL.
Recipe uses only POST /planned-start with the verified account and period ID.
The fixture rechecks the manifest and caps the answer at 30 seconds. This credential cannot
read changes or issue job grants. Never use these fixture routes outside dev/test.
