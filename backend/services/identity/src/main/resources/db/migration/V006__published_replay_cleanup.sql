-- Replays keep their original occurred_at, even when published again today.
-- Cover the second retention predicate alongside the V003 published_at index.
CREATE INDEX idx_outbox_published_replay_cleanup
    ON outbox_events (occurred_at, event_id)
    WHERE published_at IS NOT NULL AND replay_queued_at IS NOT NULL;
