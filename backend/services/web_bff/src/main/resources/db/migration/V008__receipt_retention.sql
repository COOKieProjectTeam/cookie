-- A completed receipt uses Identity's absolute deadline. An unresolved receipt
-- follows the browser marker, with a grace period for late replies and retries.
ALTER TABLE web_bff.deletion_receipts
    ADD COLUMN completed boolean NOT NULL DEFAULT false,
    ADD COLUMN missing_since timestamptz,
    ALTER COLUMN expires_at SET DEFAULT (now() + interval '395 days');

UPDATE web_bff.deletion_receipts SET completed = true WHERE accepted AND expires_at IS NOT NULL;
UPDATE web_bff.deletion_receipts SET expires_at = now() + interval '395 days' WHERE expires_at IS NULL;
ALTER TABLE web_bff.deletion_receipts ALTER COLUMN expires_at SET NOT NULL;
