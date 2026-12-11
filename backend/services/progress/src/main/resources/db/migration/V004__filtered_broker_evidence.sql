-- A sample records how many messages matched this durable while the interval
-- was still retained. Keep it across restarts until all receipts are present.
ALTER TABLE progress_broker_checkpoint
 ADD COLUMN verified_through bigint NOT NULL DEFAULT 0 CHECK (verified_through >= 0),
 ADD COLUMN sample_first bigint,
 ADD COLUMN sample_last bigint,
 ADD COLUMN sample_count bigint,
 ADD CHECK ((sample_first IS NULL AND sample_last IS NULL AND sample_count IS NULL) OR
            (sample_first IS NOT NULL AND sample_last IS NOT NULL AND sample_count IS NOT NULL
             AND sample_first >= 0 AND sample_last >= sample_first AND sample_count >= 0));

CREATE TABLE progress_stream_receipts (
 stream_created_at timestamptz NOT NULL,
 consumer_created_at timestamptz NOT NULL,
 stream_sequence bigint NOT NULL CHECK (stream_sequence > 0),
 PRIMARY KEY (stream_created_at, consumer_created_at, stream_sequence)
);
INSERT INTO progress_stream_receipts
 SELECT DISTINCT c.stream_created_at,c.consumer_created_at,r.stream_sequence
 FROM progress_broker_receipts r CROSS JOIN progress_broker_checkpoint c
 WHERE c.consumer_created_at IS NOT NULL;
DROP TABLE progress_broker_receipts;
ALTER TABLE progress_stream_receipts RENAME TO progress_broker_receipts;

ALTER FUNCTION progress_apply_runtime_grants() RENAME TO progress_apply_receipt_grants;
CREATE FUNCTION progress_apply_runtime_grants() RETURNS void LANGUAGE plpgsql AS $$
BEGIN
 PERFORM progress_apply_receipt_grants();
 IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname='progress_app') THEN
  GRANT UPDATE(verified_through,sample_first,sample_last,sample_count) ON progress_broker_checkpoint TO progress_app;
 END IF;
END $$;
REVOKE ALL ON FUNCTION progress_apply_runtime_grants() FROM PUBLIC;
SELECT progress_apply_runtime_grants();
