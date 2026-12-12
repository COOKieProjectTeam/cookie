REVOKE CREATE ON SCHEMA public FROM PUBLIC;
CREATE TABLE ingredients (
 id uuid PRIMARY KEY, editorial_key text UNIQUE NOT NULL, name text NOT NULL,
 normalized_name text NOT NULL, state text NOT NULL,
 base_unit text NOT NULL CHECK (base_unit IN ('G','ML')),
 discoverable boolean NOT NULL DEFAULT false, active boolean NOT NULL DEFAULT false,
 version bigint NOT NULL DEFAULT 1, created_at timestamptz NOT NULL DEFAULT now(),
 updated_at timestamptz NOT NULL DEFAULT now(), UNIQUE(normalized_name,state,base_unit)
);
CREATE TABLE ingredient_aliases (
 ingredient_id uuid REFERENCES ingredients NOT NULL, alias text NOT NULL, normalized_alias text NOT NULL,
 PRIMARY KEY(ingredient_id,normalized_alias)
);
CREATE INDEX ingredient_alias_lookup ON ingredient_aliases(normalized_alias);
CREATE TABLE catalog_state (
 singleton boolean PRIMARY KEY DEFAULT true CHECK(singleton), revision bigint NOT NULL DEFAULT 0,
 updated_at timestamptz NOT NULL DEFAULT now()
);
INSERT INTO catalog_state DEFAULT VALUES;
CREATE TABLE account_tombstones (
 account_id uuid PRIMARY KEY, deletion_request_id uuid NOT NULL, deleted_at timestamptz NOT NULL
);
CREATE TABLE inbox_events (
 consumer_name text NOT NULL, event_id uuid NOT NULL, event_type text NOT NULL,
 processed_at timestamptz NOT NULL DEFAULT now(), PRIMARY KEY(consumer_name,event_id)
);
CREATE TABLE message_quarantine (
 stream text NOT NULL DEFAULT 'COOKIE_EVENTS', stream_sequence bigint NOT NULL, subject text NOT NULL,
 message_hash text NOT NULL, reason text NOT NULL, created_at timestamptz NOT NULL DEFAULT now(),
 PRIMARY KEY(stream,stream_sequence)
);
GRANT SELECT ON ingredients,ingredient_aliases,catalog_state TO recipe_app;
GRANT SELECT,INSERT ON account_tombstones,inbox_events,message_quarantine TO recipe_app;
