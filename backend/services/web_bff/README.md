# Web BFF

The first slice runs against a local, synthetic Identity provider. It does not grant
access to real accounts or expose owner sign-in. Production integration requires
the merged Identity contract and a separate owner protocol.

## Local checks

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

## Browser session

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
The next pass starts 30 seconds after completion. No event broker is involved.
Before real integration verify provider deadlines, absolute expiry, trusted
proxy policy, key rotation and erasure obligations in [ADR 0028](../../../docs/adr/0028-web-bff.md).

## Maintained guarantees

- W1. A browser receives an opaque cookie. No access or refresh token crosses the browser API or appears in logs. The database stores a digest of the cookie and authenticated ciphertext for credentials.
- W2. Site and admin use separate hosts, databases, keys and cookie names. A foreign cookie or a caller-supplied identity never authorizes a request. Owner operations stay closed until Identity supports them.
- W3. Mutations require the expected browser origin and CSRF proof, including logout. Operational endpoints never appear in the browser or KMP contract.
- W4. Concurrent requests for one session coordinate across processes. A committed pending rotation binds the original refresh token and one idempotency key before sending. A lost response or process restart reuses the pair. A retry delay applies to all replicas.
- W5. Expiry or local logout closes access immediately. A late refresh cannot reopen the session. Failed upstream logout remains retryable until revocation or credential expiry, without blocking other sessions.
- W6. A fresh database migrates before serving sessions. Runtime privileges do not include DDL or access to the other instance's session records. Retention work is bounded.
- W7. Browser transport is generated independently. Existing mobile routes and generated contracts are unchanged.
- W8. A single browser login intent creates at most one session. Tabs using the same-origin coordinator serialize reads and changes through response delivery. Cancelled logins cannot authenticate, and delayed logout responses cannot erase a newer login. Independent raw HTTP clients cannot rely on ordered cookie delivery.
- W9. Retries for an older failing batch cannot starve independent due revocations. A replica unable to read the refresh credential cannot initialize a rotation.
- W10. Before HTTP or background work, each replica must match the database's owner-provisioned realm and key binding. A mismatch must leave session records untouched.
- W11. Provider lifetimes are bounded by the remaining family lifetime, including time spent waiting for the provider. An exhausted lifetime fails closed. Login field limits count Unicode code points independently of the body byte limit.
