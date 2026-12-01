-- before: 판매자 이력 전체 합산. 버퍼 수를 근거로 쓴다(EXP-115와 같은 세 문장 합산).
\set ON_ERROR_STOP on
\echo '--- before: full-history balance'
EXPLAIN (ANALYZE, BUFFERS, TIMING on, SUMMARY on)
SELECT COALESCE(SUM(CASE WHEN account_code = 'SELLER_PAYABLE'
                         THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END
                         ELSE 0 END), 0) AS payable_won,
       COALESCE(SUM(CASE WHEN account_code = 'SELLER_RESERVE'
                         THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END
                         ELSE 0 END), 0) AS reserve_won,
       COALESCE(SUM(CASE WHEN account_code = 'PLATFORM_FEE'
                         THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END
                         ELSE 0 END), 0) AS fee_won
  FROM settlement_entry
 WHERE seller_id = :'target';
