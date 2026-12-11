-- 정산서 합계(sellerStatementTotals)의 항목 갈래 period_entries: 기간 안 판매자 분개의 수수료·보류 항목
\set r random(1, 100)
\if :r <= 50
\set s random(1, 10)
\else
\set s random(11, 1000)
\endif
SELECT COALESCE(SUM(CASE WHEN e.account_code = 'PLATFORM_FEE' THEN CASE WHEN e.entry_side = 'CREDIT' THEN e.amount_won ELSE -e.amount_won END ELSE 0 END), 0) AS fee,
       COALESCE(SUM(CASE WHEN e.account_code = 'SELLER_RESERVE' THEN CASE WHEN e.entry_side = 'CREDIT' THEN e.amount_won ELSE -e.amount_won END ELSE 0 END), 0) AS reserve
FROM settlement_entry e
WHERE e.seller_id = md5('seller-' || :s)::uuid AND e.account_code IN ('PLATFORM_FEE', 'SELLER_RESERVE')
  AND e.journal_id IN (SELECT j.journal_id FROM settlement_journal j
                       WHERE j.seller_id = md5('seller-' || :s)::uuid
                         AND j.recorded_at >= now() - interval '30 days' AND j.recorded_at < now());
