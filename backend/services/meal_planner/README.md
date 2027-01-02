# Meal Planner

[Release invariants MP01–MP18](../../../docs/architecture/meal-planner.md) govern changes to this service.

Run meal_planner.jar with COOKIE_MEAL_PLANNER_MODE=migrate using the separate SPRING_FLYWAY_* credentials.
The api mode reads COOKIE_MEAL_PLANNER_DATABASE_URL, COOKIE_MEAL_PLANNER_DATABASE_USER and
COOKIE_MEAL_PLANNER_DATABASE_PASSWORD. Only /v1 routes are public. Keep /readyz and /healthz private.
No production entitlement source is registered. For dev/test configure the [separate issuer](../../tools/planning-fixture/README.md)
and set COOKIE_PLANNER_FIXTURE_ORIGIN and COOKIE_PLANNER_FIXTURE_CREDENTIAL. No private signing keys belong here.

## Mobile API

GET and PATCH /v1/meal-planner/preferences manage an ordered template, time and difficulty preferences,
batch cooking and ingredients to avoid in suggestions. Use expectedRevision and a UUIDv4 command key.
Mandatory exclusions remain in User under /v1/me/ingredient-exclusions and apply to manual choices.

Read 1–31 inclusive dates with GET /v1/meal-plans?from=…&to=…. Each week contains only the requested
days and their cooks, with preparation times and an optional public photo. Check missingDays and jobs
for outstanding work. Use recalculationAvailable before offering a remaining-day recalculation.
Multi-week reads retry once when User override revisions differ. Expect 409 INPUT_CHANGED
if the retry still disagrees and 503 when User or Health is unavailable. A single week can still return
the menu without a current cheat-day marker.
The scheduler starts the first and subsequent weeks automatically. POST /v1/meal-plans/{planId}/regenerate
accepts an expected revision and explicit confirmation. No caller-supplied generation dates are accepted.

First-week push is off unless the user opts in. Recover the job ID and choice in the calendar
from jobs[].notifyWhenReady while pending or running, then from week.firstWeekNotification.
Only send PUT /v1/meal-plan-generations/{jobId}/notification when the user changes that choice.
New opt-ins for a published week close at the earlier of Pro expiry and the start of day two
in the plan zone. A late opt-in returns 409 NOTIFICATION_UNAVAILABLE.
Set enabled=false with a fresh command key to withdraw consent. The latest intent cancels queued
delivery once consumed. A push accepted by the external provider cannot be recalled.
Subsequent weeks follow the Notification category settings.

Published menus are available immediately. Regeneration is limited to future, unused weeks
without pending cooking or diary operations. Prior committed use still counts after cancellation.
User owns up to three cheat days per month. A marker change preserves meals and portions.
Only TRAVEL_SKIPPED dates omit automatic meals. Progress evaluates day credit independently.

Submit ADD, REMOVE, MOVE, RESIZE, REPLACE and SHUFFLE through the same /changes endpoint.
Use the returned affectedDays and cooks to refresh local state. Keep changeId and revision for quick undo.
For a replacement use POST /v1/meal-plans/{planId}/items/{itemId}/alternatives.
For an empty slot use POST /v1/meal-plans/{planId}/days/{date}/meals/{mealType}/alternatives
with the current expectedRevision. Pass the selected selection and servingCount to ADD.
Follow nextCursor even on an empty search page. Restart the search if the filters or catalog change.
POST /v1/meal-plan-ingredients/preview accepts from and to alone. Its planVersions can fence a later request.

## Health goals

For interactive requests Health requires the delegated access token. A scheduled
job needs a separate health.planning.scheduled grant with audience health, bound
to the job, cycle, account and inclusive seven-day window. Each call uses a
meal_planner workload token scoped to Health. No tokens enter stored inputs.
A 5-second call deadline includes the 2-second connect timeout. The client
rejects redirects and responses over 512 KiB. Failed calls do not authorize
generation. Retry follows the existing bounded job policy.

Every new context discards goal fields from older User versions. The current
Health response contributes to the digest checked again before publication.
A delayed User completion event cannot prevent generation after Health accepts
a goal. Missing, paused and personal-only targets disable automatic generation
and shuffling for the affected dates. Existing meals, manual editing and
mandatory allergy and ingredient checks stay available. Published snapshots
keep the expanded format for historical reads.

## Solver

The domain uses half servings, exact per-allocation nutrition from Recipe and a single growable
cook per recipe. A partial batch can temporarily have odd parity only if there is another compatible
slot. Candidate sets use deterministic, seeded ordering. Search widens from 48 to 96 configurations
per slot if needed. A truncated search without a validated solution reports SEARCH_BUDGET_EXHAUSTED.
[Quality method and limitations](quality/method.md).

## Local deployment

Use JDK 25, Docker Compose v2 with !reset support, Python 3, OpenSSL and keytool. From the repository root:

~~~sh
make meal-planner-dev-credentials
make meal-planner-up
python3 backend/services/meal_planner/ops/verify-compose.py
curl --cacert .cache/meal-planner/public/ca.pem -i 'https://localhost:8091/v1/meal-plans?from=2026-12-15&to=2026-12-21'
make meal-planner-down
~~~

An anonymous calendar read must return 401. The local Caddy route returns 404 for probes,
operator paths, internal operations and issuer endpoints. The three Planner roles report /readyz
and /healthz on port 8090 inside the deployment network. Check migration and provisioning exit
codes before enabling traffic. The publisher does not need grant material or User access.

The overlay uses isolated PostgreSQL databases and User WAL capture.
Public /v1/health and /v1/me routes share the local TLS listener. Planner reads
calendar and exclusions from User, nutrition targets by date from Health. Both
API and worker require COOKIE_MEALPLANNER_HEALTHORIGIN and
COOKIE_MEALPLANNER_HEALTHWORKLOADPATH. Refresh the dev credentials and recreate
the workload issuer, TLS proxy and callers together when upgrading the overlay.
The first run creates an
empty manifest under .cache/meal-planner/manifest/periods.json. Use the separate
[fixture format](../../tools/planning-fixture/README.md) with a test Identity account, completed
User onboarding, accepted targets and reviewed Recipe configurations. Only supply Pro state and its
account revision. The API process imports changes from the dev fixture into PostgreSQL. Use a newer
revision for every activation, extension, expiry or revocation. Keep validFrom on continuous renewals.
Planner derives dates, job IDs and cycle IDs locally. Its worker selects due accounts in batches of
up to 64 and requests scoped grants separately. See [ADR 0025](../../../docs/adr/0025-meal-planner-service.md)
for the planned JetStream delivery contract and [ADR 0024](../../../docs/adr/0024-delegated-planning-access.md)
for the grant boundary.
Dev Recipe access also needs the same account in COOKIE_RECIPE_LOCAL_PRO before starting Compose. Never copy real account
data into this environment. Provisioning preserves generated secrets and database volumes.

## Verification

Run make meal-planner-contracts, make meal-planner-test, make meal-planner-process-test and
make meal-planner-benchmark. Recipe integration tests exercise the real linked start across two
JVMs and databases. The Planner process suite controls upstream HTTP responses, restarts roles,
and checks real PostgreSQL and JetStream delivery. These tests are complementary. A successful
probe alone does not demonstrate coverage of a weekly menu or delivery to a phone.

See [recovery](ops/recovery.md) for role separation and replay. No production gateway is provisioned.
The Nutrition read boundary remains planned. Exact recalculation returns 503 without that source.
The ingredient preview never submits a Shopping import.
