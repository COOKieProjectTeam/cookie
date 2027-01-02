-- Poll least recently attempted receipts first, even after a process restart.
-- A browser has at most twelve active receipts, indexed by browser_hash.
ALTER TABLE web_bff.deletion_receipts ADD COLUMN last_checked_at timestamptz;
