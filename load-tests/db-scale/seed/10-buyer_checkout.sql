-- 주문 번호 [:a, :b) 구간을 적재한다. psql -v a=0 -v b=1000000 -f 로 실행한다(load.sh 가 부른다).
\set ON_ERROR_STOP on
\timing on
SET session_replication_role = replica;  -- FK 검증과 원장 trigger 를 끈다(읽기 plan 측정용 적재)
SET synchronous_commit = off;
SET work_mem = '256MB';
INSERT INTO buyer_checkout (checkout_id, buyer_ref, idempotency_key, state, total_won, created_at, updated_at,
                            cancellation_requested_at)
SELECT seed.tuuid(i, seed.ts(i), 11), 'buyer-' || seed.buyer_idx(i), 'idem-' || i,
       CASE seed.ostate(i) WHEN 'PAYMENT_UNKNOWN' THEN 'PAYMENT_UNKNOWN' ELSE seed.ostate(i) END,
       5000 + floor(seed.rnd(i, 30) * 495000)::bigint, seed.ts(i), seed.ts(i) + interval '1 minute',
       CASE WHEN seed.ostate(i) = 'CANCELLED' THEN seed.ts(i) + interval '3 minutes' END
FROM generate_series(:a, :b - 1) g(i)
WHERE seed.is_cart(i);
