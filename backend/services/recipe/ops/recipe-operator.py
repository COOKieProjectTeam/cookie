"""Local recipe editor. TLS verification is mandatory, including for development."""

import argparse
import base64
import getpass
import http.client
import json
from pathlib import Path
import ssl
import sys
import uuid
from urllib.parse import quote


def reject_nonfinite(_):
    raise ValueError("Non-finite JSON number")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=["import", "report", "review", "publish", "revoke", "request"])
    parser.add_argument("--password-stdin", action="store_true")
    parser.add_argument("--profile", required=True, choices=["editor-a", "editor-b"])
    parser.add_argument("--directory", type=Path, default=Path(".cache/recipe"))
    parser.add_argument("--file", "--review-file", type=Path)
    parser.add_argument("--batch-id", type=uuid.UUID)
    parser.add_argument("--key", type=uuid.UUID, default=uuid.uuid4())
    parser.add_argument("--version", type=int)
    parser.add_argument("--recipe-version", type=int)
    parser.add_argument("--path")
    parser.add_argument("--port", type=int, default=8089)
    parser.add_argument("--method", choices=["GET", "POST", "PUT"], default="GET")
    args = parser.parse_args()
    folder = args.directory
    context = ssl.create_default_context(cafile=str(folder / "ca.pem"))
    context.load_cert_chain(folder / (args.profile + ".pem"), folder / (args.profile + ".key"))
    routes = {
        "import": ("POST", "imports"),
        "report": ("GET", f"imports/{args.batch_id}"),
        "publish": ("POST", "publications"),
        "revoke": ("POST", f"recipes/{args.path}/versions/{args.recipe_version}/revoke"),
        "review": ("POST", f"recipes/{args.path}/draft/review"),
    }
    if args.action == "revoke" and not (args.recipe_version and args.version and args.path):
        parser.error("revoke requires --path, --version and --recipe-version")
    method, path = routes.get(args.action, (args.method, args.path))
    data = json.loads(args.file.read_bytes()) if args.file else None
    if args.action == "import" and data and "items" not in data:
        data = dict(formatVersion=1, items=[dict(expectedEditVersion=args.version or 0, document=data)])
    password = input() if args.password_stdin else getpass.getpass("Operator password: ")
    auth = base64.b64encode(f"{args.profile}:{password}".encode()).decode()
    headers = {"Authorization": "Basic " + auth, "Content-Type": "application/json"}
    if method != "GET":
        headers["Idempotency-Key"] = str(args.key)
        print("Idempotency-Key", args.key, file=sys.stderr)
    if args.version is not None:
        if args.version:
            headers["If-Match"] = f'"{args.version}"'
        else:
            headers["If-None-Match"] = "*"
    conn = http.client.HTTPSConnection("localhost", args.port, context=context, timeout=30)
    body = (
        json.dumps(data, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        if data is not None
        else None
    )
    conn.request(method, "/operator/v1/" + quote(path, safe="/?&=%"), body, headers)
    response = conn.getresponse()
    try:
        result = json.load(response, parse_constant=reject_nonfinite)
    except (ValueError, RecursionError, http.client.IncompleteRead):
        request_id = response.getheader("X-Request-Id")
        suffix = f" (X-Request-Id {request_id})" if request_id and request_id.isprintable() else ""
        print(f"HTTP {response.status}{suffix} returned invalid or empty JSON", file=sys.stderr)
        raise SystemExit(1) from None
    finally:
        conn.close()
    print(json.dumps(result, ensure_ascii=False, indent=2))
    if response.status >= 300:
        raise SystemExit(1)
    if args.action == "import":
        items = result.get("items") if isinstance(result, dict) else None
        if not isinstance(items, list) or not items or not all(
            isinstance(item, dict) and item.get("status") in ("ERROR", "SAVED", "UNCHANGED") for item in items
        ):
            print("Invalid import report", file=sys.stderr)
            raise SystemExit(1)
        failures = sum(item["status"] == "ERROR" for item in items)
        if failures:
            raise SystemExit(3 if failures == len(items) else 2)


if __name__ == "__main__":
    main()
