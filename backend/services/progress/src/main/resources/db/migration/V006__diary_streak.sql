-- Existing final results, including the previous day, are the immutable baseline.
ALTER TABLE calendar_days ADD COLUMN diary_boundary timestamptz, ADD COLUMN diary_pending boolean NOT NULL DEFAULT false,
    ADD CHECK (NOT diary_pending OR state = 'CLOSED');
CREATE INDEX calendar_pending ON calendar_days(user_id, local_date) WHERE diary_pending;

CREATE TABLE diary_fences (
    user_id uuid NOT NULL REFERENCES progress_accounts ON DELETE CASCADE,
    boundary timestamptz NOT NULL,
    marker_seq bigint NOT NULL CHECK (marker_seq >= 0),
    PRIMARY KEY (user_id, boundary)
);
CREATE INDEX diary_fences_latest ON diary_fences(user_id, marker_seq DESC);
ALTER TABLE day_results ADD COLUMN diary_boundary timestamptz,
    ADD FOREIGN KEY (user_id, diary_boundary) REFERENCES diary_fences ON DELETE CASCADE;

ALTER FUNCTION progress_apply_runtime_grants() RENAME TO progress_apply_calendar_grants;
CREATE FUNCTION progress_apply_runtime_grants() RETURNS void LANGUAGE plpgsql AS $$
BEGIN
 PERFORM progress_apply_calendar_grants();
 IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname='progress_app') THEN
  GRANT SELECT, INSERT ON diary_fences TO progress_app;
 END IF;
END $$;
REVOKE ALL ON FUNCTION progress_apply_runtime_grants() FROM PUBLIC;
SELECT progress_apply_runtime_grants();
