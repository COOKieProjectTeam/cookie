-- Old binaries insert just event_id. Do not invent a type for historical receipts.
ALTER TABLE inbox_events
    ADD COLUMN consumer_name text NOT NULL DEFAULT 'media-v1',
    ADD COLUMN event_type text CHECK (event_type IN ('account.deletion.requested','nutrition.media.attached'));

-- Only an opaque ListObjectsV2 continuation token. The next page is safe to repeat.
CREATE TABLE ready_scan (
    singleton boolean PRIMARY KEY CHECK (singleton),
    continuation_token text
);
INSERT INTO ready_scan(singleton) VALUES (true);

CREATE INDEX media_release_space ON media_objects (id)
    WHERE status IN ('DELETED','FAILED') AND output_reservation>0;
CREATE INDEX media_receipt_cleanup ON media_objects (created_at)
    WHERE status='DELETED' AND input_removed;

-- Reapply the same role restrictions when the role is provisioned after migration.
ALTER FUNCTION media_apply_runtime_grants() RENAME TO media_apply_base_grants;
CREATE FUNCTION media_apply_runtime_grants() RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname='media_app') THEN RETURN; END IF;
    PERFORM media_apply_base_grants();
    GRANT SELECT, UPDATE(continuation_token) ON ready_scan TO media_app;
END $$;
REVOKE ALL ON FUNCTION media_apply_runtime_grants() FROM PUBLIC;
SELECT media_apply_runtime_grants();
