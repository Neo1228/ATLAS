-- 같은 queue wave에서 이미 checkout slot을 받은 구매자를 뒤로 보내는 buyer-turn 공정성(ADR-0132).
ALTER TABLE admission_ticket
    ADD COLUMN IF NOT EXISTS buyer_priority smallint NOT NULL DEFAULT 0;

ALTER TABLE admission_counter
    ADD COLUMN IF NOT EXISTS wave_started_at timestamptz;

ALTER TABLE admission_ticket
    ADD CONSTRAINT admission_ticket_buyer_priority_valid
    CHECK (buyer_priority IN (0, 1));

CREATE INDEX IF NOT EXISTS admission_ticket_fair_fifo_idx
    ON admission_ticket (seller_id, sku_id, buyer_priority, sequence)
    WHERE status = 'WAITING';

CREATE INDEX IF NOT EXISTS admission_ticket_live_wave_idx
    ON admission_ticket (seller_id, sku_id, created_at)
    WHERE status IN ('WAITING', 'CHECKOUT_ACTIVE', 'CHECKOUT_STARTED');

CREATE INDEX IF NOT EXISTS admission_ticket_buyer_grant_idx
    ON admission_ticket (seller_id, sku_id, buyer_ref, checkout_slot_acquired_at)
    WHERE checkout_slot_acquired_at IS NOT NULL;
