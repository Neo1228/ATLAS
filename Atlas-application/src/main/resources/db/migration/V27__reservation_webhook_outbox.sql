ALTER TABLE order_inventory_reservation_workflow
    ADD COLUMN callback_url VARCHAR(2048);

CREATE TABLE order_inventory_webhook_outbox (
    outbox_id BIGSERIAL PRIMARY KEY,
    workflow_id UUID NOT NULL UNIQUE REFERENCES order_inventory_reservation_workflow(workflow_id) ON DELETE CASCADE,
    callback_url VARCHAR(2048) NOT NULL,
    workflow_state VARCHAR(32) NOT NULL,
    last_error_code VARCHAR(128),
    delivery_state VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    attempts INTEGER NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_error VARCHAR(512),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    delivered_at TIMESTAMPTZ
);

CREATE INDEX idx_order_inventory_webhook_due
    ON order_inventory_webhook_outbox (delivery_state, next_attempt_at, outbox_id);
