"""Disposable PostgreSQL integration test. Ignores all ambient libpq settings."""
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import time
import unittest
from uuid import uuid4

from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey

import erasure


class ErasureTest(unittest.TestCase):
    def setUp(self):
        self.env = {k: v for k, v in os.environ.items() if not k.startswith("PG")}
        directory = tempfile.TemporaryDirectory(dir="/tmp", prefix="erasure-")
        self.addCleanup(directory.cleanup)
        self.tmp = Path(directory.name)
        self.env.update(HOME=str(self.tmp), PGHOST=str(self.tmp), PGUSER="test_owner",
                        PGSERVICEFILE=str(self.tmp / "services"))
        self.account, self.request = uuid4(), uuid4()
        self.evidence = self.tmp / "proofs"
        self.trust = self.tmp / "keys"
        self.evidence.mkdir()
        self.trust.mkdir()
        data = str(self.tmp / "cluster")
        self.run_pg("initdb", "-D", data, "-U", "test_owner", "-A", "trust", "--no-sync",
                    "--encoding=UTF8", "--locale=C")
        self.run_pg("pg_ctl", "-D", data, "-l", str(self.tmp / "postgres.log"), "-o",
                    f"-F -h '' -k {self.tmp}", "-w", "start")
        self.addCleanup(self.run_pg, "pg_ctl", "-D", data, "-m", "immediate", "-w", "stop")
        self.sql("postgres", """
            CREATE ROLE identity_app LOGIN;
            CREATE ROLE identity_migrator LOGIN;
            CREATE ROLE identity_erasure_operator LOGIN;
            CREATE ROLE recipe_app;
            CREATE ROLE recipe_provisioner;
            CREATE ROLE recipe_operator;
            CREATE DATABASE identity OWNER identity_migrator;
        """)
        self.migrate("identity", "identity_migrator")
        self.sql("identity", """
            GRANT CONNECT ON DATABASE identity TO identity_erasure_operator;
            GRANT USAGE ON SCHEMA public TO identity_erasure_operator;
            GRANT EXECUTE ON FUNCTION finalize_identity_erasure(uuid, uuid, text[], bigint, bigint)
                TO identity_erasure_operator;
        """, "identity_migrator")
        services = "[identity]\ndbname=identity\nuser=identity_erasure_operator\n"
        for owner in erasure.ROOTS:
            self.sql("postgres", f'CREATE DATABASE "{owner}"; CREATE ROLE {owner}_erasure_reader LOGIN;')
            self.migrate(owner, "test_owner")
            self.sql(owner, erasure.owner_sql(owner))
            services += f"[{owner}]\ndbname={owner}\nuser={owner}_erasure_reader\n"
        for owner in erasure.ROOTS.keys() | {"media_storage"}:
            key = Ed25519PrivateKey.generate()
            private = self.tmp / owner
            private.write_bytes(key.private_bytes_raw())
            private.chmod(0o600)
            (self.trust / f"{owner}.pub").write_bytes(key.public_key().public_bytes_raw())
        (self.tmp / "services").write_text(services)

    def test_domain_policy_is_shared_and_operator_only(self):
        script = str(Path(erasure.__file__).with_name("set-domain-policy.sh"))
        owner = dict(self.env, PGDATABASE="identity", PGUSER="identity_migrator")
        query = "SELECT russian_domains_only FROM identity_runtime_config WHERE singleton"
        self.assertEqual(self.sql("identity", query, "identity_app"), "f")
        self.run_pg("bash", script, "true", env=dict(owner, PGUSER="identity_app"), fails=True)
        self.run_pg("bash", script, "yes", env=owner, fails=True)
        self.run_pg("bash", script, "true", env=owner)
        self.assertEqual(self.sql("identity", query, "identity_app"), "t")
        self.run_pg("bash", script, "false", env=owner)
        self.assertEqual(self.sql("identity", query, "identity_app"), "f")

    def run_pg(self, *args, sql=None, fails=False, env=None):
        result = subprocess.run(args, input=sql, text=True, capture_output=True, env=env or self.env, timeout=30)
        self.assertEqual(fails, result.returncode != 0, result.stderr)
        return result.stdout.strip()

    def sql(self, db, sql, role="test_owner", fails=False):
        return self.run_pg("psql", "-XAtqw", "-v", "ON_ERROR_STOP=1", "-U", role, "-d", db,
                           sql=sql, fails=fails)

    def migrate(self, db, role):
        path = erasure.ROOT / f"backend/services/{db}/src/main/resources/db/migration"
        migrations = sorted(path.glob("V*.sql"))
        self.assertTrue(migrations)
        for migration in migrations:
            self.sql(db, "BEGIN;\n" + migration.read_text().replace("${flyway:defaultSchema}", "public") + "\nCOMMIT;", role)

    def cli(self, service, *args, fails=False):
        return self.run_pg(
            sys.executable, "-B", str(Path(erasure.__file__)), *args,
            "--account", str(self.account), "--request", str(self.request), "--environment", "test",
            env=dict(self.env, PGSERVICE=service), fails=fails,
        )

    def attest(self, owner, fails=False):
        return self.cli(owner, "attest", "--owner", owner, "--key", str(self.tmp / owner), fails=fails)

    def finalize(self, *extra, fails=False):
        return self.cli("identity", "finalize", "--evidence", str(self.evidence), "--trust", str(self.trust),
                        *extra, fails=fails)

    def attest_storage(self, report, signer="media_storage", fails=False):
        scan = self.tmp / "scan.json"
        scan.write_text(json.dumps(report))
        return self.cli("no_database", "attest-storage", "--key", str(self.tmp / signer),
                        "--scan", str(scan), "--media-receipt", str(self.evidence / "media.receipt"), fails=fails)

    def test_erasure(self):
        for owner in erasure.ROOTS:
            self.attest(owner, fails=True)
            self.sql(owner, f"""INSERT INTO account_tombstones
                VALUES ('{self.account}', '{self.request}', now() - interval '2 days')""")
            if owner == "media":
                self.sql(owner, f"""
                    INSERT INTO media_objects(id,owner_id,request_key,purpose,input_type,input_size,
                                              put_until,status,output_reservation)
                    VALUES (gen_random_uuid(),'{self.account}',gen_random_uuid(),'DISH_PHOTO','image/jpeg',
                            128,now(),'DELETED',0);
                """)
                self.attest(owner, fails=True)
                self.sql(owner, "DELETE FROM media_objects")
            if owner == "notification":
                self.sql(owner, """
                    INSERT INTO delivery_jobs(id,dedup_key,channel,registration_attempt_id,kind,
                                              encrypted_payload,expires_at,created_at)
                    VALUES(gen_random_uuid(),'test','EMAIL',gen_random_uuid(),'EMAIL_VERIFICATION',
                           'encrypted',now()-interval '2 days',now()-interval '3 days');
                """)
                self.attest(owner, fails=True)
                self.sql(owner, "UPDATE delivery_jobs SET encrypted_payload = NULL")
            (self.evidence / f"{owner}.receipt").write_text(self.attest(owner))

        proof = self.evidence / "media.receipt"
        original = proof.read_text()
        now = int(time.time())
        report = {
            "environment": "test", "account": str(self.account), "request": str(self.request),
            "media_receipt_sha256": hashlib.sha256(original.encode()).hexdigest(),
            "writers_fenced_at": now, "scan_started_at": now, "scan_finished_at": now,
            "all_buckets": True, "all_objects": True, "all_versions": True, "all_uploads": True,
            "errors": 0, "orphans": 0, "retired_generations_present": 0,
            "account_objects": 0, "account_versions": 0, "unresolved_uploads": 0,
        }
        storage = self.evidence / "media_storage.receipt"
        clean = self.attest_storage(report)
        storage.write_text(clean)

        # Representative current and legacy data, plus a different account.
        other, legacy, signup, notice, family = (uuid4() for _ in range(5))
        self.sql("identity", f"""
            BEGIN;
            INSERT INTO accounts VALUES ('{self.account}', now(), 'DELETION_PENDING'), ('{other}', now(), 'ACTIVE');
            INSERT INTO email_credentials(account_id,email,password_hash,created_at,updated_at) VALUES
                ('{self.account}', 'old@example.org', 'credential', now(),now()),
                ('{other}', 'other@example.org', 'credential', now(),now());
            INSERT INTO account_deletion_requests(id,account_id,idempotency_key,status,requested_at,status_secret_hash)
                VALUES ('{self.request}', '{self.account}', gen_random_uuid(), 'DELETION_PENDING', now(), repeat('a',64));
            INSERT INTO registration_attempts(id,email,registration_proof_hash,request_fingerprint,
                pending_password_hash,created_at,expires_at,activated_account_id,completed_at) VALUES
                ('{legacy}','old@example.org',repeat('1',64),repeat('1',64),'prior',
                  now(),now()+interval '1 hour',NULL,NULL),
                (gen_random_uuid(),'formerly@example.org',repeat('2',64),repeat('2',64),NULL,
                  now(),now()+interval '1 hour','{self.account}',now());
            INSERT INTO identity_email_challenges(id,purpose,email,account_id,credential_version,code_verifier,
                                                   issued_at,expires_at) VALUES
                ('{signup}','SIGNUP','old@example.org',NULL,NULL,repeat('a',32),now(),now()+interval '15 minutes'),
                (gen_random_uuid(),'CHANGE','next@example.org','{self.account}',1,
                 repeat('b',32),now(),now()+interval '15 minutes');
            INSERT INTO outbox_events(event_id,event_type,event_version,aggregate_type,aggregate_id,
                                      payload,occurred_at,available_at) VALUES
                ('{notice}','notification.email.requested',1,'email_action','{notice}','{{}}',now(),now()),
                ('{signup}','notification.email.requested',1,'email_action','{signup}','{{}}',now(),now()),
                (gen_random_uuid(),'notification.email.requested',1,'registration_attempt','{legacy}','{{}}',now(),now()),
                (gen_random_uuid(),'account.deletion.requested',1,'account','{self.account}','{{}}',now(),now()),
                (gen_random_uuid(),'account.activated',1,'account','{other}','{{}}',now(),now());
            INSERT INTO identity_email_dispatches VALUES ('{notice}','{self.account}');
            INSERT INTO refresh_families(id,account_id,status,expires_at,created_at,last_activity_at)
                VALUES ('{family}','{self.account}','ACTIVE',now()+interval '1 day',now(),now());
            INSERT INTO refresh_credentials(id,family_id,verifier_hash,created_at)
                VALUES (gen_random_uuid(),'{family}',repeat('3',64),now());
            INSERT INTO account_second_factors(account_id,encrypted_seed,last_accepted_step)
                VALUES ('{self.account}',decode(repeat('00',48),'hex'),1);
            INSERT INTO account_recovery_codes VALUES ('{self.account}',decode(repeat('00',32),'hex'));
            COMMIT;
        """)
        self.finalize("--apply", fails=True)  # too recent
        self.sql("identity", "UPDATE account_deletion_requests SET requested_at = now() - interval '2 days'")
        self.finalize("--apply", fails=True)  # live family
        self.sql("identity", f"""
            UPDATE refresh_families SET status='REVOKED', revoked_at=now(), revoke_reason='LOGOUT';
            UPDATE outbox_events SET claim_id=gen_random_uuid(), claimed_until=now()+interval '1 hour'
                WHERE event_id='{notice}';
        """)
        self.finalize("--apply", fails=True)  # active publication
        self.assertEqual(self.sql("identity", "SELECT count(*) FROM outbox_events"), "5")
        self.sql("identity", "UPDATE outbox_events SET claim_id=NULL, claimed_until=NULL")
        self.sql("identity", """INSERT INTO outbox_events(event_id,event_type,event_version,aggregate_type,
            aggregate_id,payload,occurred_at,available_at)
            VALUES(gen_random_uuid(),'notification.email.requested',1,'email_action','orphan','{}',
                   now()-interval '3 days',now())""")
        self.finalize("--apply", fails=True)  # unidentified old ciphertext
        self.sql("identity", "DELETE FROM outbox_events WHERE aggregate_id='orphan'")

        # sweep() already dropped the SQL row. A late object write can still
        # exist, so a separate successful storage reconciliation is mandatory.
        storage.unlink()
        self.finalize(fails=True)
        self.finalize("--apply", fails=True)
        storage.write_text(original)
        self.finalize("--apply", fails=True)
        storage.write_text('{"orphans":1,' + clean[1:])
        self.finalize("--apply", fails=True)
        storage.write_text(self.attest_storage(report, signer="media"))
        self.finalize("--apply", fails=True)
        storage_key = self.trust / "media_storage.pub"
        independent = storage_key.read_bytes()
        storage_key.write_bytes((self.trust / "media.pub").read_bytes())
        self.finalize("--apply", fails=True)
        storage_key.write_bytes(independent)
        for change in ({"orphans": 1}, {"retired_generations_present": 1}, {"account_versions": 1},
                       {"all_versions": False}, {"all_buckets": False}, {"errors": 1}, {"unresolved_uploads": 1},
                       {"writers_fenced_at": now + 1}, {"scan_started_at": int(original.split(":")[0]) - 1},
                       {"media_receipt_sha256": "0" * 64}, {"environment": "different"}):
            bad = report | change
            self.attest_storage(bad, fails=True)
            # Even a storage owner with an old or broken signer cannot attest
            # to partial reconciliation or a different Media snapshot.
            raw = json.dumps(bad, sort_keys=True, separators=(",", ":")).encode()
            key = Ed25519PrivateKey.from_private_bytes((self.tmp / "media_storage").read_bytes())
            signature = key.sign(b"cookie.erasure.media-storage.v1|" + raw)
            storage.write_text(json.dumps(bad | {"signature": signature.hex()}))
            self.finalize("--apply", fails=True)
        self.assertEqual(self.sql("identity", "SELECT count(*) FROM account_deletion_requests"), "1")
        self.assertEqual(self.sql("identity", "SELECT count(*) FROM account_deletion_receipts"), "0")
        storage.write_text(clean)
        proof.unlink()
        self.finalize("--apply", fails=True)
        proof.write_text((self.evidence / "user.receipt").read_text())
        self.finalize("--apply", fails=True)
        key = Ed25519PrivateKey.from_private_bytes((self.tmp / "media").read_bytes())
        payload = f"cookie.erasure.v1|test|media|{self.account}|{self.request}|1000000000"
        proof.write_text("1000000000:" + key.sign(payload.encode()).hex())
        self.finalize("--apply", fails=True)
        proof.write_text(original)
        self.request, real_request = uuid4(), self.request
        self.finalize("--apply", fails=True)
        self.request = real_request
        self.account, real_account = other, self.account
        self.finalize("--apply", fails=True)
        self.account = real_account
        public = self.trust / "media.pub"
        original_key = public.read_bytes()
        public.write_bytes((self.trust / "health.pub").read_bytes())
        self.finalize("--apply", fails=True)
        public.write_bytes(original_key)
        self.sql("identity", "SELECT * FROM accounts", "identity_erasure_operator", fails=True)
        self.sql("identity", "SELECT finalize_identity_erasure(NULL,NULL,NULL,NULL,NULL)", "identity_app", fails=True)
        self.sql("identity", "DELETE FROM account_deletion_receipts", "identity_app", fails=True)
        self.sql("identity", f"""INSERT INTO account_deletion_receipts VALUES
            (gen_random_uuid(),repeat('a',64),now(),now())""", fails=True)
        self.assertIn("rolled back", self.finalize())
        self.assertEqual(self.sql("identity", "SELECT count(*) FROM account_deletion_requests"), "1")
        self.assertEqual(self.sql("identity", "SELECT count(*) FROM account_deletion_receipts"), "0")
        self.assertIn("committed", self.finalize("--apply"))
        self.finalize("--apply", fails=True)
        self.assertEqual(self.sql("identity", "SELECT id FROM account_deletion_receipts WHERE "
                                  "status_secret_hash = repeat('a',64)", "identity_app"), str(self.request))
        self.assertEqual(self.sql("identity", "SELECT id FROM accounts"), str(other))
        self.assertEqual(self.sql("identity", "SELECT email FROM email_credentials"), "other@example.org")
        self.assertEqual(self.sql("identity", "SELECT aggregate_id FROM outbox_events"), str(other))
        for table in ("account_deletion_requests", "identity_email_dispatches", "identity_email_challenges",
                      "refresh_families", "refresh_credentials", "account_second_factors", "account_recovery_codes"):
            self.assertEqual(self.sql("identity", f"SELECT count(*) FROM {table}"), "0", table)
        self.assertEqual(self.sql("identity", """SELECT count(*) FROM registration_attempts
            WHERE pending_password_hash IS NULL AND (abandoned_at IS NOT NULL OR completed_at IS NOT NULL)
            AND email LIKE '%@deleted.invalid'"""), "2")
        self.sql("identity", f"""INSERT INTO account_deletion_requests
            (id,account_id,idempotency_key,status,requested_at,status_secret_hash)
            VALUES (gen_random_uuid(),'{other}',gen_random_uuid(),'DELETION_PENDING',now(),repeat('a',64))""",
            "identity_app", fails=True)
        new_owner = uuid4()
        self.sql("identity", f"""
            INSERT INTO accounts(id,created_at) VALUES ('{new_owner}',now());
            INSERT INTO email_credentials(account_id,email,password_hash,created_at,updated_at)
                VALUES ('{new_owner}','old@example.org','new',now(),now());
        """, "identity_app")
        self.sql("identity", """INSERT INTO account_deletion_receipts
            SELECT gen_random_uuid(),NULL,now()-interval '32 days',now()-interval '31 days'
            FROM generate_series(1,501)""")
        for expected in ("500", "1", "0"):
            self.assertEqual(self.sql("identity", "SELECT prune_identity_deletion_receipts()", "identity_app"), expected)


if __name__ == "__main__":
    unittest.main()
