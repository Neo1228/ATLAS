-- 주문 번호 [:a, :b) 구간을 적재한다. psql -v a=0 -v b=1000000 -f 로 실행한다(load.sh 가 부른다).
\set ON_ERROR_STOP on
\timing on
SET session_replication_role = replica;  -- FK 검증과 원장 trigger 를 끈다(읽기 plan 측정용 적재)
SET synchronous_commit = off;
SET work_mem = '256MB';
INSERT INTO settlement_journal (journal_id, source_order_id, source_attempt_id, seller_id, checkout_id, gross_amount_won,
                                recorded_at, fee_amount_won, reserve_amount_won, fee_rate_bps, reserve_rate_bps)
SELECT seed.tuuid(i, seed.ts(i) + interval '1 minute', 40),
       CASE WHEN NOT seed.is_cart(i) THEN seed.tuuid(i, seed.ts(i), 10) END,
       seed.tuuid(i, seed.ts(i), 12),
       CASE WHEN NOT seed.is_cart(i) THEN seed.uid('seller', seed.seller_idx(i)) END,
       CASE WHEN seed.is_cart(i) THEN seed.tuuid(i, seed.ts(i), 11) END,
       5000 + floor(seed.rnd(i, 30) * 495000)::bigint, seed.ts(i) + interval '1 minute', 0, 0, 0, 0
FROM generate_series(:a, :b - 1) g(i)
WHERE seed.ostate(i) IN ('PAID', 'CANCELLED') AND seed.rnd(i, 41) >= 0.00002;  -- 2/100,000 은 원장 누락 drift

-- 결제 attempt 가 없는 원장(drift): 1/100,000
INSERT INTO settlement_journal (journal_id, source_order_id, source_attempt_id, seller_id, gross_amount_won, recorded_at)
SELECT seed.tuuid(i, seed.ts(i), 42), seed.tuuid(i, seed.ts(i), 10), seed.uid('orphan-att', i),
       seed.uid('seller', seed.seller_idx(i)), 10000, seed.ts(i)
FROM generate_series(:a, :b - 1) g(i)
WHERE seed.rnd(i, 43) < 0.00001;
