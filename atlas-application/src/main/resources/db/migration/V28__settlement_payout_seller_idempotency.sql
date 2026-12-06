ALTER TABLE settlement_payout DROP CONSTRAINT settlement_payout_key_unique;
ALTER TABLE settlement_payout ADD CONSTRAINT settlement_payout_seller_key_unique UNIQUE (seller_id, idempotency_key);
