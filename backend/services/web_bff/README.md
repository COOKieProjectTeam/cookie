# Web BFF

Server-side browser sessions for the site and two administrative owners.
See [ADR 0028](../../../docs/adr/0028-web-bff.md) and the [browser contract](../../../contracts/openapi/browser/web_bff.yaml).
The live stack and the synthetic demo use separate Docker projects.

## Live acceptance

Use JDK 25, Docker Compose with support for `!override`, Node.js 24, pnpm and
Chromium. Install the workspace and Chromium as below. Stop the demo stack first.

```sh
make web-bff-down
make web-bff-live
pnpm test:web-auth-live
pnpm test:admin-auth-live
make web-bff-live-down
```

On a fresh checkout skip the first command. The live target builds the four JARs,
generated browser transport and both web apps, creates local keys under ignored `.cache/web-bff`,
then runs the original Playwright transport checks on empty documents through both HTTPS hosts.
The separate `pnpm test:web-auth-live` check opens the built React forms at
`https://site.localhost:8443`, uses Mailpit for verification and exercises two
tabs and an independent browser context. The standalone `pnpm test:admin-auth-live`
check provisions fresh activations for **both disposable slots**, invalidating
their previous access. It opens `https://admin.localhost:8443/activate`, uses the
manual key from each form, checks separate login with a new code, independent
server recovery and cross-tab logout. Run without debug logging or captures.
Caddy serves both bundles read-only,
with an explicit list of client routes. Unknown API paths return 404. Only local
Caddy (8443) and Mailpit (8025) publish loopback ports. Keep test mail local.
The owner overlay selects the isolated project `cookie-web-bff-owners`.
For a new worktree with its own keys, set `COMPOSE_PROJECT_NAME` to a unique
name such as `cookie-web-bff-owners-web1` for both live commands and shutdown.
Run only one stack at a time on these ports. Use a different project for the demo.
Each run provisions or recovers both test slots and revokes their prior access.
Never reuse that project or its credentials for real data. The test runner
uses the local migration role only for test setup. The BFF never receives it.
The down target leaves all volumes and credential files intact. Repeated runs
within the rate limit window can return 429. Wait for Retry-After.

### Runtime contract

| Setting | Scope |
| --- | --- |
| `COOKIE_WEB_BFF_REALM`, `COOKIE_WEB_BFF_ORIGIN` | Exact site/admin realm and HTTPS origin. Independent databases, runtime roles and high-entropy keys per realm. |
| `COOKIE_WEB_BFF_IDENTITY_ORIGIN` | Fixed Identity origin. Required for live operation. Use HTTPS and a private network. Plain HTTP is restricted to local dev/test destinations. |
| `COOKIE_WEB_BFF_USER_ORIGIN`, `COOKIE_WEB_BFF_ISSUER`, `COOKIE_WEB_BFF_AUDIENCE` | Site only. The expected Identity issuer and audience are independent of service discovery. |
| `COOKIE_WEB_BFF_TRUSTED_PROXY` | Direct ingress peer. Only its single sanitized forwarded address is copied. Configure Identity's `COOKIE_IDENTITY_TRUSTED_PROXY_CIDRS` for the BFF peers only. Without that trust Identity limits by direct peer, including in the local fixture. |
| `COOKIE_WEB_BFF_WORKLOAD_ISSUER`, `COOKIE_WEB_BFF_WORKLOAD_KEY` | Admin only. HTTPS issuer and read-only P-256 private JWK file with a unique kid. Configure the matching public JWKS and separate factor key [in Identity](../identity/OWNERS.md). |
| `COOKIE_WEB_BFF_NATS_URL`, `COOKIE_NATS_CREDENTIALS_PATH`, `COOKIE_NATS_TRUSTSTORE_PATH`, `COOKIE_NATS_TRUSTSTORE_PASSWORD` | Site only. Provision the JetStream consumer outside the service in production. Local autoprovisioning requires the dev/test profile. |

Identity and User own the business rules. Browser API 0.3.0 projects only
locale and version from User. A deliberate save of the default locale is
a real write. An unresolved save keeps its key across retries and replicas. A stale version requires a fresh read. Never retry a credential
change, TOTP enrollment or recovery-code issuance automatically. Credentials,
challenge proofs and recovery codes must stay out of logs, URLs and persistent
browser storage. Registration and reset links use explicit confirmation.

