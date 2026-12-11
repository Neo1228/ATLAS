-- A4: materialized view 의 기간 합
\set r random(1, 100)
\if :r <= 50
\set s random(1, 10)
\else
\set s random(11, 1000)
\endif
SELECT COALESCE(SUM(CASE WHEN account_code = 'PLATFORM_FEE' THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0) AS fee,
       COALESCE(SUM(CASE WHEN account_code = 'SELLER_RESERVE' THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0) AS reserve
FROM arm_mv WHERE seller_id = md5('seller-' || :s)::uuid AND day >= (now() - interval '30 days')::date;
