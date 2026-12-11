-- 현행(V10, ADR-0104): 마감 행 + 마감 커서 이후 꼬리. 커서는 SettlementJournalRepository.sellerBalance 와 같이 리터럴로 넣는다.
\set r random(1, 100)
\if :r <= 50
\set s random(1, 10)
\else
\set s random(11, 1000)
\endif
SELECT '''' || entry_id::text || '''' AS cur FROM settlement_balance_checkpoint_cursor \gset
SELECT COALESCE(b.payable_won, 0) + COALESCE(t.payable, 0) AS payable,
       COALESCE(b.reserve_won, 0) + COALESCE(t.reserve, 0) AS reserve,
       COALESCE(b.fee_won, 0) + COALESCE(t.fee, 0) AS fee
FROM (SELECT md5('seller-' || :s)::uuid AS seller_id) k
LEFT JOIN settlement_seller_balance_checkpoint b ON b.seller_id = k.seller_id
CROSS JOIN LATERAL (
    SELECT COALESCE(SUM(CASE WHEN account_code = 'SELLER_PAYABLE' THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0) AS payable,
           COALESCE(SUM(CASE WHEN account_code = 'SELLER_RESERVE' THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0) AS reserve,
           COALESCE(SUM(CASE WHEN account_code = 'PLATFORM_FEE' THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0) AS fee
    FROM settlement_entry WHERE seller_id = k.seller_id AND entry_id >= :cur::uuid) t;
