-- W-C: HOT probe. refund_state PENDING -> UNKNOWN on a row inserted in the same transaction; no other column changes
-- -M prepared sends :var as bind parameters, so \gset values are used as plain text (no quoting).
-- (provider_refund_id stays NULL), so without the V39 pending index the update can be HOT.
\set k random(1, :pool)
\set u random(1, 9223372036854775807)
BEGIN;
SELECT attempt_id AS attempt_id, capture_id AS capture_id FROM bench_pool WHERE k = :k \gset p_
INSERT INTO payment_refund_operation (refund_operation_id, attempt_id, capture_id, idempotency_key, amount_won, currency,
    provider_amount_minor, provider_currency, provider_request_id, refund_state, created_at, updated_at)
VALUES (gen_random_uuid(), :p_attempt_id, :p_capture_id, 'bench-' || :u, 1, 'KRW', 1, 'USD', gen_random_uuid(),
    'PENDING', now(), now()) RETURNING refund_operation_id AS refund_operation_id \gset o_
UPDATE payment_refund_operation SET refund_state = 'UNKNOWN', updated_at = now() WHERE refund_operation_id = :o_refund_operation_id;
END;
