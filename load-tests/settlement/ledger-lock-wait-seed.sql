SET session_replication_role = replica;   -- skip deferred balance guards while loading
INSERT INTO settlement_journal
    (journal_id, source_order_id, source_attempt_id, seller_id, gross_amount_won,
     fee_amount_won, reserve_amount_won, recorded_at)
SELECT md5('ledgerwait-journal-' || g)::uuid,
       md5('ledgerwait-order-' || g)::uuid,
       md5('ledgerwait-attempt-' || g)::uuid,
       :'seller'::uuid,
       10000 + (g * 7919) % 190000,
       (10000 + (g * 7919) % 190000) * 3 / 100,
       (10000 + (g * 7919) % 190000) * 5 / 100,
       now() - ((g * 7919) % 730) * interval '1 day' - ((g * 13) % 1440) * interval '1 minute'
  FROM generate_series(1, :journals) g;

INSERT INTO settlement_entry
    (journal_id, seller_id, account_code, entry_side, amount_won, recorded_at)
SELECT j.journal_id, j.seller_id, v.account_code, v.entry_side, v.amount_won, j.recorded_at
  FROM settlement_journal j
  CROSS JOIN LATERAL (VALUES
        ('PSP_CLEARING',   'DEBIT',  j.gross_amount_won),
        ('SELLER_PAYABLE', 'CREDIT', j.gross_amount_won - j.fee_amount_won - j.reserve_amount_won),
        ('PLATFORM_FEE',   'CREDIT', j.fee_amount_won),
        ('SELLER_RESERVE', 'CREDIT', j.reserve_amount_won)
  ) AS v(account_code, entry_side, amount_won);
RESET session_replication_role;
