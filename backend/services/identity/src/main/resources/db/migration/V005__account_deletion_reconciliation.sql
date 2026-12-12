-- Pending deletion requests outlive both JetStream and published outbox history.
-- Leave the fields nullable so old writers remain compatible during an upgrade.
ALTER TABLE account_deletion_requests
    ADD COLUMN replay_event_id uuid,
    ADD COLUMN last_reconciled_at timestamptz;

CREATE INDEX idx_account_deletion_reconciliation
    ON account_deletion_requests (COALESCE(last_reconciled_at, requested_at), id)
    WHERE status = 'DELETION_PENDING';

-- A rolling upgrade can still insert a deletion event with an independent UUID.
CREATE INDEX idx_outbox_deletion_account
    ON outbox_events (aggregate_id)
    WHERE event_type = 'account.deletion.requested' AND event_version = 1;

-- A replay keeps the original event time on the wire. Its queue age and priority
-- start when it becomes eligible for re-publication.
ALTER TABLE outbox_events ADD COLUMN replay_queued_at timestamptz;

CREATE INDEX idx_outbox_pending_deletion_replay
    ON outbox_events (replay_queued_at)
    WHERE published_at IS NULL AND replay_queued_at IS NOT NULL;
