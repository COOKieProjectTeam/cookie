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
32-byte base64 key. Changing this key invalidates sessions and can prevent
delivery of outstanding revocations. This fixture has no production keys.

## Browser session

The [browser contract](../../../contracts/openapi/browser/web_bff.yaml)
uses same-origin requests. Run `./gradlew generateTypeScriptBrowserClient`
and `pnpm check:browser-client` to validate the generated transport.
Explicitly set `basePath: ""` and `credentials: "same-origin"` in the
generated client configuration. Public KMP clients do not include these paths.

1. GET `/api/session` at `https://site.localhost:8443`. Preserve the cookies and
   use the returned `csrfToken` as `X-CSRF-Token` on same-origin POSTs.
2. POST `/api/login` with `demo@example.invalid` and the generated demo
   password from the site API credentials file. The response rotates the
   cookie and proof. An active session must first log out. Demo login is
   disabled unless explicitly configured on `site.localhost`.
3. GET `/api/session` for current status. The server refreshes when needed.
   The synthetic provider uses 5 minutes for access and 8 hours for the
   session. It cannot grant permissions in a real backend service.
4. POST `/api/logout` with the current proof and an empty body to end only
   this session. A stale proof requires rereading session state.
5. At `https://admin.localhost:8443`, check anonymous status and denied login.
   The admin instance never accepts the demo password or the site cookie.

The session store uses PostgreSQL time after row locking. A rotation first
commits a 15-second lease and a retry key. The provider call runs outside
the transaction. Concurrent requests wait briefly, then return 503 with
Retry-After if still busy. A crashed worker's successor reuses the same
token and key. Completion is fenced against logout and later claims.
Every 30 seconds maintenance removes up to 100 expired rows and handles
up to 32 due revocations with skip-locked claims. No event broker is involved.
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
