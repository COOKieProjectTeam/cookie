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
 PRIMARY KEY(stream,stream_sequence,subject,message_hash)
);
GRANT SELECT ON ingredients,ingredient_aliases,catalog_state TO recipe_app;
GRANT SELECT,INSERT ON account_tombstones,inbox_events,message_quarantine TO recipe_app;


-- A runtime instance may latch a loss of history but may never clear it.
CREATE TABLE recipe_delivery_guard (
 singleton boolean PRIMARY KEY DEFAULT true CHECK(singleton),
 generation text, checked_at timestamptz,
 verified_through bigint NOT NULL DEFAULT 0, blocked boolean NOT NULL DEFAULT false
);
INSERT INTO recipe_delivery_guard DEFAULT VALUES;
GRANT SELECT ON recipe_delivery_guard TO recipe_app;


-- Only an empty, acknowledged durable can prove the whole sampled prefix was consumed.
-- Never advance past pending deliveries, even when the ACK floor continues to move.
CREATE FUNCTION observe_recipe_delivery(epoch text, first_seq bigint, last_seq bigint, sampled timestamptz, drained boolean)
RETURNS boolean LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, public, pg_temp AS $$
DECLARE safe boolean;
BEGIN
 PERFORM pg_advisory_xact_lock(91,3);
 UPDATE public.recipe_delivery_guard SET
   blocked = blocked OR epoch IS NULL OR first_seq > verified_through+1 OR
      (generation IS NOT NULL AND generation <> epoch) OR
      (last_seq < verified_through AND (checked_at IS NULL OR sampled > checked_at)),
   generation = coalesce(generation,epoch),
   checked_at = CASE WHEN drained AND sampled<=clock_timestamp()+interval '5 seconds'
      THEN greatest(checked_at,sampled) ELSE checked_at END,
   verified_through = CASE WHEN drained AND (checked_at IS NULL OR sampled >= checked_at)
      AND sampled<=clock_timestamp()+interval '5 seconds'
      THEN greatest(verified_through,last_seq) ELSE verified_through END
 RETURNING NOT blocked INTO STRICT safe;
 RETURN safe;
END $$;
REVOKE ALL ON FUNCTION observe_recipe_delivery(text,bigint,bigint,timestamptz,boolean) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION observe_recipe_delivery(text,bigint,bigint,timestamptz,boolean) TO recipe_app;
