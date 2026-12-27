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
            CREATE ROLE meal_planner_app;
            CREATE ROLE web_bff_app;
            CREATE DATABASE identity OWNER identity_migrator;
        """)

    def setup_identity(self, before_v013=None):
        self.migrate("identity", "identity_migrator", before_v013)
        self.sql("identity", """
            GRANT CONNECT ON DATABASE identity TO identity_erasure_operator;
            GRANT USAGE ON SCHEMA public TO identity_erasure_operator;
            GRANT EXECUTE ON FUNCTION finalize_identity_erasure(uuid, uuid, text[], bigint, bigint)
                TO identity_erasure_operator;
        """, "identity_migrator")

    def setup_attestations(self):
        services = "[identity]\ndbname=identity\nuser=identity_erasure_operator\n"
        for owner in erasure.ROOTS:
            database = erasure.owner_database(owner)
            self.sql("postgres", f'CREATE DATABASE "{database}"; CREATE ROLE {owner}_erasure_reader LOGIN;')
            migrator = table_owner = "test_owner"
            if owner == "meal_planner":
                table_owner, migrator = "meal_planner_owner", "meal_planner_migrator"
                self.sql(owner, """
                    CREATE ROLE meal_planner_owner NOLOGIN;
                    CREATE ROLE meal_planner_migrator LOGIN IN ROLE meal_planner_owner;
                    ALTER SCHEMA public OWNER TO meal_planner_owner;
                    ALTER ROLE meal_planner_migrator IN DATABASE meal_planner SET role = 'meal_planner_owner';
                """)
                self.assertEqual(self.sql(owner, """
                    SELECT has_database_privilege(current_database(), 'CREATE')
                """, migrator), "f")
            self.migrate(owner, migrator)
            self.sql(database, f"CREATE SCHEMA erasure_evidence_v2 AUTHORIZATION {table_owner}")
            self.sql(database, erasure.owner_sql(owner), migrator)
            services += f"[{owner}]\ndbname={database}\nuser={owner}_erasure_reader\n"
        for owner in erasure.ROOTS.keys() | {"media_storage"}:
            key = Ed25519PrivateKey.generate()
            private = self.tmp / owner
            private.write_bytes(key.private_bytes_raw())
            private.chmod(0o600)
            (self.trust / f"{owner}.pub").write_bytes(key.public_key().public_bytes_raw())
        (self.tmp / "services").write_text(services)

    def test_owner_provisioning_runs_only_as_operator_and_rotates_the_secret(self):
        self.setup_identity()
        script = str(Path(erasure.__file__).with_name("owners.py"))
        (self.tmp / "services").write_text(
            "[owner]\ndbname=identity\nuser=identity_migrator\n"
            "[app]\ndbname=identity\nuser=identity_app\n"
        )

        def invoke(command, service="owner", slot="1", login="first.owner", fails=False):
            return self.run_pg(sys.executable, "-B", script, command, slot, login,
                               env=dict(self.env, PGSERVICE=service), fails=fails)

        self.assertFalse(invoke("create", service="app", fails=True))
        self.assertFalse(invoke("create", slot="3", fails=True))
        first = invoke("create")
        self.assertRegex(first, r"^[A-Za-z0-9_-]{43}$")
        self.assertFalse(invoke("create", fails=True))
        self.assertFalse(invoke("recover", login="other.owner", fails=True))
        second = invoke("recover")
        self.assertNotEqual(first, second)
        digest = self.sql("identity", "SELECT encode(invitation_hash, 'hex') FROM admin_owners")
        self.assertEqual(digest, hashlib.sha256(second.encode("ascii")).hexdigest())
        self.assertFalse(invoke("disable"))
        self.assertEqual(self.sql("identity", "SELECT enabled OR invitation_hash IS NOT NULL FROM admin_owners"), "f")

    def test_domain_policy_is_shared_and_operator_only(self):
        self.setup_identity()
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

    def migrate(self, db, role, before_v013=None):
        path = erasure.ROOT / f"backend/services/{db}/src/main/resources/db/migration"
        migrations = sorted(path.glob("V*.sql"))
        self.assertTrue(migrations)
        for migration in migrations:
            if before_v013 and migration.name.startswith("V013__"):
                before_v013()
            sql = migration.read_text().replace("${flyway:defaultSchema}", "public")
            if db == "web_bff":
                sql = sql.replace("${storeRealm}", "site").replace("${storeVerifier}", "x" * 43)
            self.sql(erasure.owner_database(db), "BEGIN;\n" + sql + "\nCOMMIT;", role)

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

    def claim_with_legacy_attempt(self, account, address, legacy=None):
        # A legacy registration (including a resend) loses to email/signup.
        legacy, signup = legacy or uuid4(), uuid4()
        self.sql("identity", f"""
            BEGIN;
            INSERT INTO registration_attempts(id,email,registration_proof_hash,request_fingerprint,
                pending_password_hash,created_at,expires_at) VALUES
                ('{legacy}','{address}',repeat(md5('{legacy}'),2),repeat(md5('{signup}'),2),
                 'prior',now(),now()+interval '1 hour');
            INSERT INTO identity_email_challenges(id,purpose,email,code_verifier,issued_at,expires_at)
                VALUES ('{signup}','SIGNUP','{address}',repeat('a',32),now(),now()+interval '15 minutes');
            INSERT INTO outbox_events(event_id,event_type,event_version,aggregate_type,aggregate_id,
                                      payload,occurred_at,available_at) VALUES
                ('{signup}','notification.email.requested',1,'email_action','{signup}','{{}}',now(),now()),
                (gen_random_uuid(),'notification.email.requested',1,'registration_attempt','{legacy}','{{}}',now(),now()),
                (gen_random_uuid(),'notification.email.requested',1,'registration_attempt','{legacy}','{{}}',now(),now());
            INSERT INTO accounts VALUES ('{account}',now(),'ACTIVE');
            INSERT INTO email_credentials(account_id,email,password_hash,created_at,updated_at)
                VALUES ('{account}','{address}','credential',now(),now());
            UPDATE registration_attempts SET abandoned_at=now(),pending_password_hash=NULL WHERE id='{legacy}';
            COMMIT;
        """, "identity_app")
        return legacy, signup

    def request_deletion(self, account):
        request = uuid4()
        self.sql("identity", f"""
            UPDATE accounts SET status='DELETION_PENDING' WHERE id='{account}';
            INSERT INTO account_deletion_requests(id,account_id,idempotency_key,status,requested_at)
                VALUES ('{request}','{account}',gen_random_uuid(),'DELETION_PENDING',now()-interval '2 days');
        """, "identity_app")
        return request

    def erase(self, account, request=None, fails=False):
        request = request or self.request_deletion(account)
        now = int(time.time())
        self.assertEqual(self.sql("identity", f"""
            SELECT finalize_identity_erasure('{account}','{request}',ARRAY['food_catalog','health','meal_planner',
                'media','notification','nutrition','progress','recipe','user','web_bff'],{now},{now});
        """, "identity_erasure_operator", fails=fails), "" if fails else "t")

    def test_erasure_after_address_reuse(self):
        self.setup_identity()

        def bound_mail(account, address, purpose, version):
            event = uuid4()
            self.sql("identity", f"""
                BEGIN;
                INSERT INTO identity_email_challenges(id,purpose,email,account_id,credential_version,code_verifier,
                                                      issued_at,expires_at)
                    VALUES ('{event}','{purpose}','{address}','{account}',{version},repeat('c',32),
                            now()-interval '3 days',now()-interval '3 days'+interval '15 minutes');
                INSERT INTO outbox_events(event_id,event_type,event_version,aggregate_type,aggregate_id,
                                          payload,occurred_at,available_at)
                    VALUES ('{event}','notification.email.requested',1,'email_action','{event}',
                            '{{}}',now()-interval '3 days',now());
                INSERT INTO identity_email_dispatches VALUES ('{event}','{account}');
                COMMIT;
            """, "identity_app")
            return event

        def check(attempt, address, erased):
            legacy, signup = attempt
            self.assertEqual(self.sql("identity", f"""
                SELECT email FROM registration_attempts WHERE id='{legacy}' AND abandoned_at IS NOT NULL
                    AND registration_proof_hash=repeat(md5('{legacy}'),2) AND request_fingerprint=repeat(md5('{signup}'),2)
            """), f"{legacy}@deleted.invalid" if erased else address)
            self.assertEqual(self.sql("identity", f"""
                SELECT count(*) FROM outbox_events WHERE aggregate_id IN ('{legacy}','{signup}')
            """), "0" if erased else "3")

        for scenario in ("reuse-after", "reuse-before", "erase-successor-first"):
            with self.subTest(scenario=scenario):
                first, second = uuid4(), uuid4()
                address = f"{scenario}@example.org"
                original = self.claim_with_legacy_attempt(first, address)
                reset = bound_mail(first, address, "RESET", 1)
                self.assertEqual(self.sql("identity", f"""
                    SELECT identity_replace_credential('{first}',1,NULL,'{first}@example.org')
                """, "identity_app"), "t")
                change = bound_mail(first, address, "CHANGE", 2)
                if scenario == "reuse-after":
                    self.erase(first)
                    check(original, address, True)
                successor = self.claim_with_legacy_attempt(second, address)
                if scenario == "erase-successor-first":
                    self.erase(second)
                    check(successor, address, True)
                    check(original, address, False)
                    # The prior RESET remains linked to its owner. Claiming
                    # the address invalidates CHANGE but does not transfer mail.
                    self.assertEqual(self.sql("identity", f"""
                        SELECT id FROM identity_email_challenges WHERE id IN ('{reset}','{change}')
                    """), str(reset))
                    self.assertEqual(self.sql("identity", f"""
                        SELECT count(*) FROM identity_email_dispatches WHERE event_id IN ('{reset}','{change}')
                            AND account_id='{first}'
                    """), "2")
                if scenario != "reuse-after":
                    self.erase(first)
                    check(original, address, True)
                self.assertEqual(self.sql("identity", f"""
                    SELECT count(*) FROM outbox_events WHERE event_id IN ('{reset}','{change}')
                """), "0")
                if scenario != "erase-successor-first":
                    check(successor, address, False)
                    self.erase(second)
                    check(successor, address, True)

    def test_v012_upgrade_waits_for_unattributed_legacy_data(self):
        def seed_preview():
            legacy, _ = self.claim_with_legacy_attempt(self.account, "former@example.org")
            self.assertEqual(self.sql("identity", f"""
                SELECT identity_replace_credential('{self.account}',1,NULL,'new@example.org');
            """, "identity_app"), "t")
            self.legacy = legacy

        self.setup_identity(before_v013=seed_preview)
        query = "SELECT attempt_id FROM identity_unattributed_registrations"
        self.assertEqual(self.sql("identity", query), str(self.legacy))
        self.sql("identity", query, "identity_app", fails=True)
        discard = f"DELETE FROM registration_attempts WHERE id='{self.legacy}'"
        self.sql("identity", discard, "identity_app", fails=True)
        self.assertEqual(self.sql("identity", query), str(self.legacy))
        request = self.request_deletion(self.account)
        self.erase(self.account, request, fails=True)
        self.assertEqual(self.sql("identity", "SELECT count(*) FROM account_deletion_receipts"), "0")
        # Ordinary retention removes the root. Unattributed earlier ciphertext
        # must independently leave the outbox before the request can complete.
        self.sql("identity", f"""
            UPDATE outbox_events SET occurred_at=now()-interval '32 days' WHERE aggregate_id='{self.legacy}';
            UPDATE registration_attempts SET created_at=now()-interval '33 days', expires_at=now()-interval '32 days',
                abandoned_at=now()-interval '31 days' WHERE id='{self.legacy}';
        """)
        self.sql("identity", discard, "identity_app")
        self.assertEqual(self.sql("identity", query), "")
        self.erase(self.account, request, fails=True)
        self.sql("identity", f"DELETE FROM outbox_events WHERE aggregate_id='{self.legacy}'")
        self.erase(self.account, request)

    def test_dispatch_links_cannot_delete_unrelated_events(self):
        old, new = uuid4(), uuid4()

        def seed_preview():
            self.claim_with_legacy_attempt(self.account, "bound@example.org")
            self.sql("identity", f"""
                INSERT INTO outbox_events(event_id,event_type,event_version,aggregate_type,aggregate_id,
                                          payload,occurred_at,available_at)
                    SELECT id,'account.activated',1,'account',gen_random_uuid()::text,'{{}}',now(),now()
                    FROM unnest(ARRAY['{old}'::uuid,'{new}'::uuid]) AS events(id);
                INSERT INTO identity_email_dispatches VALUES ('{old}','{self.account}');
            """, "identity_app")

        self.setup_identity(before_v013=seed_preview)
        with self.subTest("new association"):
            self.sql("identity", f"INSERT INTO identity_email_dispatches VALUES ('{new}','{self.account}')",
                     "identity_app", fails=True)
        with self.subTest("existing association"):
            self.erase(self.account)
            self.assertEqual(self.sql("identity", "SELECT count(*) FROM outbox_events"), "2")

    def test_release_survives_attempt_retention_and_active_publication(self):
        self.setup_identity()
        legacy, _ = self.claim_with_legacy_attempt(self.account, "prior@example.org")
        self.sql("identity", f"""
            INSERT INTO identity_email_dispatches(event_id, account_id)
            SELECT event_id, '{self.account}' FROM outbox_events WHERE aggregate_id='{legacy}';
        """, "identity_app", fails=True)
        self.sql("identity", f"""
            UPDATE registration_attempts SET erasure_account_id='{self.account}' WHERE id='{legacy}';
        """, "identity_app", fails=True)
        self.assertEqual(self.sql("identity", """
            SELECT has_column_privilege('registration_attempts','erasure_account_id','INSERT')
        """, "identity_app"), "f")
        self.assertEqual(self.sql("identity", f"""
            SELECT identity_replace_credential('{self.account}',1,NULL,'next@example.org')
        """, "identity_app"), "t")
        # A successor may reuse the address and the client-supplied attempt
        # UUID after retention. It cannot inherit earlier encrypted resends.
        self.sql("identity", f"""
            DELETE FROM registration_attempts WHERE id='{legacy}';
            UPDATE outbox_events SET claim_id=gen_random_uuid(), claimed_until=now()+interval '1 hour'
                WHERE aggregate_id='{legacy}';
        """)
        successor = uuid4()
        self.claim_with_legacy_attempt(successor, "prior@example.org", legacy)
        self.erase(successor)
        request = self.request_deletion(self.account)
        self.erase(self.account, request, fails=True)
        self.assertEqual(self.sql("identity", "SELECT count(*) FROM outbox_events"), "3")
        self.sql("identity", "UPDATE outbox_events SET claim_id=NULL, claimed_until=NULL")
        self.erase(self.account, request)
        self.assertEqual(self.sql("identity", "SELECT count(*) FROM outbox_events"), "0")

    def test_previous_owner_set_cannot_finalize(self):
        self.setup_identity()
        self.claim_with_legacy_attempt(self.account, "pending@example.org")
        request = self.request_deletion(self.account)
        now = int(time.time())
        self.sql("identity", f"""
            SELECT finalize_identity_erasure('{self.account}','{request}',ARRAY['food_catalog','health','meal_planner','media',
                'notification','nutrition','progress','recipe','user'],{now},{now});
        """, "identity_erasure_operator", fails=True)
        self.assertEqual(self.sql("identity", "SELECT id FROM account_deletion_requests"), str(request))
        self.assertEqual(self.sql("identity", "SELECT count(*) FROM account_deletion_receipts"), "0")

    def check_site_evidence(self):
        # A committed marker alone is never sufficient. Check session and
        # capability roots independently, even when the consumer is delayed.
        site = "web_bff_site"
        self.sql(site, f"""
            SET ROLE web_bff_app;
            INSERT INTO web_bff.sessions(session_hash, account_id, sid, access_cipher,
                      refresh_cipher, access_until, expires_at)
                VALUES (repeat('s',43),'{self.account}',gen_random_uuid(),'a','r',now(),now());
            INSERT INTO web_bff.login_intents(nonce_hash, expires_at, claimed_at, session_hash)
                VALUES (repeat('n',43),now(),now(),repeat('s',43));
            INSERT INTO web_bff.email_changes VALUES (repeat('s',43),gen_random_uuid(),now());
            INSERT INTO web_bff.deletion_receipts(receipt_id,account_id,browser_hash,secret_cipher,retry_key_cipher)
                VALUES (gen_random_uuid(),'{self.account}',repeat('b',43),'status','retry');
            INSERT INTO web_bff.account_tombstones VALUES ('{self.account}','{self.request}',now());
        """)
        self.attest("web_bff", fails=True)
        self.sql(site, f"SET ROLE web_bff_app; DELETE FROM web_bff.sessions WHERE account_id='{self.account}'")
        for table in ("email_changes", "login_intents"):
            self.assertEqual(self.sql(site, f"SELECT count(*) FROM web_bff.{table}"), "0")
        self.attest("web_bff", fails=True)
        self.sql(site, """SET ROLE web_bff_app;
            UPDATE web_bff.deletion_receipts SET account_id=NULL, retry_key_cipher=NULL""")
        self.sql(site, "UPDATE web_bff.store_binding SET realm='admin'")
        self.attest("web_bff", fails=True)
        self.sql(site, "UPDATE web_bff.store_binding SET realm='site'")
        self.sql(site, "SELECT * FROM web_bff.sessions", "web_bff_erasure_reader", fails=True)
        # Even a complete clone with the same binding and role cannot stand
        # in for the site primary if its database name is wrong.
        self.sql("postgres", "CREATE DATABASE web_bff_admin TEMPLATE web_bff_site")
        with (self.tmp / "services").open("a") as service:
            service.write("[admin]\ndbname=web_bff_admin\nuser=web_bff_erasure_reader\n")
        self.cli("admin", "attest", "--owner", "web_bff", "--key", str(self.tmp / "web_bff"), fails=True)

    def test_erasure(self):
        self.setup_identity()
        self.setup_attestations()
        # Every account-bearing planner table except the root and permanent
        # tombstone must disappear with the root, including the outbox.
        self.assertEqual(self.sql("meal_planner", """
            SELECT c.relname FROM pg_class c JOIN pg_attribute a ON a.attrelid=c.oid
            WHERE c.relnamespace='public'::regnamespace AND c.relkind IN ('r','p')
              AND c.relname NOT IN ('planner_accounts','account_tombstones')
              AND a.attname='account_id' AND NOT EXISTS (
                  SELECT FROM pg_constraint k WHERE k.conrelid=c.oid AND k.contype='f'
                    AND k.confrelid='planner_accounts'::regclass AND k.conkey=ARRAY[a.attnum]
                    AND k.confdeltype='c' AND k.convalidated)
        """), "")
        self.sql("meal_planner", f"""
            SET ROLE meal_planner_app;
            INSERT INTO planner_accounts(account_id) VALUES ('{self.account}');
            INSERT INTO planner_preferences(account_id,revision,meal_template,avoided_ingredients,batch_cooking_preference)
                VALUES ('{self.account}',2,ARRAY['BREAKFAST','DINNER'],ARRAY[gen_random_uuid()],'FRESH');
        """)
        for owner in erasure.ROOTS:
            self.attest(owner, fails=True)
            if owner == "web_bff":
                self.check_site_evidence()
                (self.evidence / f"{owner}.receipt").write_text(self.attest(owner))
                continue
            self.sql(owner, f"""INSERT INTO account_tombstones
                VALUES ('{self.account}', '{self.request}', now() - interval '2 days')""")
            if owner == "meal_planner":
                self.attest(owner, fails=True)
                self.sql(owner, f"SET ROLE meal_planner_app; DELETE FROM planner_accounts WHERE account_id='{self.account}'")
                self.assertEqual(self.sql(owner, "SELECT count(*) FROM planner_preferences"), "0")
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
            signature = key.sign(b"cookie.erasure.media-storage.v2|" + raw)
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
        payload = f"cookie.erasure.v2|test|media|{self.account}|{self.request}|1000000000"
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
        # A missing site or planner proof fails, as do fresh v1 signatures mixed
        # with v2 evidence, even when the signer keys are unchanged.
        for owner in ("meal_planner", "web_bff"):
            proof = self.evidence / f"{owner}.receipt"
            signed = proof.read_text()
            proof.unlink()
            self.finalize("--apply", fails=True)
            proof.write_text(signed)
        user = self.evidence / "user.receipt"
        signed = user.read_text()
        issued = signed.split(":")[0]
        key = Ed25519PrivateKey.from_private_bytes((self.tmp / "user").read_bytes())
        payload = f"cookie.erasure.v1|test|user|{self.account}|{self.request}|{issued}"
        user.write_text(issued + ":" + key.sign(payload.encode()).hex())
        self.finalize("--apply", fails=True)
        user.write_text(signed)
        key = Ed25519PrivateKey.from_private_bytes((self.tmp / "media_storage").read_bytes())
        raw = json.dumps(report, sort_keys=True, separators=(",", ":")).encode()
        signature = key.sign(b"cookie.erasure.media-storage.v1|" + raw)
        storage.write_text(json.dumps(report | {"signature": signature.hex()}))
        self.finalize("--apply", fails=True)
        storage.write_text(clean)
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
