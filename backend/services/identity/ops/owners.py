"""Provision, recover or disable one fixed administrative owner. Run privately."""

import argparse
import hashlib
import os
import re
import secrets
import subprocess
import sys
import uuid


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=["create", "recover", "disable"])
    parser.add_argument("slot", choices=["1", "2"])
    parser.add_argument("login", help="lowercase owner login, not a consumer email")
    args = parser.parse_args()
    if not os.environ.get("PGSERVICE") or not re.fullmatch(r"[a-z][a-z0-9._-]{2,63}", args.login):
        parser.error("Use a configured PGSERVICE and a valid owner login")
    secret = None if args.command == "disable" else secrets.token_urlsafe(32)
    verifier = "NULL" if secret is None else f"decode('{hashlib.sha256(secret.encode('ascii')).hexdigest()}', 'hex')"
    sql = f"SELECT public.provision_owner('{args.command}', {args.slot}, '{args.login}', {verifier});"
    try:
        # Validated ASCII inputs. Keep SQL off the command line and suppress database diagnostics.
        result = subprocess.run(
            ["psql", "-XAtqw", "--set=ON_ERROR_STOP=1"], input=sql, text=True,
            capture_output=True, check=True, timeout=30,
        )
        uuid.UUID(result.stdout.strip())
    except (OSError, ValueError, subprocess.SubprocessError):
        sys.exit("Owner operation failed or outcome unknown. Check audit before manual recovery.")
    if secret:
        print(secret)


if __name__ == "__main__":
    main()
