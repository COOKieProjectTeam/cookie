"""Owner-local, read-only attestation and offline Identity erasure verification."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import stat
import subprocess
import sys
import time
from uuid import UUID

import yaml
from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey, Ed25519PublicKey

ROOT = Path(__file__).resolve().parents[4]
EVENT = "account.deletion.requested"
PLANNED = {"shopping"}
# Owner-local roots only. Their children have cascading or restrictive FKs.
# Food Catalog has a shared product cache and no account-specific rows.
ROOTS = {
    "food_catalog": (),
    "health": ("outbox_events", "assessment_executions", "command_receipts", "import_batches",
               "purge_jobs", "weight_measurements", "activity_source_days", "activity_day_versions",
               "primary_connection_periods", "connections", "connection_summaries"),
    # All planner data including preferences, inputs and unpublished notifications
    # has an account_id FK to this root. The integration test checks the cascades.
    "meal_planner": ("planner_accounts",),
    "media": ("media_objects",),
    "notification": ("push_devices", "settings", "event_projections", "reminder_deadlines",
                     "reminder_occurrences", "delivery_jobs"),
    "nutrition": ("meal_dish_confirmations", "meals", "water_entries", "saved_dishes",
                  "day_versions", "outbox_events", "progress_source_accounts"),
    "progress": ("progress_accounts",),
    "recipe": ("recipe_account_state", "planned_start_attempts"),
    "user": ("profiles", "planning_constraints", "progress_source_accounts", "outbox_events"),
    # Pending logins and email changes have ON DELETE CASCADE session FKs.
    # Detached status receipts hold no account ID or session credentials.
    "web_bff": ("sessions", "deletion_receipts"),
}
SIGNERS = ROOTS.keys() | {"media_storage"}


def owner_database(owner):
    return "web_bff_site" if owner == "web_bff" else owner


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def check_model(root=ROOT):
    """Stop when a new owner or event version needs a reviewed erasure predicate."""
    model = yaml.safe_load((root / "docs/architecture/model/events.yaml").read_text())
    event, = (event for event in model["events"] if event["type"] == EVENT)
    require(event["producer"] == "identity" and event["version"] == 1
            and set(event["consumers"]) == ROOTS.keys() | PLANNED, "unexpected deletion model")
    consumers = set()
    for path in (root / "backend/services").glob("*/service.yaml"):
        descriptor = yaml.safe_load(path.read_text())
        name = descriptor["id"]
        require(name not in PLANNED, "new owner requires erasure support")
        for entry in descriptor["messaging"]["consumes"]:
            if entry["type"] == EVENT:
                require(entry["version"] == 1 and descriptor["database"] == name
                        and name == path.parent.name, "unexpected owner descriptor")
                consumers.add(name)
    require(consumers == ROOTS.keys(), "incomplete deletion ownership")
    services = yaml.safe_load((root / "docs/architecture/model/services.yaml").read_text())
    bff, = (item for item in services["services"] if item["id"] == "web_bff")
    require(bff["instances"]["site"]["database"] == owner_database("web_bff")
            and bff["instances"]["admin"]["database"] != owner_database("web_bff"),
            "unexpected Web BFF database binding")


def execute(sql):
    require(os.environ.get("PGSERVICE"), "a provisioned PGSERVICE is required")
    result = subprocess.run(
        ["psql", "-XAtqw", "--set=ON_ERROR_STOP=1"], input=sql,
        capture_output=True, timeout=30, text=True, check=False,
    )
    # Do not log statement text, connection details, addresses or status hashes.
    require(result.returncode == 0, "database check failed or transaction outcome unknown")
    return result.stdout.strip()


def payload(args, owner, issued):
    return f"cookie.erasure.v2|{args.environment}|{owner}|{args.account}|{args.request}|{issued}".encode("ascii")


def owner_sql(owner):
    subject = "account_id" if owner in ("meal_planner", "media", "recipe", "web_bff") else "user_id"
    column = "owner_id" if owner == "media" else subject
    schema = "web_bff" if owner == "web_bff" else "public"
    checks = [
        f"NOT EXISTS (SELECT FROM {schema}.{table} WHERE {column} = t.{subject})"
        for table in ROOTS[owner]
    ]
    if owner == "web_bff":
        checks.append("EXISTS (SELECT FROM web_bff.store_binding WHERE realm = 'site')")
    if owner == "notification":
        # EMAIL jobs deliberately carry no account ID. Require all ciphertext
        # through deletion to have been scrubbed by the delivery worker.
        checks.append("""NOT EXISTS (SELECT FROM public.delivery_jobs
            WHERE channel = 'EMAIL' AND encrypted_payload IS NOT NULL AND created_at <= t.deleted_at)""")
    # Install only at the data owner with its table-owner role. A restricted
    # reader must never mistake RLS filtering for a completed deletion.
    return f"""
        BEGIN;
        REVOKE ALL ON SCHEMA erasure_evidence_v2 FROM PUBLIC;
        CREATE FUNCTION erasure_evidence_v2.{owner}_check(subject_id uuid, request_id uuid)
        RETURNS boolean LANGUAGE sql STABLE SECURITY DEFINER
        SET search_path = pg_catalog, pg_temp SET row_security = off AS $$
            SELECT EXISTS (
                SELECT FROM {schema}.account_tombstones t
                WHERE t.{subject} = subject_id AND t.deletion_request_id = request_id
                  AND {" AND ".join(checks) or "true"}
            )
        $$;
        REVOKE ALL ON FUNCTION erasure_evidence_v2.{owner}_check(uuid, uuid) FROM PUBLIC;
        GRANT USAGE ON SCHEMA erasure_evidence_v2 TO {owner}_erasure_reader;
        GRANT EXECUTE ON FUNCTION erasure_evidence_v2.{owner}_check(uuid, uuid) TO {owner}_erasure_reader;
        COMMIT;
    """


def sign(path, message):
    with path.open("rb") as stream:
        mode = os.fstat(stream.fileno()).st_mode
        require(stat.S_ISREG(mode) and mode & 0o077 == 0, "private key must be owner-only")
        key = Ed25519PrivateKey.from_private_bytes(stream.read(33))
    return key.sign(message).hex()


def attest(args):
    # Identifiers come only from the fixed owner map. UUIDs are parsed by argparse.
    owner = args.owner
    issued = execute(f"""
        BEGIN READ ONLY;
        SET LOCAL statement_timeout = '15s';
        SELECT floor(extract(epoch FROM statement_timestamp()))::bigint
        WHERE current_database() = '{owner_database(owner)}' AND NOT pg_is_in_recovery()
          AND session_user = '{owner}_erasure_reader'
          AND erasure_evidence_v2.{owner}_check('{args.account}', '{args.request}');
        COMMIT;
    """)
    require(issued.isdecimal(), "owner erasure incomplete")
    print(f"{issued}:{sign(args.key, payload(args, owner, issued))}")


def database_receipt(path):
    with path.open("rb") as stream:
        receipt = stream.read(150)
    match = re.fullmatch(rb"([0-9]{10}):([0-9a-f]{128})\n?", receipt)
    require(match, "invalid owner receipt")
    return int(match[1]), bytes.fromhex(match[2].decode("ascii")), receipt.rstrip(b"\n")


def storage_report(path):
    def unique_fields(pairs):
        fields = dict(pairs)
        require(len(fields) == len(pairs), "duplicate storage report fields")
        return fields

    with path.open("rb") as stream:
        data = stream.read(2049)
    require(len(data) <= 2048, "oversized storage report")
    report = json.loads(data, object_pairs_hook=unique_fields)
    require(type(report) is dict, "invalid storage report")
    return report


def storage_message(args, report, media):
    # A retired generation can be written after Media sweeps the last SQL row.
    # Require an independent inventory of the entire storage namespace, after
    # the exact database check and after fencing all possible late writers.
    fenced, started, finished = (report[k] for k in ("writers_fenced_at", "scan_started_at", "scan_finished_at"))
    require(all(type(t) is int for t in (fenced, started, finished)), "invalid scan times")
    now = time.time()
    require(0 < fenced <= started and now - 900 <= media[0] <= started <= finished <= now,
            "incomplete or stale storage scan")
    expected = {
        "environment": args.environment, "account": str(args.account), "request": str(args.request),
        "media_receipt_sha256": hashlib.sha256(media[2]).hexdigest(),
        "writers_fenced_at": fenced, "scan_started_at": started, "scan_finished_at": finished,
        "all_buckets": True, "all_objects": True, "all_versions": True, "all_uploads": True,
        "errors": 0, "orphans": 0, "retired_generations_present": 0,
        "account_objects": 0, "account_versions": 0, "unresolved_uploads": 0,
    }
    # Canonical serialization distinguishes 0 from false and 1 from true.
    canonical = json.dumps(expected, sort_keys=True, separators=(",", ":"))
    require(json.dumps(report, sort_keys=True, separators=(",", ":")) == canonical, "storage not reconciled")
    return b"cookie.erasure.media-storage.v2|" + canonical.encode("ascii")


def attest_storage(args):
    report = storage_report(args.scan)
    message = storage_message(args, report, database_receipt(args.media_receipt))
    print(json.dumps({**report, "signature": sign(args.key, message)}))


def verify(args):
    require(args.trust.resolve() != args.evidence.resolve(), "use an independent trust store")
    require({p.name for p in args.evidence.iterdir()} == {f"{owner}.receipt" for owner in SIGNERS},
            "expected one receipt per owner")
    keys = {owner: (args.trust / f"{owner}.pub").read_bytes() for owner in SIGNERS}
    require(len(set(keys.values())) == len(SIGNERS), "owner keys must be independent")
    timestamps = []
    receipts = {owner: database_receipt(args.evidence / f"{owner}.receipt") for owner in ROOTS}
    for owner in sorted(ROOTS):
        issued, signature, _ = receipts[owner]
        Ed25519PublicKey.from_public_bytes(keys[owner]).verify(signature, payload(args, owner, issued))
        timestamps.append(issued)
    report = storage_report(args.evidence / "media_storage.receipt")
    signature = bytes.fromhex(report.pop("signature"))
    message = storage_message(args, report, receipts["media"])
    Ed25519PublicKey.from_public_bytes(keys["media_storage"]).verify(signature, message)
    timestamps.append(report["scan_finished_at"])
    now = time.time()
    require(now - 900 <= min(timestamps) <= max(timestamps) <= now, "receipt outside permitted window")
    return min(timestamps), max(timestamps)


def finalize(args):
    oldest, newest = verify(args)
    owners = ",".join(sorted(ROOTS))
    result = execute(f"""
        BEGIN ISOLATION LEVEL READ COMMITTED;
        SET LOCAL statement_timeout = '15s';
        SET LOCAL lock_timeout = '2s';
        SELECT public.finalize_identity_erasure('{args.account}', '{args.request}',
            '{{{owners}}}', {oldest}, {newest});
        {'COMMIT' if args.apply else 'ROLLBACK'};
    """)
    require(result == "t", "unexpected database response")
    print("Erasure committed." if args.apply else "Erasure checks passed. Dry run rolled back.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    common = argparse.ArgumentParser(add_help=False)
    common.add_argument("--account", required=True, type=UUID)
    common.add_argument("--request", required=True, type=UUID)
    common.add_argument("--environment", required=True)
    commands = parser.add_subparsers(required=True)
    installer = commands.add_parser("owner-sql", help="print owner-local provisioning SQL for review")
    installer.add_argument("--owner", required=True, choices=sorted(ROOTS))
    installer.set_defaults(run=lambda args: print(owner_sql(args.owner)))
    signer = commands.add_parser("attest", parents=[common])
    signer.add_argument("--owner", required=True, choices=sorted(ROOTS))
    signer.add_argument("--key", required=True, type=Path)
    signer.set_defaults(run=attest)
    storage = commands.add_parser("attest-storage", parents=[common])
    storage.add_argument("--key", required=True, type=Path)
    storage.add_argument("--scan", required=True, type=Path)
    storage.add_argument("--media-receipt", required=True, type=Path)
    storage.set_defaults(run=attest_storage)
    verifier = commands.add_parser("finalize", parents=[common])
    verifier.add_argument("--trust", required=True, type=Path)
    verifier.add_argument("--evidence", required=True, type=Path)
    verifier.add_argument("--apply", action="store_true", help="commit this irreversible erasure")
    verifier.set_defaults(run=finalize)
    args = parser.parse_args()
    try:
        if hasattr(args, "environment"):
            require(re.fullmatch(r"[a-z0-9-]{1,48}", args.environment), "invalid environment")
        check_model()
        args.run(args)
    except (OSError, ValueError, KeyError, TypeError, InvalidSignature, subprocess.TimeoutExpired, yaml.YAMLError):
        sys.exit("Erasure check failed. Verify the model, owner proofs and database state before retrying.")


if __name__ == "__main__":
    main()
