# Erasure reconciliation

An accepted request keeps the account locked and the address reserved. Completion
requires matching, permanent tombstones for the same account and request in
every implemented owner, an empty owner-specific data check, and completion of
Media object cleanup. Delivery, replay, an empty inbox or absence of a service
never counts as proof. Owners check their own primary databases. Identity never
opens a connection to another service. Missing evidence leaves the request
pending and eligible for replay.

A dedicated offline verifier checks ten database owners' Ed25519 signatures
and an independent signature from the Media storage owner before it can call
an operator-only Identity function. One transaction
removes the login, sessions, factors, pending credentials and matching outbox
records. It preserves anti-replay evidence and replaces the pending request
with a minimal 30-day status receipt. A new signup receives a new account UUID.
Downstream tombstones stay in place to reject late events for the old UUID.

When an account changes address, V013 binds its losing legacy registrations
and their verification emails to the departing owner in the same transaction.
The links stay local to Identity. The address can be claimed again immediately.
Erasing either owner leaves the other's attempts and mail intact. A retry of
the original registration still verifies the proof and request fingerprint
after the stored address is scrubbed.

## Provisioning and rollout

Run from the root of the reviewed release checkout on a managed host with
Python 3.11+, psql and a locked-down libpq service file. Commands never take
a DSN, password or key material on the command line.

```sh
python3 -m venv .cache/erasure
.cache/erasure/bin/python -m pip install -r backend/services/identity/ops/requirements.txt
PY=.cache/erasure/bin/python
OPS=backend/services/identity/ops
```

1. Pause finalization and retire old verifiers before upgrading any database.
   Revoke their access and terminate existing operator sessions. Apply the
   service migrations, including Identity V016 and Web BFF V008, and retire old writers,
   publishers, consumers and Media workers. Confirm tombstone enforcement on late activation, imports,
   retries and restores. Pause all finalization on partial rollout, restore,
   schema drift, unresolved Media object deletion or loss of event history.
   Reconcile the affected owners first, including Progress source repair and
   Meal Planner deletion replay for requests accepted before its deployment.
2. Use isolated database signing contexts for `food_catalog`, `health`, `meal_planner`, `media`,
   `notification`, `nutrition`, `progress`, `recipe`, `user` and `web_bff`. Provision
   `media_storage` separately under the bucket owner's control. Keep its signer
   and private key unavailable to the Media database operator and verifier.
   Missing any of the eleven signers blocks erasure. Shopping is still planned.
   Adding its descriptor or changing event ownership stops this
   protocol pending review of the predicates and the SQL owner list.
3. At each database owner create a login named `<owner>_erasure_reader` with CONNECT
   only to its own primary. Have the database administrator create an empty
   schema owned by the table owner. For example, on Meal Planner run
   `CREATE SCHEMA erasure_evidence_v2 AUTHORIZATION meal_planner_owner`.
   Substitute the local table owner in each database. This keeps database
   CREATE privileges out of the migrator and the reader.
   Run `"$PY" "$OPS/erasure.py" owner-sql --owner "$OWNER"` to print the
   function and grants. Review and apply them once as the table owner.
   The separate `erasure_evidence_v2` schema grants the reader
   only EXECUTE on its local check and schema USAGE. Row security that would
   hide remaining data fails the check. Install no cross-service credentials.
   On upgrade revoke the old reader's access to `erasure_evidence` and its v1
   function. Provision v2 on every owner, including existing databases.
   The v2 checks include Recipe planned starts and User planning constraints.
   Meal Planner requires the matching tombstone and absence of the planner
   account, whose foreign keys cascade to plans, preferences, inputs and outbox.
   Notification preferences remain covered by its settings check.
   For `web_bff`, provision `web_bff_erasure_reader` on `web_bff_site` only.
   The checker requires the site binding, the matching tombstone and no sessions
   or account-bound deletion receipts. Foreign keys remove linked login attempts
   and pending address changes with the session. A receipt detached from the
   account remains usable in its original browser after logout. Neither the
   admin database nor the browser status receipt can attest site erasure.
   The site keeps the encrypted capability while a request is pending. Each
   marker renewal preserves unresolved receipts for 395 days, covering the
   browser cookie's 365 days and Identity's 30 days after completion. A
   confirmed DELETED response fixes expiry at completion plus 30 days.
   A single 404 or a 503 cannot retire a receipt. Two empty, non-cacheable
   Identity 404s at least 30 days apart, with no successful lookup or fresh
   submission between them, allow removal of an otherwise stale capability.
   Active submissions and retries still in their backoff window are exempt.
   The site consumes `cookie.events.account.deletion.requested.v1` from
   `COOKIE_EVENTS` as `web-bff-site-deletion-v1`. Limit broker rights to
   that durable and its replies. If delivery fails, resolve any quarantined
   events and reconcile pending requests before authorizing finalization.
