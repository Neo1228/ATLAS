-- 주문 번호 [:a, :b) 구간을 적재한다. psql -v a=0 -v b=1000000 -f 로 실행한다(load.sh 가 부른다).
\set ON_ERROR_STOP on
\timing on
SET session_replication_role = replica;  -- FK 검증과 원장 trigger 를 끈다(읽기 plan 측정용 적재)
SET synchronous_commit = off;
SET work_mem = '256MB';
INSERT INTO payment_attempt (order_id, attempt_id, state, payment_phase, authorization_active, checkout_id, total_won,
                             provider_order_id, provider_authorization_id, provider_capture_id, approval_url,
                             approval_expires_at, provider_amount_minor, provider_currency, fx_rate_won_per_usd,
                             fx_rate_source, fx_rate_as_of)
SELECT CASE WHEN NOT seed.is_cart(i) THEN seed.tuuid(i, seed.ts(i), 10) END,
       seed.tuuid(i, seed.ts(i), 12),
       st.pstate,
       CASE WHEN st.pstate = 'CAPTURED' THEN 'CAPTURE' ELSE 'AUTHORIZATION' END,
       st.pstate = 'AUTHORIZATION_PENDING',
       CASE WHEN seed.is_cart(i) THEN seed.tuuid(i, seed.ts(i), 11) END,
       5000 + floor(seed.rnd(i, 30) * 495000)::bigint,
       CASE WHEN st.pstate <> 'NOT_STARTED' THEN 'PPO-' || i END,
       CASE WHEN st.pstate IN ('CAPTURED', 'AUTHORIZATION_PENDING') THEN 'AUTH-' || i END,
       CASE WHEN st.pstate = 'CAPTURED' THEN 'CAP-' || i END,
       CASE WHEN st.pstate = 'AUTHORIZATION_PENDING' THEN 'https://paypal.example/approve/' || i END,
       CASE WHEN st.pstate = 'AUTHORIZATION_PENDING' THEN seed.ts(i) + interval '3 hours' END,
       CASE WHEN st.pstate <> 'NOT_STARTED' THEN 100 + floor(seed.rnd(i, 30) * 40000)::bigint END,
       CASE WHEN st.pstate <> 'NOT_STARTED' THEN 'USD' END,
       CASE WHEN st.pstate <> 'NOT_STARTED' THEN 1350.1234567890 END,
       CASE WHEN st.pstate <> 'NOT_STARTED' THEN 'ECB' END,
       CASE WHEN st.pstate <> 'NOT_STARTED' THEN (seed.ts(i))::date END
FROM generate_series(:a, :b - 1) g(i)
CROSS JOIN LATERAL (SELECT CASE seed.ostate(i)
        WHEN 'PAID' THEN 'CAPTURED' WHEN 'CANCELLED' THEN 'CAPTURED'
        WHEN 'FAILED' THEN 'DECLINED' WHEN 'PAYMENT_PENDING' THEN 'AUTHORIZATION_PENDING'
        WHEN 'PAYMENT_UNKNOWN' THEN 'UNKNOWN' ELSE 'NOT_STARTED' END AS pstate) st;
