-- Last relevant User profile revision observed while this period was active.
ALTER TABLE subscription_periods
    ADD COLUMN calendar_signal bigint NOT NULL DEFAULT 0 CHECK (calendar_signal >= 0);
