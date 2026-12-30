# Recipe Service

First launch uses an empty database. See the [review record](../../../docs/reviews/recipe-service.md)
for the base revision, verification runs and dependencies.

## Invariants

- R01 Culinary ingredients have no Food Catalog identifiers, lookups or events.
- R02 A publication reproduces every amount and nutrient after dictionary edits.
- R03 Each publication has variants and exactly one default.
- R04 One canonical selection fixes lines, steps, quantities, allergens, nutrients and yield.
- R05 Each included line contributes once, including repeated ingredients.
- R06 Cooking and purchasing require whole standard servings in 1..9999.
- R07 A committed account command replay never executes the mutation again.
  A planned start with an unknown outcome is resolved with the original key and input.
  Only a durable ABORTED decision marks a failed attempt as final, including on replay.
- R08 One active session per account and card, including simultaneous starts.
- R09 Correcting yield leaves the original batch and downstream facts unchanged.
- R10 Every new use of a protected composition checks current rights.
- R11 Verified account owns each personal resource. Foreign sessions look absent.
- R12 Account reads share a transaction lock. Writes and deletion take it exclusively.
- R13 Checking the tombstone after acquiring that lock prevents resurrection, including replay.
- R14 ACK follows committed inbox and erasure or durable metadata-only quarantine.
- R15 Editorial mutations require independent operator credentials and atomic audit.
- R16 Failure to publish one reviewed draft rolls back the selected group.
- R17 History and immutable revisions resolve without mutable dictionary data.
- R18 Internal resolution requires verified workload and exactly one matching credential. Scheduled planning uses a signed planning grant. User requests require delegated access.
- R19 Every Recipe application error and early body rejection carries a stable code and correlated
  request ID. Clients select messages locally and never retry writes implicitly.

- R20 A report can authorize review only for its own live draft. Every change to batch membership,
  eligibility or binding advances the relevant concurrency tokens. Replays retain the original token.
  A stale shared requirement invalidates every affected draft and advances once per command.
  A direct PUT of live keys replaces restored values and requires a new review even for identical JSON.
- R21 An authenticated reader can inspect the selected author's shopping quantities without a subscription.
  Cooking, customization and diary authorization are independently enforced on the server.
- R22 Progress addresses the filtered steps in the owner's pinned session. Completion without a measurement
  uses the expected yield and leaves actual yield unknown. Corrections never rewrite the composition.
  Local steps advance the session version without scheduling delivery to Planner.
  A replay restores original progress from its receipt and the pinned session. Cancellation hides the snapshot.
- R23 Explicit catalog sorting takes priority over match counts. A cursor resumes the exact same total order.
  Ingredient filtering matches any requested ingredient. Available alternatives need only fit individually.
- R24 Candidate search filters the normalized title before paging. Each signed cursor resumes the
  same account, week, filters, caller mode and optional alternative search, or fails on expiry
  or a changed catalog or preference revision. Manual selection can include discouraged recipes.
  Scheduled recommendations cannot. Both require current, visible and unrevoked publications,
  reviewed configurations and unchanged ingredients. Exact resolution checks the selected
  version and both digests before recalculating the requested number of servings.
- R25 A planning photo is optional and pinned to the editorial version. Only a v2 draft with
  a permanent HTTPS URL on an explicitly approved host can publish one.
- R26 Only completed sessions supply a cooked batch to Nutrition. An authorized catalog selection
  is independent of session state and never changes progress. Completion never prompts for yield.
  Only a completed planned session supplies its pinned `plannedCookId` to Nutrition, even before
  event delivery. Catalog and standalone session snapshots omit this field.
- R27 A variant pins measures, equivalents per standard serving, default amount and planning range
  together with its composition. Input increments are independent of planning increments and whole
  cooking output. Every planned point is exact. Missing policies retain legacy allocations and v1 snapshots.
- R28 An account has at most one session per planned cook. A saved command or an existing session
  resolves locally before mutable Planner data. Only a new link reads the verified assignment.
  A concurrent edit after that read cannot retarget or invalidate the pinned session.
- R29 Each linked start, completion, cancellation or correction commits its full versioned state
  to the outbox in the same transaction. Steps stay local. Dispatch retries the same event ID
  until acknowledged. Account erasure removes pending data and forbids a delayed start.

## Local development

Use JDK 25, Docker Desktop with Linux containers, Python 3.13, OpenSSL, Make and Node.js.
Run these commands from the repository root. Start with an empty database. No recipe content is seeded.

    make recipe-up
    curl -fsS http://127.0.0.1:8088/healthz
    curl -fsS http://127.0.0.1:8088/readyz
    make recipe-test
    make recipe-process-test
    make recipe-dbml-test

The overlay starts PostgreSQL, Flyway, the public/internal JVM and their local Identity and NATS dependencies.
The first startup creates private settings under .cache/recipe-db. Keep them with the local volume.
The separately enabled [editorial process](ops/README.md) listens on 127.0.0.1:8089 with mandatory mTLS.
Run make recipe-down to stop Recipe containers. Shared services and volumes stay intact.

## HTTP surfaces

| Contract | Caller | Credentials |
| --- | --- | --- |
| [Public](../../../contracts/openapi/public/recipe.yaml) | Mobile, 13 operations under /v1 | Identity access JWT |
| [Operator](../../../contracts/openapi/operator/recipe.yaml) | CLI, 20 operations under /operator/v1 | Client key and personal password |
| [Internal](../../../contracts/openapi/internal/recipe.yaml) | Nutrition resolve and five planning operations via the generated JVM client | Workload plus delegated user JWT or scoped planning job grant |
| [Runtime](../../../contracts/openapi/runtime.yaml) | Operations | Restricted network, operator requires client TLS |

