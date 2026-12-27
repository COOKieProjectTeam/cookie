# Administrative owners

Identity serves the five [private operations](../../../contracts/openapi/internal/identity.yaml)
to the **admin** Web BFF. Browser cookies, CSRF, the login form and browser
session expiry belong to that BFF. None of these operations belongs in the
public API, a Caddy route, or a mobile client. Identity does not create an
`accounts` row, issue a consumer JWT or send email for an owner.

## Enable the private API

Apply V015 with the normal migration role. Configure all three variables on
every Identity replica. Omitting all three closes the owner API with 403.
Partial configuration or reuse of the consumer factor key fails startup.

| Variable | Value |
| --- | --- |
| `COOKIE_IDENTITY_OWNER_WORKLOAD_ISSUER` | Exact HTTPS issuer of the admin workload credentials |
| `COOKIE_IDENTITY_OWNER_WORKLOAD_JWKS_PATH` | Read-only file holding the issuer's public P-256 signing keys with unique `kid` values |
| `COOKIE_IDENTITY_OWNER_FACTOR_KEY` | Independent, random 32-byte AES key, base64url without padding |

Use a private, authenticated TLS transport. The workload issuer must bind
`web_bff_admin` to the administrative instance. Never distribute its signing
capability to the site instance. The platform verifier reads the file on each
request. Replace it atomically, retaining both public keys while valid tokens
overlap. The workload token has ES256, `typ=workload+jwt`, a known `kid`, and
claims `iss`, `sub=web_bff_admin`, `aud=identity`, `iat`, `exp`. Lifetime is
1–300 seconds. Supply exactly one `Authorization: Bearer …` header and no
delegated user context or query. Use the generated `OwnersApi` with a
fixed-origin RestClient and a per-request workload credential.

Keep the factor key in a secret store and separate from the workload signing
key, rate-limit key and consumer factor key. Losing it requires recovery for
both owners. To replace it, disable both owners, roll the new key to all
replicas, then recover each account separately and re-enrol TOTP. Changing
the key alone does not revoke live sessions.

## Provision and recover on the server

Use Python 3 and `psql` on a trusted host. A private libpq service definition
named by `PGSERVICE` must select the Identity database and its migration
owner with a protected passfile and verified TLS for remote access.
The HTTP role cannot run the operator function. Do not mount the operator
credentials in a BFF or a runtime Identity container.

Run the commands below from the repository root, replacing the example
logins before the first run. Each slot and login are permanent. Logins match
`[a-z][a-z0-9._-]{2,63}`. There is no self-registration, role assignment or
password reset by email.

```sh
export PGSERVICE=identity_owner_operations
python3 backend/services/identity/ops/owners.py create 1 first.owner
python3 backend/services/identity/ops/owners.py create 2 second.owner
```

Run each command privately in an unrecorded terminal. The activation secret
appears once on stdout. Give it only to that owner over a secure channel.
Never paste the secret or TOTP URI into a ticket, URL or log. The utility
generates 32 random bytes, sends only the verifier to PostgreSQL on stdin
and prints the secret after the database confirms success.

For a lost device, forgotten password, expired setup, or uncertain delivery,
verify the owner's identity out of band and issue a new secret. For suspected
compromise, disable access before investigation. Both commands require the
matching slot and login. Recovery also re-enables a disabled owner.

```sh
python3 backend/services/identity/ops/owners.py disable 1 first.owner
python3 backend/services/identity/ops/owners.py recover 1 first.owner
```

Each operation revokes all sessions, credentials and pending activations for
that slot under an owner row lock. It leaves the second owner unchanged. If
a command times out, check the operator audit before deciding to recover.
A repeated recovery invalidates any prior secret.

```sql
SELECT o.slot, a.occurred_at, a.action
FROM admin_owner_audit a JOIN admin_owners o ON a.owner_id = o.id
ORDER BY a.occurred_at DESC LIMIT 50;
```

The audit records provisioning, credential transitions, successful and
rejected logins and confirmations for resolved owners, and session logout.
It excludes credentials, raw request bodies and network addresses. Runtime
access is append-only. Retention and privileged operator attribution must
be handled by the deployment's database controls.

## Protocol and retries

1. Exchange the one-use secret (30 minutes) and a new password with
   `startOwnerActivation`. The current Identity policy requires 15–128
   Unicode code points after NFC normalization. The response carries the
   setup identifier and a single presentation of the TOTP URI. An expired
   invitation or a lost response requires operator recovery.
2. Within 10 minutes, submit the setup identifier and a six-digit TOTP to
   `confirmOwnerActivation`. Success grants no session. If the response is
   lost, try a separate login with the next code. Do not replay setup.
3. `loginOwner` checks the login, password and a fresh TOTP step. TOTP uses
   30-second steps and accepts one adjacent step in either direction.
   Only one concurrent request can consume a given step. The BFF stores
   the opaque token server-side. The database holds only its SHA-256 hash.
   Sessions expire after eight hours without refresh or sliding expiry.
4. Call `checkOwnerSession` before **every** protected request. Check the
   returned owner ID and expiry against the BFF session. Deny access on
   timeout, mismatch or dependency error. Never cache a successful check.
5. Call `logoutOwner` to revoke one session. It is safe to repeat for a
   well-formed token. Remove the corresponding browser state as well.

Respect `Retry-After` on 429 and 503. Do not blindly retry mutations.
A 401 rejects the supplied proof. A 403 indicates workload denial. Limit
attempts at the BFF as well. Without trusted proxy forwarding, Identity
applies a shared address budget to requests from a BFF. Every 15 minutes
the limits are 20 setup starts per address, 30 confirmations per address,
5 per setup, 40 logins per address and 10 per login.

## Verification

Run the following with Docker available.

```sh
./gradlew :backend:clients:identity:check :backend:services:identity:check \
  :backend:services:identity:integrationTest validateInternalAccessPolicies
```

`OwnerAuthenticationIntegrationTest` uses the generated client against
real HTTP and PostgreSQL. It covers workload authorization, activation,
concurrent TOTP consumption, session checks, expiry, logout and independent
recovery. `IdentityRuntimePrivilegesIntegrationTest` covers production
database grants. Browser-origin controls require separate Web BFF checks.
