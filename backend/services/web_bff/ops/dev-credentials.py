"""Create independent, local-only credentials once per pair of database volumes."""
from base64 import b64decode, b64encode, urlsafe_b64encode
import hmac
import os
from pathlib import Path
from secrets import token_bytes, token_urlsafe
from tempfile import TemporaryDirectory


def generate(realm: str, folder: Path) -> None:
    owner, runtime = token_urlsafe(32), token_urlsafe(32)
    roles = {
        "postgres": {
            "POSTGRES_PASSWORD": token_urlsafe(32),
            "WEB_BFF_OWNER_PASSWORD": owner,
            "WEB_BFF_APP_PASSWORD": runtime,
        },
        "migrate": {"SPRING_FLYWAY_PASSWORD": owner},
        "api": {
            "COOKIE_WEB_BFF_DATABASE_PASSWORD": runtime,
            "COOKIE_WEB_BFF_KEY": b64encode(token_bytes(32)).decode("ascii"),
        },
    }
    if realm == "site":
        roles["api"]["COOKIE_WEB_BFF_DEMO_PASSWORD"] = token_urlsafe(32)
    for role, settings in roles.items():
        with (folder / f"{realm}-{role}.credentials").open("x", encoding="ascii", newline="\n") as stream:
            for name, value in settings.items():
                stream.write(f"{name}={value}\n")


def ensure_binding(realm: str, folder: Path) -> None:
    # Keep migration and initdb separate from API passwords and session keys.
    credentials = (folder / f"{realm}-api.credentials").read_text(encoding="ascii")
    key = b64decode(dict(line.split("=", 1) for line in credentials.splitlines())["COOKIE_WEB_BFF_KEY"], validate=True)
    if len(key) != 32:
        raise ValueError(f"Invalid Web BFF key length for {realm}")
    context = f"web-bff/v1/{realm}/https://{realm}.localhost:8443/binding".encode("ascii")
    verifier = urlsafe_b64encode(hmac.digest(key, context, "sha256")).decode("ascii").rstrip("=")
    binding = f"COOKIE_WEB_BFF_BINDING={realm}:{verifier}\n"
    path = folder / f"{realm}-binding.credentials"
    if path.exists():
        if path.read_text(encoding="ascii") != binding:
            raise ValueError(f"Existing Web BFF binding does not match the {realm} API key")
        return
    with path.open("x", encoding="ascii", newline="\n") as stream:
        stream.write(binding)


if __name__ == "__main__":
    os.umask(0o077)
    destination = Path(".cache/web-bff")
    destination.parent.mkdir(exist_ok=True)
    if not destination.exists():
        with TemporaryDirectory(dir=destination.parent) as temp:
            staging = Path(temp) / "credentials"
            staging.mkdir(mode=0o700)
            generate("site", staging)
            generate("admin", staging)
            staging.rename(destination)
    for realm in ("site", "admin"):
        ensure_binding(realm, destination)
