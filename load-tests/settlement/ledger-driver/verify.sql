-- 시드·마감 검사와 규모. 인덱스 생성 뒤에 실행한다(인덱스 없이 검사하면 분개별 조회가 순차 스캔이 된다).
-- 1) 분개별 차대 균형, 2) 항목 없는 분개, 3) 마감 + 꼬리 = 전체 이력(driver_state의 판매자마다, 3계정).
\set ON_ERROR_STOP on
SET client_min_messages = warning;

\echo '--- 시드 검사 (violations는 모두 0이어야 한다)'
SELECT 'unbalanced_journals' AS check_name, count(*) AS violations
  FROM (SELECT journal_id FROM settlement_entry
         GROUP BY journal_id
        HAVING sum(CASE WHEN entry_side = 'DEBIT' THEN amount_won ELSE 0 END)
            <> sum(CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE 0 END)) x;

SELECT 'journals_without_entries' AS check_name, count(*) AS violations
  FROM settlement_journal j
 WHERE NOT EXISTS (SELECT 1 FROM settlement_entry e WHERE e.journal_id = j.journal_id);

WITH hist AS (
    SELECT e.seller_id, e.account_code,
           COALESCE(SUM(CASE WHEN e.entry_side = 'CREDIT' THEN e.amount_won ELSE -e.amount_won END), 0) AS net
      FROM settlement_entry e
      JOIN driver_state d ON d.seller_id = e.seller_id
     WHERE e.account_code IN ('SELLER_PAYABLE', 'SELLER_RESERVE', 'PLATFORM_FEE')
     GROUP BY 1, 2
), cut AS (
    SELECT d.seller_id, v.account_code, v.net
      FROM driver_state d
      CROSS JOIN LATERAL (VALUES
            ('SELLER_PAYABLE', COALESCE((SELECT payable_won FROM settlement_seller_balance_checkpoint b WHERE b.seller_id = d.seller_id), 0)),
            ('SELLER_RESERVE', COALESCE((SELECT reserve_won FROM settlement_seller_balance_checkpoint b WHERE b.seller_id = d.seller_id), 0)),
            ('PLATFORM_FEE',   COALESCE((SELECT fee_won     FROM settlement_seller_balance_checkpoint b WHERE b.seller_id = d.seller_id), 0))
      ) AS v(account_code, net)
), tail AS (
    SELECT e.seller_id, e.account_code,
           COALESCE(SUM(CASE WHEN e.entry_side = 'CREDIT' THEN e.amount_won ELSE -e.amount_won END), 0) AS net
      FROM settlement_entry e
      JOIN driver_state d ON d.seller_id = e.seller_id AND e.entry_id >= d.cursor
     GROUP BY 1, 2
), folded AS (
    SELECT c.seller_id, c.account_code, c.net + COALESCE(t.net, 0) AS net
      FROM cut c
      LEFT JOIN tail t ON t.seller_id = c.seller_id AND t.account_code = c.account_code
)
SELECT 'checkpoint_plus_tail_vs_history' AS check_name,
       count(*) FILTER (WHERE h.net IS DISTINCT FROM f.net) AS violations,
       count(DISTINCT h.seller_id) AS sellers
  FROM hist h FULL JOIN folded f USING (seller_id, account_code);

\echo '--- 규모'
SELECT d.seller_id, d.target_entries,
       (SELECT count(*) FROM settlement_entry e WHERE e.seller_id = d.seller_id AND e.entry_id >= d.cursor) AS target_tail_rows
  FROM driver_state d ORDER BY d.target_entries;
SELECT (SELECT count(*) FROM settlement_entry) AS entries,
       (SELECT count(*) FROM settlement_journal) AS journals,
       (SELECT count(*) FROM driver_state) AS monitored_sellers,
       (SELECT count(*) FROM settlement_seller_balance_checkpoint) AS checkpoints;

SELECT 'settlement_entry_size' AS item, pg_size_pretty(pg_relation_size('settlement_entry')) AS value
UNION ALL SELECT 'settlement_entry_indexes', pg_size_pretty(pg_indexes_size('settlement_entry'))
UNION ALL SELECT 'settlement_journal_size', pg_size_pretty(pg_relation_size('settlement_journal'))
UNION ALL SELECT 'database_size', pg_size_pretty(pg_database_size(current_database()));
