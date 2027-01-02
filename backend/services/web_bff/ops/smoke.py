"""Verify the actual local Caddy routes without trusting its CA system-wide."""
from http.client import HTTPSConnection
from http.cookies import SimpleCookie
import json
from pathlib import Path
import socket
import ssl
import subprocess
import time


COMPOSE = ["docker", "compose", "-f", "deploy/docker/web-bff.compose.yaml"]
SITE = "site.localhost"
ADMIN = "admin.localhost"


def request(host, path, *, status=200, method="GET", cookies=None, proof=None, login=None, origin=None):
    headers = {"Accept": "application/json"}
    if cookies:
        headers["Cookie"] = "; ".join(f"{key}={value}" for key, value in cookies.items())
    if method == "POST":
        headers["Origin"] = f"https://{origin or host}:8443"
        headers["X-CSRF-Token"] = proof
    if login:
        headers["Content-Type"] = "application/json"
    connection = HTTPSConnection(host, 8443, timeout=5, context=context)
    try:
        # Preserve the actual Host and TLS server name even on systems without *.localhost DNS.
        connection.sock = context.wrap_socket(socket.create_connection(("127.0.0.1", 8443), 5), server_hostname=host)
        connection.request(method, path, json.dumps(login) if login else None, headers)
        response = connection.getresponse()
        if response.status != status:
            raise AssertionError(f"{host} {method} {path} expected {status}, got {response.status}")
        if status == 204 and response.headers.get_all("Set-Cookie"):
            raise AssertionError("Late logout could overwrite a later session")
        if cookies is not None:
            for value in response.headers.get_all("Set-Cookie", []):
                for name, cookie in SimpleCookie(value).items():
                    if not (cookie["secure"] and cookie["httponly"] and cookie["samesite"] == "Strict"
                            and cookie["path"] == "/" and not cookie["domain"]):
                        raise AssertionError("Cookie policy missing")
                    if cookie["max-age"] == "0":
                        cookies.pop(name, None)
                    else:
                        cookies[name] = cookie.value
        if status == 200:
            session = json.loads(response.read())
            if set(session) != {"authenticated", "csrfToken"} or "no-store" not in response.headers["Cache-Control"]:
                raise AssertionError("Unexpected session payload or caching policy")
            return session
    finally:
        connection.close()


def smoke():
    settings = Path(".cache/web-bff/site-api.credentials").read_text(encoding="ascii")
    password = dict(line.split("=", 1) for line in settings.splitlines())["COOKIE_WEB_BFF_DEMO_PASSWORD"]
    sensitive = [password]
    login = {"email": "demo@example.invalid", "password": password}
    for host in (SITE, ADMIN):
        for path in ("/healthz", "/readyz", "/actuator", "/v1/auth/jwks", "/api/login"):
            request(host, path, status=404)
        cookies = {}
        anonymous = request(host, "/api/session", cookies=cookies)
        if anonymous["authenticated"] or set(cookies) != {"__Host-web-csrf" if host == SITE else "__Host-admin-csrf"}:
            raise AssertionError("Invalid anonymous state")
        proof = anonymous["csrfToken"]
        sensitive.extend([proof, *cookies.values()])
        if host == ADMIN:
            request(host, "/api/login", method="POST", status=403, cookies=cookies, proof=proof, login=login)
            continue
        request(host, "/api/login", method="POST", status=403, cookies=cookies, proof=proof, login=login, origin=ADMIN)
        signed = request(host, "/api/login", method="POST", cookies=cookies, proof=proof, login=login)
        if not signed["authenticated"] or not request(host, "/api/session", cookies=cookies)["authenticated"]:
            raise AssertionError("Local demo session unavailable")
        if request(ADMIN, "/api/session", cookies={"__Host-admin": cookies["__Host-web"]})["authenticated"]:
            raise AssertionError("Site credential accepted as an admin")
        stale = cookies.copy()
        sensitive.extend([signed["csrfToken"], *stale.values()])
        request(host, "/api/logout", method="POST", status=204, cookies=cookies, proof=signed["csrfToken"])
        if cookies != stale or request(host, "/api/session", cookies=cookies)["authenticated"]:
            raise AssertionError("Session survived logout")
        if stale["__Host-web-csrf"] == cookies["__Host-web-csrf"]:
            raise AssertionError("Expected new anonymous proof after logout")
        request(host, "/api/login", method="POST", status=403, cookies=cookies, proof=signed["csrfToken"], login=login)
    logs = subprocess.check_output([*COMPOSE, "logs", "--tail=300", "site", "admin", "gateway"])
    if any(secret.encode() in logs for secret in sensitive):
        raise AssertionError("A browser credential was written to application or gateway logs")


if __name__ == "__main__":
    deadline = time.monotonic() + 90
    while True:
        try:
            pem = subprocess.check_output(
                [*COMPOSE, "exec", "-T", "gateway", "cat", "/data/caddy/pki/authorities/local/root.crt"],
                text=True,
            )
            context = ssl.create_default_context(cadata=pem)
            for realm in ("site", "admin"):
                for probe in ("healthz", "readyz"):
                    raw = subprocess.check_output(
                        [*COMPOSE, "exec", "-T", "gateway", "wget", "-qO-", f"http://{realm}:8090/{probe}"],
                        stderr=subprocess.DEVNULL,
                    )
                    if json.loads(raw) != {"status": "ok"}:
                        raise AssertionError(f"{realm} failed /{probe}")
            break
        except subprocess.CalledProcessError:
            if time.monotonic() > deadline:
                raise
            time.sleep(2)
    smoke()
    print("Web BFF passed local HTTPS checks for site and admin.")
