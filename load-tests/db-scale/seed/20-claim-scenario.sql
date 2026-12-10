SET session_replication_role = replica;
-- 재고 claim 거절 보상 대기 checkout 100건(정상 상태에서는 소수), 그중 40건은 claim-rejected 환불이 있다
INSERT INTO buyer_checkout (checkout_id, buyer_ref, idempotency_key, state, total_won, created_at, updated_at)
SELECT seed.tuuid(i, seed.ts(i), 11), 'buyer-' || (700000 + i % 1000), 'idem-' || i, 'INVENTORY_CLAIM_PENDING', 10000,
       (SELECT max(created_at) FROM purchase_order) - interval '1 hour', (SELECT max(created_at) FROM purchase_order) - interval '30 minutes'
FROM generate_series(900000000, 900000099) g(i) ON CONFLICT DO NOTHING;
INSERT INTO purchase_order (order_id, seller_id, buyer_ref, state, checkout_expires_at, created_at, updated_at, order_source, checkout_id)
SELECT seed.tuuid(i, seed.ts(i), 10), seed.uid('seller', 1 + i % 50), 'buyer-' || (700000 + i % 1000), 'INVENTORY_CLAIM_PENDING',
       now(), (SELECT max(created_at) FROM purchase_order) - interval '1 hour', now(), 'CART', seed.tuuid(i, seed.ts(i), 11)
FROM generate_series(900000000, 900000099) g(i) ON CONFLICT DO NOTHING;
INSERT INTO order_refund_request (refund_id, order_id, seller_id, idempotency_key, amount_won, refund_status, created_at, payment_refund_status)
SELECT seed.tuuid(i, seed.ts(i), 14), seed.tuuid(i, seed.ts(i), 10), seed.uid('seller', 1 + i % 50),
       'claim-rejected:' || seed.tuuid(i, seed.ts(i), 11), 3000, 'FULLY_RECORDED', (SELECT max(created_at) FROM purchase_order) - interval '40 minutes',
       CASE WHEN i % 4 < 2 THEN 'PENDING' WHEN i % 4 = 2 THEN 'UNKNOWN' ELSE 'COMPLETED' END
FROM generate_series(900000000, 900000039) g(i) ON CONFLICT DO NOTHING;
ANALYZE buyer_checkout, purchase_order, order_refund_request;
