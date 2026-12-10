-- 주문 번호 [:a, :b) 구간을 적재한다. psql -v a=0 -v b=1000000 -f 로 실행한다(load.sh 가 부른다).
\set ON_ERROR_STOP on
\timing on
SET session_replication_role = replica;  -- FK 검증과 원장 trigger 를 끈다(읽기 plan 측정용 적재)
SET synchronous_commit = off;
SET work_mem = '256MB';
INSERT INTO purchase_order (order_id, seller_id, campaign_id, ticket_id, buyer_ref, state, checkout_expires_at,
                            payment_attempt_id, created_at, updated_at, order_source, checkout_id)
SELECT seed.tuuid(i, seed.ts(i), 10), seed.uid('seller', seed.seller_idx(i)),
       CASE WHEN NOT seed.is_cart(i) THEN seed.uid('camp', i % 200) END,
       CASE WHEN NOT seed.is_cart(i) THEN seed.uid('tk', i) END,
       'buyer-' || seed.buyer_idx(i), seed.ostate(i), seed.ts(i) + interval '10 minutes',
       CASE WHEN seed.ostate(i) NOT IN ('EXPIRED', 'RESERVED') THEN seed.tuuid(i, seed.ts(i), 12) END,
       seed.ts(i), seed.ts(i) + interval '1 minute',
       CASE WHEN seed.is_cart(i) THEN 'CART' ELSE 'CAMPAIGN' END,
       CASE WHEN seed.is_cart(i) THEN seed.tuuid(i, seed.ts(i), 11) END
FROM generate_series(:a, :b - 1) g(i);
