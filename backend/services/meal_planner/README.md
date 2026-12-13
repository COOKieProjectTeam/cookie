# Meal Planner

[Release invariants MP01–MP18](../../../docs/architecture/meal-planner.md) govern changes to this service.

Run meal_planner.jar with COOKIE_MEAL_PLANNER_MODE=migrate using the separate SPRING_FLYWAY_* credentials.
The api mode reads COOKIE_MEAL_PLANNER_DATABASE_URL, COOKIE_MEAL_PLANNER_DATABASE_USER and
COOKIE_MEAL_PLANNER_DATABASE_PASSWORD. Only /v1 routes are public. Keep /readyz and /healthz private.
No production entitlement source is registered. For dev/test configure the [separate issuer](../../tools/planning-fixture/README.md)
and set COOKIE_PLANNER_FIXTURE_ORIGIN and COOKIE_PLANNER_FIXTURE_CREDENTIAL. No private signing keys belong here.
