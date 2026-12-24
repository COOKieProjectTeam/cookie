-- A renewal can start at the exact Instant that closed the preceding period.
-- timestamptz stores whole microseconds. Retain the remainder for exact comparisons.
ALTER TABLE subscription_periods ADD COLUMN valid_until_submicro_ns smallint NOT NULL DEFAULT 0
    CHECK (valid_until_submicro_ns BETWEEN 0 AND 999);
