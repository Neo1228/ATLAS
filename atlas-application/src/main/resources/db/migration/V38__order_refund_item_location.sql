ALTER TABLE order_refund_request_item
    ADD COLUMN fulfillment_location_id uuid;

CREATE INDEX order_refund_request_item_location_idx
    ON order_refund_request_item (refund_id, fulfillment_location_id);
