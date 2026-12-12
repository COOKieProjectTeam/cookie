-- Upload receipt and reservation have the same owner, lifetime and lock.
CREATE TABLE media_objects (
    id uuid PRIMARY KEY,
    owner_id uuid NOT NULL,
    request_key uuid NOT NULL,
    purpose text NOT NULL CHECK (purpose IN ('DISH_PHOTO','SAVED_DISH_PHOTO')),
    input_type text NOT NULL CHECK (input_type IN ('image/jpeg','image/webp','image/png')),
    input_size bigint NOT NULL CHECK (input_size BETWEEN 1 AND 10485760),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    put_until timestamptz NOT NULL,
    expire_at timestamptz,
    status text NOT NULL CHECK (status IN ('PENDING','PROCESSING','READY','FAILED','DELETED')),
    output_reservation bigint NOT NULL CHECK (output_reservation >= 0),
    input_removed boolean NOT NULL DEFAULT false,
    input_cleanup_at timestamptz,
    verification_attempts smallint NOT NULL DEFAULT 0 CHECK (verification_attempts BETWEEN 0 AND 6),
    available_at timestamptz,
    lease_id uuid,
    attempts integer NOT NULL DEFAULT 0,
    ready_id uuid,
    UNIQUE (owner_id,request_key),
    CHECK ((status = 'READY') = (ready_id IS NOT NULL)),
    CHECK ((status = 'PROCESSING') = (available_at IS NOT NULL)),
    CHECK (lease_id IS NULL OR status = 'PROCESSING')
);
CREATE INDEX media_usage ON media_objects (owner_id,created_at);
CREATE INDEX media_issues ON media_objects (created_at);
CREATE INDEX media_process ON media_objects (available_at) WHERE available_at IS NOT NULL;
CREATE INDEX media_expiry ON media_objects (expire_at) WHERE expire_at IS NOT NULL;
CREATE INDEX media_incoming ON media_objects (input_cleanup_at) WHERE input_cleanup_at IS NOT NULL;

-- Record each pair of destination keys before starting S3 I/O. A worker that loses
-- its lease can never overwrite the pair published by a subsequent attempt.
CREATE TABLE media_variants (
    media_id uuid NOT NULL REFERENCES media_objects(id),
    generation uuid NOT NULL,
    cleanup_at timestamptz,
    content_type text,
    full_size bigint,
    thumbnail_size bigint,
    PRIMARY KEY (media_id,generation),
    CHECK (cleanup_at IS NOT NULL OR
        (content_type IS NOT NULL AND full_size IS NOT NULL AND full_size > 0
            AND thumbnail_size IS NOT NULL AND thumbnail_size > 0))
);
CREATE INDEX media_gc ON media_variants (cleanup_at) WHERE cleanup_at IS NOT NULL;
ALTER TABLE media_objects ADD FOREIGN KEY (id,ready_id) REFERENCES media_variants(media_id,generation);

-- A retired generation is never reused. No owner or media ID is retained here.
CREATE TABLE retired_generations (generation uuid PRIMARY KEY);

CREATE TABLE account_tombstones (
    account_id uuid PRIMARY KEY,
    deletion_request_id uuid NOT NULL,
    requested_at timestamptz NOT NULL
);
CREATE TABLE inbox_events (event_id uuid PRIMARY KEY, received_at timestamptz NOT NULL DEFAULT clock_timestamp());
CREATE TABLE message_quarantine (stream_sequence bigint PRIMARY KEY, reason text NOT NULL);

CREATE FUNCTION media_apply_runtime_grants() RETURNS void LANGUAGE plpgsql AS $$
BEGIN
 IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname='media_app') THEN RETURN; END IF;
 REVOKE ALL ON SCHEMA public FROM PUBLIC;
 REVOKE ALL ON ALL TABLES IN SCHEMA public FROM PUBLIC, media_app;
 GRANT USAGE ON SCHEMA public TO media_app;
 GRANT SELECT, INSERT ON retired_generations, account_tombstones, inbox_events, message_quarantine TO media_app;
 GRANT SELECT, INSERT, DELETE ON media_objects, media_variants TO media_app;
 GRANT UPDATE(status,expire_at,output_reservation,input_removed,input_cleanup_at,
              available_at,lease_id,attempts,ready_id,verification_attempts) ON media_objects TO media_app;
 GRANT UPDATE(cleanup_at,content_type,full_size,thumbnail_size) ON media_variants TO media_app;
END $$;
REVOKE ALL ON FUNCTION media_apply_runtime_grants() FROM PUBLIC;
SELECT media_apply_runtime_grants();
