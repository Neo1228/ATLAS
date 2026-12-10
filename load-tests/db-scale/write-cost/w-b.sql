-- W-B: claim-rejected burst (both V39 indexes get entries: pending index once, claim-rejected index on insert and on status change).
-- -M prepared sends :var as bind parameters, so \gset values are used as plain text (no quoting).
\set k random(1, :pool)
\set u random(1, 9223372036854775807)
BEGIN;
SELECT attempt_id AS attempt_id, order_id AS order_id,
    seller_id AS seller_id, capture_id AS capture_id FROM bench_pool WHERE k = :k \gset p_
INSERT INTO payment_refund_operation (refund_operation_id, attempt_id, capture_id, idempotency_key, amount_won, currency,
    provider_amount_minor, provider_currency, provider_request_id, refund_state, created_at, updated_at)
VALUES (gen_random_uuid(), :p_attempt_id, :p_capture_id, 'claim-rejected:' || 'bench-' || :u, 1, 'KRW', 1, 'USD', gen_random_uuid(),
    'PENDING', now(), now()) RETURNING refund_operation_id AS refund_operation_id \gset o_
INSERT INTO order_refund_request (order_id, seller_id, idempotency_key, payment_idempotency_key, amount_won, refund_status,
    payment_refund_status, created_at)
VALUES (:p_order_id, :p_seller_id, 'claim-rejected:' || 'bench-' || :u, 'claim-rejected:' || 'bench-' || :u, 1, 'FULLY_RECORDED', 'PENDING', now())
RETURNING refund_id AS refund_id \gset r_
UPDATE order_refund_request SET payment_refund_operation_id = :o_refund_operation_id WHERE refund_id = :r_refund_id;
UPDATE payment_refund_operation SET refund_state = 'COMPLETED', provider_refund_id = 'bench-RF-' || :u,
    provider_status = 'COMPLETED', updated_at = now() WHERE refund_operation_id = :o_refund_operation_id;
UPDATE order_refund_request SET payment_refund_status = 'COMPLETED'
WHERE refund_id = :r_refund_id AND payment_refund_status <> 'COMPLETED';
END;
