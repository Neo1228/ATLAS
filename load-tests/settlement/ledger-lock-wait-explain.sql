-- Plan evidence for the two balance reads at the measured cursor.
\set ON_ERROR_STOP on
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING OFF)
SELECT COALESCE(SUM(CASE WHEN account_code = 'SELLER_PAYABLE'
            THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0),
       COALESCE(SUM(CASE WHEN account_code = 'SELLER_RESERVE'
            THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0),
       COALESCE(SUM(CASE WHEN account_code = 'PLATFORM_FEE'
            THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0)
  FROM settlement_entry WHERE seller_id = :'seller'::uuid;

SELECT entry_id AS cur FROM settlement_balance_checkpoint_cursor \gset
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING OFF)
SELECT COALESCE(SUM(CASE WHEN account_code = 'SELLER_PAYABLE'
            THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0),
       COALESCE(SUM(CASE WHEN account_code = 'SELLER_RESERVE'
            THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0),
       COALESCE(SUM(CASE WHEN account_code = 'PLATFORM_FEE'
            THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0)
  FROM settlement_entry WHERE seller_id = :'seller'::uuid AND entry_id >= :'cur'::uuid;
