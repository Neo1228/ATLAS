-- ADR-0103 기준선(V10 이전): 판매자 이력 전체 합산
\set r random(1, 100)
\if :r <= 50
\set s random(1, 10)
\else
\set s random(11, 1000)
\endif
SELECT COALESCE(SUM(CASE WHEN account_code = 'SELLER_PAYABLE' THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0) AS payable,
       COALESCE(SUM(CASE WHEN account_code = 'SELLER_RESERVE' THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0) AS reserve,
       COALESCE(SUM(CASE WHEN account_code = 'PLATFORM_FEE' THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0) AS fee
FROM settlement_entry WHERE seller_id = md5('seller-' || :s)::uuid;
