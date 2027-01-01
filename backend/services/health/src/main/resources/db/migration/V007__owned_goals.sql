-- Only Health can allocate new revisions. Legacy snapshots have no command sequence.
CREATE TABLE goal_versions (
    user_id uuid NOT NULL,
    kind text NOT NULL CHECK (kind IN ('nutrition','water')),
    revision bigint NOT NULL CHECK (revision > 0),
    command_seq bigint CHECK (command_seq > 0),
    effective_from date NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    document jsonb NOT NULL,
    assessment jsonb,
    PRIMARY KEY (user_id,kind,revision),
    UNIQUE (user_id,command_seq,kind),
    CHECK ((document->>'revision')::bigint = revision)
);
ALTER TABLE goal_versions ENABLE ROW LEVEL SECURITY;
CREATE POLICY goals_read ON goal_versions FOR SELECT USING (true);
CREATE POLICY goals_append ON goal_versions FOR INSERT WITH CHECK
 (NOT EXISTS (SELECT FROM account_tombstones t WHERE t.user_id=goal_versions.user_id));
CREATE POLICY goals_erase ON goal_versions FOR DELETE USING
 (EXISTS (SELECT FROM account_tombstones t WHERE t.user_id=goal_versions.user_id));

ALTER TABLE weight_measurements ADD COLUMN confirmed boolean NOT NULL DEFAULT false,
    ADD COLUMN unintentional_loss boolean;
CREATE TABLE goal_reviews (
    user_id uuid PRIMARY KEY,
    due_at timestamptz NOT NULL DEFAULT now(),
    measurement_version bigint NOT NULL DEFAULT 0,
    import_pending boolean NOT NULL DEFAULT false,
    imported boolean NOT NULL DEFAULT false
);
CREATE INDEX goal_review_due ON goal_reviews (due_at);
ALTER TABLE goal_reviews ENABLE ROW LEVEL SECURITY;
CREATE POLICY reviews_read ON goal_reviews FOR SELECT USING (true);
CREATE POLICY reviews_insert ON goal_reviews FOR INSERT WITH CHECK
 (NOT EXISTS (SELECT FROM account_tombstones t WHERE t.user_id=goal_reviews.user_id));
CREATE POLICY reviews_change ON goal_reviews FOR UPDATE USING (true);
CREATE POLICY reviews_erase ON goal_reviews FOR DELETE USING
 (EXISTS (SELECT FROM account_tombstones t WHERE t.user_id=goal_reviews.user_id));

-- Bootstrap known legacy owners even if their next interactive request is much later.
INSERT INTO goal_reviews(user_id,import_pending)
SELECT DISTINCT w.user_id,true FROM weight_measurements w
WHERE w.first_weight AND NOT EXISTS (SELECT FROM account_tombstones t WHERE t.user_id=w.user_id);

-- The revision also fences an ABA edit and a late import older than the current point.
CREATE FUNCTION dirty_weight_review() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO goal_reviews(user_id, measurement_version) VALUES (NEW.user_id,1)
    ON CONFLICT (user_id) DO UPDATE SET due_at=now(),
        measurement_version=goal_reviews.measurement_version+1;
    RETURN NEW;
END $$;
CREATE TRIGGER review_weight AFTER INSERT OR UPDATE ON weight_measurements
    FOR EACH ROW EXECUTE FUNCTION dirty_weight_review();
CREATE TRIGGER review_purge AFTER UPDATE OF status ON connections
    FOR EACH ROW WHEN (NEW.status='PURGING') EXECUTE FUNCTION dirty_weight_review();

ALTER FUNCTION health_apply_runtime_grants() RENAME TO health_apply_pre_goal_grants;
CREATE FUNCTION health_apply_runtime_grants() RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    PERFORM health_apply_pre_goal_grants();
    IF EXISTS (SELECT FROM pg_roles WHERE rolname='health_app') THEN
        GRANT SELECT,INSERT,DELETE ON goal_versions,goal_reviews TO health_app;
        GRANT UPDATE(due_at,measurement_version,imported) ON goal_reviews TO health_app;
        GRANT UPDATE(confirmed,unintentional_loss) ON weight_measurements TO health_app;
    END IF;
END $$;
REVOKE EXECUTE ON FUNCTION health_apply_runtime_grants() FROM PUBLIC;
SELECT health_apply_runtime_grants();
