DROP INDEX IF EXISTS idx_buyer_checkout_finalizer_due;

CREATE INDEX idx_buyer_checkout_finalizer_due
    ON buyer_checkout (state, created_at, checkout_id)
    WHERE state IN ('RESERVATION_PENDING', 'CANCEL_PENDING', 'INVENTORY_CLAIM_PENDING');
