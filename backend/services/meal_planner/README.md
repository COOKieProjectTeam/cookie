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