The site uses stream `COOKIE_EVENTS`, durable pull consumer `web-bff-site-deletion-v1`
and subject `cookie.events.account.deletion.requested.v1`. Require explicit ack,
deliver all, 60s ack wait, unlimited deliveries, max 100 pending. The admin has
no broker credential. Verify cleanup independently with the [Identity operator](../identity/ops/README.md).
Keep at most 12 independent receipts per browser. The browser marker lasts
365 days, unresolved capabilities have a 395-day retention window renewed
on use, completed results expire 30 days after completion. Two definitive
misses at least 30 days apart without a hit allow cleanup after a lost result. Poll least recently checked receipts first. All-upstream failure returns 429 or 503 with Retry-After. A partial response retains successes and sets uncertain.
A generic upstream error is inconclusive. An individual 503 allows the next lookup.
On the first 429 stop the batch. A partial 200 includes Retry-After, which the
coordinator exposes as `retryAfterSeconds` and applies only to deletion status.
The site shares the deadline in PostgreSQL by keyed digest of the normalized
address it forwards to Identity. This also covers a status check before a retry
of a deletion request. Configure Identity to trust the BFF peers for matching
IP scopes. Without that trust Identity can apply a wider limit to the peer.
Maintenance removes up to 100 expired limits per pass.

V012 changes the activation outcome column and adds the site receipt limits.
Stop old replicas before migration. Restart both realms with the updated binaries.

### Key changes

For the workload signing key, add the new public key in Identity first, replace
the admin signing file and restart all admin replicas. Retire the old public
key after all old tokens expire. Never put signing keys in the site.
The database binding does not support hot replacement of a session master key.
Before first launch, stop all replicas and workers for that realm, verify there
are no remaining credentials, pending revocations or receipts, provision a fresh
store with its own matching binding and start only the matching replicas.
An obsolete replica fails readiness on the new store. Preserve the old store
and its key together until verification completes. For populated stores, plan
an offline re-encryption procedure before rotation. Do not edit the binding
alone or discard outstanding receipt secrets.

## Local demo checks

From the repository root with JDK 25, Docker Compose v2 and Python 3:

```sh
make web-bff-test
make web-bff-smoke
make web-bff-down
```

`web-bff-test` runs unit, HTTP and PostgreSQL Testcontainers tests and builds
the JAR. `web-bff-smoke` starts the local stack and exercises both HTTPS
origins with the local Caddy CA. Use `make web-bff-up` for manual testing.
Only the gateway is published, on loopback port 8443. No frontend or live
Identity instance is needed. The smoke test does not install a system CA.

The local helper creates independent credentials in ignored
`.cache/web-bff/*.credentials`. Do not share them. Keep these files with
the corresponding volumes across restarts. `web-bff-down` preserves data.
Migration runs as the schema owner before each API starts. The application
uses the restricted `web_bff_app` role. Each instance needs its own stable
32-byte base64 key. The owner provisions a binding to the key, origin and realm.
On an existing V001 volume the first upgrade trusts the original credentials.
Preserve them. A fresh database also records the expected binding during initdb.
Migrations and runtime reject mismatches. The app can only read the binding.
This fixture does not implement production key rotation.

To run the cross-tab check while the stack is up, use the repository's Node.js 24
and pnpm workspace. The test only supplies HTML for an empty page. Chromium
calls the real local Caddy routes with the generated transport.

```sh
pnpm install --frozen-lockfile
./gradlew generateTypeScriptBrowserClient
pnpm exec playwright install chromium --only-shell
pnpm check:browser-client
pnpm test:web-bff
```

## Demo browser session

The [browser contract](../../../contracts/openapi/browser/web_bff.yaml)
uses same-origin requests. Run `./gradlew generateTypeScriptBrowserClient`
and `pnpm check:browser-client` to validate the generated transport.
Explicitly set `basePath: ""` and `credentials: "same-origin"` in the
generated client configuration. Public KMP clients do not include these paths.
Use [the coordinator](../../../tools/frontend/browser/session.ts) for all reads
and changes. Web Locks serialize tabs on the same origin. On unsupported
browsers the client refuses to dispatch. BroadcastChannel sends only an
invalidation signal. Each app must clear its own private state on invalidation.

