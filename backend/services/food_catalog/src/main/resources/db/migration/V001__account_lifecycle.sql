CREATE TABLE inbox_events (
    consumer_name text NOT NULL,
    event_id uuid NOT NULL,
    event_type text NOT NULL,
    processed_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (consumer_name,event_id)
);
CREATE TABLE account_tombstones (
    user_id uuid PRIMARY KEY,
    deletion_request_id uuid NOT NULL,
    deleted_at timestamptz NOT NULL
);
CREATE TABLE message_quarantine (
    message_hash varchar(64) NOT NULL,
    subject varchar(255) NOT NULL,
    stream_sequence bigint NOT NULL,
    reason text NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY(subject,stream_sequence,message_hash)
);
CREATE INDEX inbox_retention ON inbox_events(processed_at);
CREATE INDEX quarantine_retention ON message_quarantine(recorded_at);
