-- Retention and account deletion cascade to attempts by delivery ID.
CREATE INDEX delivery_attempts_delivery ON delivery_attempts(delivery_id);

-- Reminder eligibility and rearming look up all device jobs for an occurrence.
CREATE INDEX delivery_jobs_occurrence ON delivery_jobs(occurrence_id) WHERE occurrence_id IS NOT NULL;