1. GET `/api/session` at `https://site.localhost:8443`. Preserve the cookies and
   use the returned `csrfToken` as `X-CSRF-Token` on same-origin POSTs.
   The site issues a 15-minute anonymous intent. A definitive 401 permits
   corrected credentials. Duplicate or stale attempts return 409.
2. POST `/api/login` with `demo@example.invalid` and the generated demo
   password from the site API credentials file. The response rotates the
   cookie and proof. An active session must first log out. Demo login is
   disabled unless explicitly configured on `site.localhost`.
3. GET `/api/session` with the newly issued cookies within one minute to
   confirm delivery. Reading with the old anonymous nonce instead cancels
   that pending login. Never replay a login automatically on a lost response.
   Unconfirmed results are revoked on expiry. The server refreshes when needed.
   The synthetic provider uses 5 minutes for access and 8 hours for the
   session. It cannot grant permissions in a real backend service.
4. POST `/api/logout` with the current proof and an empty body to end only
   this session. The server invalidates the session. Since browser cookie
   updates have no compare-and-set, a 204 never writes cookies. A delayed
   response cannot clear a later sign-in. The inert opaque cookie lasts until
   replacement or browser session end. GET a fresh anonymous proof before login.
5. At `https://admin.localhost:8443`, check anonymous status and denied login.
   The admin instance never accepts the demo password or the site cookie.

The session store uses PostgreSQL time after row locking. A rotation first
commits a 15-second lease and a retry key. The provider call runs outside
the transaction. Concurrent requests wait briefly, then return 503 with
Retry-After if still busy. A crashed worker's successor reuses the same
token and key. Completion is fenced against logout and later claims.
Each pass cleans up to 500 expired intents and 100 expired sessions, then handles
up to 32 revocations ordered by their next due time. Locked rows are skipped.
The next pass starts 30 seconds after completion. Only the site consumes account erasure events.

## Maintained guarantees

- W1. A browser receives an opaque cookie. No access or refresh token crosses the browser API or appears in logs. The database stores a digest of the cookie and authenticated ciphertext for credentials.
- W2. Site and admin use separate hosts, databases, keys and cookie names. A foreign cookie or a caller-supplied identity never authorizes a request. Owner operations require the admin instance with a valid workload identity.
- W3. Mutations require the expected browser origin and CSRF proof, including logout. Operational endpoints never appear in the browser or KMP contract.
- W4. Concurrent requests for one session coordinate across processes. A committed pending rotation binds the original refresh token and one idempotency key before sending. A lost response or process restart reuses the pair. A retry delay applies to all replicas.
- W5. Expiry or local logout closes access immediately. A late refresh cannot reopen the session. Failed upstream logout remains retryable until revocation or credential expiry, without blocking other sessions.
- W6. A fresh database migrates before serving sessions. Runtime privileges do not include DDL or access to the other instance's session records. Retention work is bounded.
- W7. Browser transport is generated independently. Existing mobile routes and generated contracts are unchanged.
- W8. A single browser login intent creates at most one session. Tabs using the same-origin coordinator serialize reads and changes through response delivery. Cancelled logins cannot authenticate, and delayed logout responses cannot erase a newer login. Independent raw HTTP clients cannot rely on ordered cookie delivery.
- W9. Retries for an older failing batch cannot starve independent due revocations. A replica unable to read the refresh credential cannot initialize a rotation.
- W10. Before HTTP or background work, each replica must match the database's owner-provisioned realm and key binding. A mismatch must leave session records untouched.
- W11. Provider lifetimes are bounded by the remaining family lifetime, including time spent waiting for the provider. An exhausted lifetime fails closed. Login field limits count Unicode code points independently of the body byte limit.
- W12. Only a matching provider may claim a logout. A demo worker cannot acknowledge a live family, even with sign-in disabled. An explicit single-session revocation permits an omitted or false `all` and rejects null.
- W13. Before calling Identity the admin records each unresolved confirmation. A rejection releases only that attempt. Interrupted confirmation permits a separate login with fresh credentials but cannot grant a session.
- W14. Both adapters honor 429 and 5xx headers before reading the body. A receipt lookup shares its 429 deadline across browsers and replicas at the same address. Partial results survive.
- W15. A malformed profile success preserves the locale retry key. A validated read can retire a previously observed command above the actual profile version without overwriting a concurrent replacement.
