ALTER TABLE buyer_checkout
    ADD COLUMN finalizer_lease_owner UUID,
    ADD COLUMN finalizer_lease_until TIMESTAMPTZ;

CREATE INDEX idx_buyer_checkout_finalizer_due
    ON buyer_checkout (state, created_at, checkout_id)
    WHERE state IN ('RESERVATION_PENDING', 'CANCEL_PENDING');
