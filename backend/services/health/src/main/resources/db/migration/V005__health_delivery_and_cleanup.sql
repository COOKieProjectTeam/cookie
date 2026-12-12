-- Historical events predate request correlation. Their original identities and payloads stay intact.
ALTER TABLE outbox_events ADD COLUMN correlation_id uuid, ADD COLUMN causation_id uuid;

CREATE INDEX health_outbox_by_source ON outbox_events (user_id, connection_id);
CREATE INDEX health_outbox_retention ON outbox_events (published_at) WHERE published_at IS NOT NULL;
CREATE INDEX health_batch_retention ON import_batches (created_at) WHERE response IS NOT NULL;
CREATE INDEX health_pending_purges ON purge_jobs (retry_at, id) WHERE NOT completed;
CREATE INDEX health_source_weights ON weight_measurements (user_id, connection_id, id)
    WHERE NOT deleted AND connection_id IS NOT NULL;
