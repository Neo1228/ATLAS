-- 주문 번호 [:a, :b) 구간을 적재한다. psql -v a=0 -v b=1000000 -f 로 실행한다(load.sh 가 부른다).
\set ON_ERROR_STOP on
\timing on
SET session_replication_role = replica;  -- FK 검증과 원장 trigger 를 끈다(읽기 plan 측정용 적재)
SET synchronous_commit = off;
SET work_mem = '256MB';
-- 결제 환불 작업. PENDING/UNKNOWN 은 10만 건당 5건만 남는 stuck 행이다. 나머지는 COMPLETED(97%)/FAILED(2%)
INSERT INTO payment_refund_operation (refund_operation_id, attempt_id, capture_id, idempotency_key, amount_won, currency,
                                      provider_request_id, provider_refund_id, provider_status, refund_state,
                                      created_at, updated_at, provider_amount_minor, provider_currency)
SELECT seed.tuuid(i, seed.ts(i) + interval '2 days', 15), seed.tuuid(i, seed.ts(i), 12), 'CAP-' || i,
       CASE WHEN rf.claim THEN 'claim-rejected:' || seed.tuuid(i, seed.ts(i), 11) ELSE 'order-refund-' || i END,
       3000, 'KRW', seed.uid('req', i),
       CASE WHEN rf.st = 'COMPLETED' THEN 'RF-' || i END,
       CASE WHEN rf.st = 'COMPLETED' THEN 'COMPLETED' END, rf.st,
       seed.ts(i) + interval '2 days', seed.ts(i) + interval '2 days 1 minute', 3, 'USD'
FROM generate_series(:a, :b - 1) g(i)
CROSS JOIN LATERAL (SELECT CASE WHEN seed.rnd(i, 16) < 0.00005 * 33 THEN 'UNKNOWN'
                                WHEN seed.rnd(i, 17) < 0.02 THEN 'FAILED' ELSE 'COMPLETED' END AS st,
                           seed.ostate(i) = 'CANCELLED' AND seed.is_cart(i) AND seed.rnd(i, 9) < 0.02 AS claim) rf
WHERE seed.has_refund(i);
INSERT INTO order_refund_request (refund_id, order_id, seller_id, idempotency_key, amount_won, refund_status, created_at,
                                  payment_refund_operation_id, payment_refund_status, payment_idempotency_key)
SELECT seed.tuuid(i, seed.ts(i) + interval '2 days', 14), seed.tuuid(i, seed.ts(i), 10),
       seed.uid('seller', seed.seller_idx(i)),
       CASE WHEN rf.claim THEN 'claim-rejected:' || seed.tuuid(i, seed.ts(i), 11) ELSE 'order-refund-' || i END,
       3000, 'FULLY_RECORDED', seed.ts(i) + interval '2 days',
       seed.tuuid(i, seed.ts(i) + interval '2 days', 15), rf.st,
       CASE WHEN rf.claim THEN 'claim-rejected:' || seed.tuuid(i, seed.ts(i), 11) ELSE 'order-refund-' || i END
FROM generate_series(:a, :b - 1) g(i)
CROSS JOIN LATERAL (SELECT CASE WHEN seed.rnd(i, 16) < 0.00005 * 33 THEN 'UNKNOWN'
                                WHEN seed.rnd(i, 17) < 0.02 THEN 'FAILED' ELSE 'COMPLETED' END AS st,
                           seed.ostate(i) = 'CANCELLED' AND seed.is_cart(i) AND seed.rnd(i, 9) < 0.02 AS claim) rf
WHERE seed.has_refund(i);
-- 환불 원장: COMPLETED 환불 중 2/100,000 은 누락(drift)
INSERT INTO settlement_journal (journal_id, source_order_id, source_refund_id, seller_id, gross_amount_won, recorded_at)
SELECT seed.tuuid(i, seed.ts(i) + interval '2 days', 44), seed.tuuid(i, seed.ts(i), 10),
       seed.tuuid(i, seed.ts(i) + interval '2 days', 14),
       seed.uid('seller', seed.seller_idx(i)), 3000, seed.ts(i) + interval '2 days'
FROM generate_series(:a, :b - 1) g(i)
WHERE seed.has_refund(i) AND seed.rnd(i, 16) >= 0.00005 * 33 AND seed.rnd(i, 17) >= 0.02
  AND seed.rnd(i, 45) >= 0.00002;
