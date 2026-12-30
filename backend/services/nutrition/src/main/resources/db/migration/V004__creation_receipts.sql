-- Keep no snapshot or foreign key to the result: deleting it must not free a key.
CREATE TABLE creation_receipts (
    user_id uuid NOT NULL,
    operation varchar(32) NOT NULL CHECK (operation IN ('addFoodEntry', 'createSavedDish')),
    idempotency_key uuid NOT NULL,
    request_hash varchar(64) NOT NULL CHECK (request_hash ~ '^[0-9a-f]{64}$'),
    result_id uuid NOT NULL,
    PRIMARY KEY (user_id, operation, idempotency_key)
);
ALTER TABLE creation_receipts ENABLE ROW LEVEL SECURITY;
CREATE POLICY receipt_read ON creation_receipts FOR SELECT USING (true);
CREATE POLICY receipt_insert ON creation_receipts FOR INSERT
    WITH CHECK (NOT EXISTS (SELECT FROM account_tombstones t WHERE t.user_id = creation_receipts.user_id));
CREATE POLICY receipt_erase ON creation_receipts FOR DELETE
    USING (EXISTS (SELECT FROM account_tombstones t WHERE t.user_id = creation_receipts.user_id));

-- Even a V003 worker writes the tombstone before acknowledging account deletion.
-- Run with the caller's privileges, including the tombstone-gated DELETE policy.
CREATE FUNCTION erase_creation_receipts() RETURNS trigger LANGUAGE plpgsql
SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    DELETE FROM public.creation_receipts WHERE user_id = NEW.user_id;
    RETURN NEW;
END $$;
REVOKE EXECUTE ON FUNCTION erase_creation_receipts() FROM PUBLIC;
CREATE TRIGGER erase_creation_receipts AFTER INSERT ON account_tombstones
    FOR EACH ROW EXECUTE FUNCTION erase_creation_receipts();
