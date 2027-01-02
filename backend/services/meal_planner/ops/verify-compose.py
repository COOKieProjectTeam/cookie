"""Check the materialized overlay in memory. Do not write resolved environment or credentials."""
import json
from pathlib import Path
import subprocess

files = ["compose", "recipe.compose", "progress.compose", "meal-planner.compose"]
args = [item for name in files for item in ("-f", "deploy/docker/"+name+".yaml")]
result = subprocess.run(["docker", "compose", "-p", "planner-validation", *args, "config", "--format", "json"],
                        capture_output=True, check=True)
services = json.loads(result.stdout)["services"]
for role in ("api", "worker", "publisher"):
    service = services["meal-planner-"+role]
    env = service["environment"]
    assert env["COOKIE_MEAL_PLANNER_MODE"] == role and env["COOKIE_MEAL_PLANNER_DATABASE_USER"] == "meal_planner_app"
    assert "SPRING_FLYWAY_PASSWORD" not in env and env["COOKIE_MEAL_PLANNER_DATABASE_PASSWORD"]
    assert not service.get("ports")
    for mount in service.get("volumes", []):
        assert mount["read_only"] and not mount["source"].endswith((".jwk", ".key"))
    if role != "publisher":
        for key in ("COOKIE_MEALPLANNER_USERORIGIN", "COOKIE_MEALPLANNER_HEALTHORIGIN", "COOKIE_MEALPLANNER_RECIPEORIGIN", "COOKIE_PLANNER_FIXTURE_ORIGIN"):
            assert env[key].startswith("https://planning-tls:")
for name in ("recipe-api", "planning-user", "planning-health", "planning-issuer", "planning-workloads", "planning-user-capture"):
    assert not services[name].get("ports")
health = services["planning-health"]
user = services["planning-user"]
user_migration = services["planning-health-migrate"]["depends_on"].get("planning-user-migrate", {})
assert user_migration.get("condition") == "service_completed_successfully" and user_migration.get("required", True), (
    "Health must wait for User to verify that all legacy goal attempts have finished"
)
for service in (health, user):
    env = service["environment"]
    assert not any(key.startswith("COOKIE_USER_ASSESSMENT_") for key in env)
    assert any(v["target"] == "/public" and v["read_only"] for v in service["volumes"])
assert health["environment"]["COOKIE_HEALTH_RECEIPT_KEY_PATH"] == "/receipts.jwk"
assert health["environment"]["COOKIE_HEALTH_ASSESSMENT_DECRYPTION_KEYS"] == "/health-assessment.jwks"
assert health["environment"]["COOKIE_HEALTH_RECEIPT_VERIFICATION_KEYS"] == "/public/receipts.json"
assert health["environment"]["COOKIE_HEALTH_USER_TOKEN_PATH"] == "/tokens/user"
assert health["environment"]["COOKIE_HEALTH_USER_ORIGIN"] == "https://planning-tls:8444"
assert not any(key.startswith("COOKIE_HEALTH_") for key in user["environment"])
for target in ("/receipts.jwk", "/health-assessment.jwks"):
    assert any(v["target"] == target and v["read_only"] for v in health["volumes"])
assert not any(v["source"].endswith((".jwk", ".jwks")) for v in user["volumes"])
assert "COOKIE_HEALTH_ASSESSMENT_DECRYPTION_KEYS" not in user["environment"]
assert "COOKIE_HEALTH_RECEIPT_KEY_PATH" not in user["environment"]
ports = services["planning-tls"]["ports"]
assert len(ports)==1 and ports[0]["host_ip"]=="127.0.0.1" and ports[0]["target"]==8091
public = Path("deploy/docker/meal-planner.Caddyfile").read_text().split("https://localhost:8091 {", 1)[1]
assert "respond 404" in public and "meal-planner-api:8090" in public
assert all(path not in public for path in ("/internal", "/operator", "/healthz", "/readyz", "/grant", "/changes", "/planned-start"))
print("Planner overlay roles, credential mounts, origins and public listener verified")
