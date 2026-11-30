WITH ledger AS (
    SELECT
        COALESCE(SUM(CASE WHEN account_code = 'SELLER_PAYABLE' THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0) AS payable,
        COALESCE(SUM(CASE WHEN account_code = 'SELLER_RESERVE' THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0) AS reserve,
        COALESCE(SUM(CASE WHEN account_code = 'PLATFORM_FEE'   THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0) AS fee
      FROM settlement_entry WHERE seller_id = :'seller'::uuid
), tail AS (
    SELECT
        COALESCE(SUM(CASE WHEN account_code = 'SELLER_PAYABLE' THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0) AS payable,
        COALESCE(SUM(CASE WHEN account_code = 'SELLER_RESERVE' THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0) AS reserve,
        COALESCE(SUM(CASE WHEN account_code = 'PLATFORM_FEE'   THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0) AS fee
      FROM settlement_entry
     WHERE seller_id = :'seller'::uuid
       AND entry_id >= (SELECT entry_id FROM settlement_balance_checkpoint_cursor)
), cp AS (
    SELECT payable_won, reserve_won, fee_won
      FROM settlement_seller_balance_checkpoint WHERE seller_id = :'seller'::uuid
)
SELECT (ledger.payable = cp.payable_won + tail.payable) AS payable_ok,
       (ledger.reserve = cp.reserve_won + tail.reserve) AS reserve_ok,
       (ledger.fee     = cp.fee_won     + tail.fee)     AS fee_ok,
       ledger.payable, cp.payable_won + tail.payable AS checkpoint_plus_tail
  FROM ledger CROSS JOIN tail CROSS JOIN cp
UNION ALL
SELECT NULL, NULL, NULL, NULL, NULL
 WHERE NOT EXISTS (SELECT 1 FROM settlement_seller_balance_checkpoint WHERE seller_id = :'seller'::uuid);
