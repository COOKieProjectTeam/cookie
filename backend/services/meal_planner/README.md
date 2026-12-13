# Meal Planner

[Release invariants MP01–MP18](../../../docs/architecture/meal-planner.md) govern changes to this service.

Run meal_planner.jar with COOKIE_MEAL_PLANNER_MODE=migrate using the separate SPRING_FLYWAY_* credentials.
The api mode reads COOKIE_MEAL_PLANNER_DATABASE_URL, COOKIE_MEAL_PLANNER_DATABASE_USER and
COOKIE_MEAL_PLANNER_DATABASE_PASSWORD. Only /v1 routes are public. Keep /readyz and /healthz private.
No production entitlement source is registered. For dev/test configure the [separate issuer](../../tools/planning-fixture/README.md)
and set COOKIE_PLANNER_FIXTURE_ORIGIN and COOKIE_PLANNER_FIXTURE_CREDENTIAL. No private signing keys belong here.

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
curl --cacert .cache/meal-planner/public/ca.pem -i https://localhost:8091/v1/meal-plans/by-date?date=2026-12-15
make meal-planner-down
~~~

An anonymous calendar read must return 401. The local Caddy route returns 404 for probes,
operator paths, internal operations and issuer endpoints. The three Planner roles report /readyz
and /healthz on port 8090 inside the deployment network. Check migration and provisioning exit
codes before enabling traffic. The publisher does not need grant material or User access.

The overlay uses isolated PostgreSQL databases, Health and User WAL capture.
Public /v1/health and /v1/me routes share the local TLS listener. Each service receives
its own assessment decryption key. Only Health can sign a receipt. The Planner receives
only the accepted goal through User. The first run creates an
empty manifest under .cache/meal-planner/manifest/periods.json. Use the separate
[fixture format](../../tools/planning-fixture/README.md) with a test Identity account, completed
User onboarding, accepted targets and reviewed Recipe configurations. A fixture assignment must
match the server's seven-date window. Use a new job ID for each distinct attempt and keep the
cycle ID across uninterrupted weeks. For a missed start, authorize a new cycle starting tomorrow.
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
