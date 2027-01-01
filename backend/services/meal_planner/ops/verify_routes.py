"""Exercise the local Planner Caddyfile without starting the application stack."""
from http.client import HTTPSConnection
from pathlib import Path
import ssl
import subprocess
import time


def verify_routes(proxy):
    fixture = Path(__file__).with_name("routes.Caddyfile").resolve()
    mounts = {v["target"]: v["source"] for v in proxy["volumes"] if v["read_only"]}
    args = ["docker", "run", "--rm", "-d", "-p", "127.0.0.1::8091", "-v", f"{fixture}:/routes.Caddyfile:ro"]
    for target in ("/etc/caddy/Caddyfile", "/tls/server.pem", "/tls/server.key"):
        args.extend(["-v", f"{mounts[target]}:{target}:ro"])
    for host in ("recipe-api", "meal-planner-api", "planning-health", "planning-user"):
        args.extend(["--add-host", f"{host}:127.0.0.1"])
    container = subprocess.check_output(
        [*args, proxy["image"], "caddy", "run", "--config", "/routes.Caddyfile", "--adapter", "caddyfile"],
        text=True,
    ).strip()
    try:
        address = subprocess.check_output(["docker", "port", container, "8091/tcp"], text=True)
        port = int(address.rsplit(":", 1)[1])
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        context.load_verify_locations(cafile=".cache/meal-planner/public/ca.pem")

        def request(method, uri, token=None):
            client = HTTPSConnection("localhost", port, context=context, timeout=5)
            try:
                client.request(method, uri, headers={"Authorization": token} if token else {})
                response = client.getresponse()
                return response.status, response.read().decode()
            finally:
                client.close()

        for attempt in range(50):
            try:
                request("GET", "/")
                break
            except (ConnectionError, ssl.SSLEOFError):
                if attempt == 49:
                    raise
                time.sleep(0.1)

        check_routes(request)
    finally:
        subprocess.run(["docker", "rm", "-f", container], check=True, stdout=subprocess.DEVNULL)


def check_routes(request):
    for path, target in (("/v1/meal-plans", "planner"), ("/v1/health", "health"),
                         ("/v1/me/ingredient-exclusions", "user")):
        assert request("GET", path) == (200, target), path

    for path in ("/v1/ingredients", "/v1/ingredients/search/extra", "/v1/cooking-history/extra",
                 "/v1/cooking-history-export", "/operator/v1/ingredients", "/healthz", "/readyz"):
        assert request("GET", path)[0] == 404, path
    assert request("POST", "/internal/v1/recipes/resolve")[0] == 404

    history = "/v1/cooking-history?recipeId=52ac1d7e-a21c-4c36-abbb-c528218eea48&status=COMPLETED&cursor=abc&limit=2"
    search = "/v1/ingredients/search?q=%D1%81%D1%8B%D1%80%20%26%20salt&cursor=xyz&limit=5"
    for uri in (history, search):
        assert request("POST", uri)[0] == 404, uri

    failures = []
    for method, uri in (("GET", history), ("GET", search), ("GET", "/v1/recipes"),
                        ("POST", "/v1/cooking-sessions/123/complete")):
        token = "Bearer route-check"
        actual = request(method, uri, token)
        if actual != (200, f"recipe {method} {uri} {token}"):
            failures.append((method, uri, actual))
        if request(method, uri) != (401, "recipe"):
            failures.append((method, uri, "expected upstream 401"))
    assert not failures, failures