4. Provision a distinct raw 32-byte Ed25519 private key per owner and
   environment, owner-readable only. Keep the corresponding raw public keys
   on the verifier as `<owner>.pub` under a separately provisioned read-only
   trust directory. Use authenticated database connections to pinned
   primaries and synchronized clocks. Keep private keys out of Identity.
5. Only after cutover, give the isolated verifier an
   `identity_erasure_operator` login. Its database function trusts the verifier
   to check signatures. Restrict its credential, executable, checkout,
   environment, trust directory and command arguments to managed automation.
   Do not grant the role to people or application processes. Keep the
   credential unavailable during mixed-version operation. Retire every
   previous verifier, terminate its sessions and rotate its credentials
   before enabling this release. Discard v1 proofs and collect fresh v2 proofs
   including a new storage scan. V016 checks the ten owner names, and the
   verifier checks the protocol version and independent storage evidence.
   Pause finalization again before any rollback and revoke verifier access.
   Limit the verifier's grants to the following.

```sql
GRANT CONNECT ON DATABASE identity TO identity_erasure_operator;
GRANT USAGE ON SCHEMA public TO identity_erasure_operator;
GRANT EXECUTE ON FUNCTION finalize_identity_erasure(uuid, uuid, text[], bigint, bigint)
    TO identity_erasure_operator;
```

### Upgrading an Identity preview that ran V011 or V012

Pause finalization until the migrations have finished. Before upgrading a
V012 preview, check the operator history for finalizations whose receipts
have expired. If any occurred or the history is unknown, stop new writes
and let the ordinary retention jobs drain all prior abandoned registrations
and their mail before applying V013. An expired receipt leaves no reliable
signal for detecting address reuse during migration.

A pre-existing association for a legacy registration email also stops the
migration. Investigate it with the database owner before retrying. No
earlier release created these associations.

When a credential version advanced or a deletion receipt already exists, the old
address history cannot be reconstructed reliably. Even a password-only
change can advance this version. V013 records the IDs of then-incomplete
legacy attempts with an address still present. It never infers their owner
from the current address. A direct upgrade from the pre-V011 release
creates no such holds.

The Identity database owner can check the outstanding count without reading
addresses or granting the verifier access to application tables.

```sql
SELECT count(*) FROM identity_unattributed_registrations;
```

While this count is nonzero, every finalization fails with
`legacy registration retention incomplete`. Registration and ordinary
cleanup continue. The hold clears automatically as the original attempts
age out, normally 30 days after completion or the later of abandonment and
expiry. Keep the cleanup worker and outbox publisher running. Never delete
the hold rows manually. Once the count reaches zero, check for unidentified
mail as described below, then collect fresh proofs. Reconcile any earlier
preview completions separately because V013 cannot amend issued receipts.

## One request

Read the account and request UUIDs from the accepted deletion workflow.
Wait at least 24 hours after acceptance before collecting proofs, so that
outstanding access tokens and email notices have expired. Confirm the
configured lifetimes remain within this window. Media must finish input and
variant cleanup, including failed uploads. Notification must have cleared all
encrypted jobs through deletion because email jobs have no account ID.
Unidentified older Identity mail blocks completion until ordinary outbox
processing and retention finish (published events normally stay seven days).
Never remove unrelated messages to accelerate erasure.

Run the following separately in each database owner context. The service file selects
only that owner's local reader. Supply the same environment label and UUIDs
to each context. Keep the files private and transfer only successful receipts
to a new request-specific directory on the verifier.

```sh
umask 077
PGSERVICE="$OWNER_READER" "$PY" "$OPS/erasure.py" attest \
    --owner "$OWNER" --key "$PRIVATE_KEY_FILE" --environment "$ENVIRONMENT" \
    --account "$ACCOUNT" --request "$REQUEST" > "$OWNER.receipt"
```

