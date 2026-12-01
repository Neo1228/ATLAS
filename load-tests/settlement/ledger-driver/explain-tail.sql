-- after의 꼬리 합 문장. 실제 읽기 비용은 이 문장이 정한다(마감 행 조회는 1행).
\set ON_ERROR_STOP on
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
 WHERE seller_id = :'target'
   AND entry_id >= :'cursor'::uuid;
