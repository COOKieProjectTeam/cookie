CREATE TABLE notification_intents (
 account_id uuid NOT NULL REFERENCES planner_accounts ON DELETE CASCADE,
 intent_id uuid PRIMARY KEY, job_id uuid NOT NULL, kind text NOT NULL CHECK(kind IN
    ('FIRST_PLAN_READY','NEXT_PLAN_READY','PLAN_GENERATION_FAILED','PLAN_APPROVAL_REMINDER')),
 cycle_key text NOT NULL, revision bigint NOT NULL CHECK(revision>0), active boolean NOT NULL,
 not_before timestamptz NOT NULL, expires_at timestamptz NOT NULL CHECK(not_before<expires_at),
 UNIQUE(account_id,job_id,kind), UNIQUE(account_id,intent_id),
 FOREIGN KEY (account_id,job_id) REFERENCES generation_jobs(account_id,job_id)
);
CREATE TABLE outbox_events (
 account_id uuid NOT NULL REFERENCES planner_accounts ON DELETE CASCADE, event_id uuid PRIMARY KEY,
 intent_id uuid NOT NULL, revision bigint NOT NULL, envelope jsonb NOT NULL,
 created_at timestamptz NOT NULL DEFAULT clock_timestamp(), next_attempt_at timestamptz NOT NULL DEFAULT clock_timestamp(),
 lease_until timestamptz, lease_token uuid, published_at timestamptz, attempts integer NOT NULL DEFAULT 0,
 UNIQUE(account_id,intent_id,revision), FOREIGN KEY(account_id,intent_id) REFERENCES notification_intents(account_id,intent_id)
);
CREATE INDEX outbox_pending ON outbox_events(next_attempt_at,created_at) WHERE published_at IS NULL;
GRANT SELECT,INSERT ON notification_intents,outbox_events TO meal_planner_app;
GRANT UPDATE(revision,active,not_before,expires_at) ON notification_intents TO meal_planner_app;
GRANT UPDATE(next_attempt_at,lease_until,lease_token,published_at,attempts) ON outbox_events TO meal_planner_app;
INSERT INTO planner_privileges(relation,rights,mutable) VALUES
 ('notification_intents','si','{revision,active,not_before,expires_at}'),
 ('outbox_events','si','{next_attempt_at,lease_until,lease_token,published_at,attempts}');

ALTER TABLE planning_cycles ALTER COLUMN zone_id DROP NOT NULL;
ALTER TABLE planning_cycles ADD CHECK(status<>'ACTIVE' OR zone_id IS NOT NULL);
ALTER TABLE planner_commands ADD COLUMN account_version bigint NOT NULL DEFAULT 1;