Use a fresh UUID Idempotency-Key per mutation. Retry with the original key, path and payload after transport failure.
Respect the current version for session transitions. A new cook requires the current published version.
A stale catalog cursor requires restarting pagination. Send a single command key header. For a planned
start include `plannedCookId` and the assigned selection and servings. A matching existing session
returns 200 before any upstream call. A new one reads `getPlannedCookAssignment` through the
[Planner client](../../clients/meal_planner), checks current restrictions, entitlement and the
reviewed recipe, then commits the session, receipt and event together. Planner receives full
state through [JetStream](../../../docs/architecture/messaging.md#recipe-service).
Use `RecipeError.details.plannedStartState` (KMP `RecipeRequestException.plannedStartState`).

- `NOT_STARTED` means the dependency configuration prevented an attempt. Legacy `PENDING`
  means the previous writer has not decided. Keep the original key, path and payload for both.
- `ABORTED` means the rejection was saved, including for 503 and active session conflicts.
  Replaying the key returns that decision even after recovery or cancellation. A new attempt
  requires resolving the cause and an explicit new user intent with a fresh key.
- A timeout, missing detail or unrecognized response leaves the outcome unknown (`UNKNOWN`).
  Resolve it with the original request. Never switch keys or retry automatically.

Card summaries expose `isDemo`. The authenticated details response includes `purchase` for every tier.
It contains exact ingredient inputs without supplier, product or package IDs. The server checks author
variant, revision and customization independently of any client display state. Regenerate clients after
removing `capabilities`. The [access table](../../../docs/architecture/recipe-service.md#catalog-access)
defines the supported actions.

Use `PATCH /v1/cooking-sessions/{sessionId}/step` with `version` and zero-based `currentStepIndex`.
A new device reads the same session and filtered steps. On 409, read it again before changing progress.
Complete and quick commands use expected yield when `actualYield` is omitted. Never ask for a
measurement on completion. Public responses always return `NONE` when they include `yieldPrompt`,
even on replay of an old `COUNT`. An explicit yield correction still requires a valid measurement.
Cooking never creates a meal. A verified catalog selection can supply a diary snapshot while a
session remains in progress. See [variant measures](ops/README.md#variant-measures).

Production provides Free only. A local list in cookie.recipe.local-pro works only with explicit dev or test profiles.
For optional planning photos, configure the operator's `cookie.recipe.photo-hosts` with exact
public image host names. An empty set disables new photo references. A v2 document can include
`photoUrl` with a permanent HTTPS path, no credentials, port, query or fragment. The operator
checks the configured hosts when saving, reviewing and publishing. The URL is part of the frozen
publication and calendar snapshot. Use a stable, versioned asset path. The service never fetches it.

Planning requires meal_planner workload and either current user Pro or a job-specific grant. Configure cookie.recipe.planning-issuer and cookie.recipe.planning-jwks-path separately from workload keys. See [planning batches](../../../docs/architecture/recipe-service.md).

The Nutrition edge is provider_ready. To enable the internal verifier set cookie.recipe.workload-issuer and
cookie.recipe.workload-jwks-path together. Without these keys resolution returns 503.
Nutrition consumption, diary writes, the gateway, Shopping import and production infrastructure remain outside Recipe.
See the [design](../../../docs/architecture/recipe-service.md) and [incident procedure](ops/recovery.md).


## HTTP failures

All three application contracts use `RecipeError`. Regenerate clients after the removal of
`message`. Responses contain `code`, `requestId` matching `X-Request-Id` and, only when useful,
string-valued `details`. Runtime probes retain their own contract. A failed TLS handshake
produces no HTTP response.

- Invalid UUIDs, numeric parameters and idempotency keys return `400 INVALID_REQUEST`.
  Method failures keep `Allow`. Authentication failures challenge with Bearer on the API
  process and Basic on the mTLS operator process.
- KMP `recipeCall { api.getRecipe(id) }` throws `RecipeRequestException`. On `409 ACTIVE_SESSION_EXISTS`
  offer only the actions in `actions` for the returned `sessionId`. On `409 RECIPE_VERSION_CONFLICT`
  fetch the current version and confirm the new choice with the user.
- `RecipeSnapshotClient.resolve` throws `RecipeRemoteException` for bounded HTTP error responses.
  `currentVersion` distinguishes a stale catalog selection from `SESSION_NOT_COMPLETED`.
  Check `status` and `code` first. Missing or invalid JSON can yield a null code.
  An oversized request is 413, an oversized server snapshot is `500 SNAPSHOT_TOO_LARGE`.
  A transport timeout or oversized wire response can fail before any application code is available.
- Operator 429 includes `Retry-After` in whole seconds for timed blocks only. The CLI writes
  valid JSON to stdout and exits nonzero on HTTP failure. Empty, broken or non-JSON responses
  report the HTTP status and available request ID on stderr without printing response data.

## Delivery safety and acceptance

Run `make recipe-process-test` to exercise the editor CLI, the mTLS HTTP suite in
`src/test/editorial_acceptance.py` and real Identity deletion across a Recipe restart.
The integration suite runs signed public and internal HTTP calls with an injectable clock, concurrent
catalog readers, transaction barriers and real PostgreSQL and JetStream. Run `make recipe-dbml-test`
for the separate Planner allocation and Shopping snapshot fixtures.

A production API needs COOKIE_RECIPE_RETENTION_REPORT from a separate trusted observer. A temporary
broker outage can reuse the previous good observation for five minutes. A proven gap requires
[owner reconciliation](ops/recovery.md). The development overlay observes its own test stream.
