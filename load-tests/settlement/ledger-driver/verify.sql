-- 시드·마감 검사와 규모. 인덱스 생성 뒤에 실행한다(인덱스 없이 검사하면 분개별 조회가 순차 스캔이 된다).
-- 1) 분개별 차대 균형, 2) 항목 없는 분개, 3) 마감 + 꼬리 = 전체 이력(판매자·계정별).
-- psql 변수: target.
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

WITH history AS (
    SELECT account_code,
           COALESCE(SUM(CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END), 0) AS net
      FROM settlement_entry
     WHERE seller_id = :'target'::uuid
       AND account_code IN ('SELLER_PAYABLE', 'SELLER_RESERVE', 'PLATFORM_FEE')
     GROUP BY account_code
), cut AS (
    SELECT 'SELLER_PAYABLE' AS account_code, payable_won AS net FROM settlement_seller_balance_checkpoint WHERE seller_id = :'target'::uuid
    UNION ALL SELECT 'SELLER_RESERVE', reserve_won FROM settlement_seller_balance_checkpoint WHERE seller_id = :'target'::uuid
    UNION ALL SELECT 'PLATFORM_FEE', fee_won FROM settlement_seller_balance_checkpoint WHERE seller_id = :'target'::uuid
), tail AS (
    SELECT account_code,
           COALESCE(SUM(CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END), 0) AS net
      FROM settlement_entry
     WHERE seller_id = :'target'::uuid
       AND entry_id >= (SELECT cursor FROM driver_state WHERE seller_id = :'target'::uuid)
     GROUP BY account_code
), folded AS (
    SELECT c.account_code, c.net + COALESCE(t.net, 0) AS net FROM cut c LEFT JOIN tail t USING (account_code)
)
SELECT 'checkpoint_plus_tail_vs_history' AS check_name,
       count(*) FILTER (WHERE f.net IS DISTINCT FROM s.net) AS violations,
       count(*) AS accounts
  FROM history f FULL JOIN folded s USING (account_code);

\echo '--- 규모'
SELECT d.target_entries, d.total_entries, d.tail_rows,
       (SELECT count(*) FROM settlement_entry WHERE seller_id = d.seller_id AND entry_id >= d.cursor) AS target_tail_rows,
       (SELECT count(*) FROM settlement_journal) AS journals,
       (SELECT count(*) FROM settlement_entry) AS entries
  FROM driver_state d;

SELECT 'settlement_entry_size' AS item, pg_size_pretty(pg_relation_size('settlement_entry')) AS value
UNION ALL SELECT 'settlement_entry_indexes', pg_size_pretty(pg_indexes_size('settlement_entry'))
UNION ALL SELECT 'settlement_journal_size', pg_size_pretty(pg_relation_size('settlement_journal'))
UNION ALL SELECT 'database_size', pg_size_pretty(pg_database_size(current_database()));