### Independent storage reconciliation

A delayed upload can recreate an object after Media has retired a generation
and swept the database row. A successful SQL check, worker tick or deletion
marker alone cannot prove physical erasure. Send the exact `media.receipt`
to the storage owner. Keep its public key `media_storage.pub` in the
verifier's trusted directory alongside the ten database keys.

1. Stop and fence old writers, drain in-flight writes, let outstanding
   upload authorizations expire and prevent retries from restoring erased
   data. Maintain the fence through commit. If the fence breaks, invalidate
   the results and repeat the inventory.
2. After both the fence and the Media database check, the independent storage
   owner must reconcile every page of every Media bucket and replica against
   the authoritative live inventory. Include incoming files, ready variants,
   retired generations, historical and hidden object versions, delete markers
   and unfinished multipart uploads. The account-to-object mapping can already
   be gone. A prefix scan or filtering by account ID is insufficient.
   Resolve unknown objects and repeat the full scan. Never delete unrelated
   files. Failure, incomplete visibility, missing inventory tooling or any
   unresolved object leaves the request pending.
3. Feed the storage owner's authenticated scanner output directly to its
   isolated signer. The command validates and signs the scan summary offline.
   The owner operates the scanner and controls its inputs. Never accept a
   hand-written summary or a report supplied by the verifier. Use these JSON
   fields with UTC epoch seconds for all times.

| Fields | Required value |
|---|---|
| `environment`, `account`, `request` | Same environment and canonical UUIDs as the deletion request |
| `media_receipt_sha256` | Lowercase SHA-256 hex of the exact Media database receipt without the final newline |
| `writers_fenced_at`, `scan_started_at`, `scan_finished_at` | Integer times in order, scan beginning at or after the database check |
| `all_buckets`, `all_objects`, `all_versions`, `all_uploads` | All boolean true |
| `errors`, `orphans`, `retired_generations_present`, `account_objects`, `account_versions`, `unresolved_uploads` | All integer zero |

```sh
umask 077
"$PY" "$OPS/erasure.py" attest-storage --environment "$ENVIRONMENT" \
    --account "$ACCOUNT" --request "$REQUEST" --key "$STORAGE_PRIVATE_KEY_FILE" \
    --media-receipt media.receipt --scan "$SCANNER_OUTPUT" > media_storage.receipt
```

Transfer only the successful signed `media_storage.receipt` into the verifier's
evidence directory. The verifier checks the report again, including its
binding to the verified Media receipt. Replacing that database receipt
requires a fresh scan.

### Verification and commit

The verifier requires exactly eleven distinct, independently signed receipts.
Each binds the owner, environment, account, request and observation time.
They expire after 15 minutes. Keep the verifier trust store separate from
incoming files. The first call runs the transaction and rolls it back.
Use the second only for the approved irreversible operation.

```sh
export PGSERVICE="$IDENTITY_OPERATOR"
"$PY" "$OPS/erasure.py" finalize --environment "$ENVIRONMENT" --account "$ACCOUNT" \
    --request "$REQUEST" --trust "$TRUST" --evidence "$EVIDENCE"
"$PY" "$OPS/erasure.py" finalize --environment "$ENVIRONMENT" --account "$ACCOUNT" \
    --request "$REQUEST" --trust "$TRUST" --evidence "$EVIDENCE" --apply
```

Treat a dropped connection at commit as ambiguous. Have the Identity database
owner inspect the receipt by request ID before retrying. Repeated application
cannot affect a new account. Dispose of proofs after reconciliation. Log
only aggregate outcomes. Rotate affected signing keys after restores or key
compromise, revalidate tombstones against the active primaries, and collect
fresh proofs before resuming. Keep deletion evidence through backup recovery
and replay it before reopening service. Completion covers active product
stores. Backups and broker ciphertext expire under separate retention rules.
Already delivered email cannot be recalled.

## Local verification

With PostgreSQL server tools on PATH, run
`"$PY" "$OPS/test_erasure.py" -v`. The test creates a fresh local cluster on
a temporary Unix socket with TCP disabled. It applies the service migrations,
exercises the role boundaries and checks both refusal and successful cleanup.
