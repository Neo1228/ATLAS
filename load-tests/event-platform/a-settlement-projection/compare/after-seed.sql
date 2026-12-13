-- 시드 뒤: 마감 행(현행 V10 상태)을 만든다. 커서는 마지막 항목에서 :tail 건 앞이라 꼬리가 운영 안전 지연(5분 x 400건/s)과 같다.
\set ON_ERROR_STOP on
ANALYZE;
WITH boundary AS (
    SELECT entry_id FROM settlement_entry ORDER BY entry_id DESC OFFSET :tail LIMIT 1
), upd AS (
    UPDATE settlement_balance_checkpoint_cursor SET entry_id = (SELECT entry_id FROM boundary) RETURNING entry_id
)
INSERT INTO settlement_seller_balance_checkpoint (seller_id, payable_won, reserve_won, fee_won)
SELECT e.seller_id,
       COALESCE(SUM(CASE WHEN account_code = 'SELLER_PAYABLE' THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0),
       COALESCE(SUM(CASE WHEN account_code = 'SELLER_RESERVE' THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0),
       COALESCE(SUM(CASE WHEN account_code = 'PLATFORM_FEE' THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0)
  FROM settlement_entry e, upd
 WHERE e.seller_id IS NOT NULL AND e.entry_id < upd.entry_id
 GROUP BY e.seller_id
ON CONFLICT (seller_id) DO UPDATE SET payable_won = EXCLUDED.payable_won, reserve_won = EXCLUDED.reserve_won, fee_won = EXCLUDED.fee_won;
VACUUM (ANALYZE);
SELECT 'journals' AS what, count(*) FROM settlement_journal
UNION ALL SELECT 'entries', count(*) FROM settlement_entry
UNION ALL SELECT 'unbalanced_journals', count(*) FROM (
    SELECT journal_id FROM settlement_entry GROUP BY journal_id
    HAVING SUM(CASE WHEN entry_side = 'DEBIT' THEN amount_won ELSE 0 END)
        <> SUM(CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE 0 END)) u
UNION ALL SELECT 'top10_entries', count(*) FROM settlement_entry
 WHERE seller_id IN (SELECT md5('seller-' || n)::uuid FROM generate_series(1, 10) n)
UNION ALL SELECT 'checkpoint_sellers', count(*) FROM settlement_seller_balance_checkpoint;
