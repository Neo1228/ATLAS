-- EXP-137 계획 증거: 정산서 세 문장의 EXPLAIN (ANALYZE, BUFFERS).
-- 부르는 쪽이 같은 트랜잭션에서 SET LOCAL max_parallel_workers_per_gather를 먼저 걸 수 있다.
-- :seller, :from, :to 는 psql -v 로 받는다.

\echo '--- sellerStatementTotals'
EXPLAIN (ANALYZE, BUFFERS)
WITH rows AS (
    SELECT j.gross_amount_won AS amount, FALSE AS refund
    FROM settlement_journal j
    WHERE j.seller_id = :'seller'::uuid AND j.source_refund_id IS NULL AND j.checkout_id IS NULL
      AND j.source_payout_id IS NULL AND j.source_credit_back_id IS NULL
      AND j.recorded_at >= :'from'::timestamptz AND j.recorded_at < :'to'::timestamptz
    UNION ALL
    SELECT a.amount_won, FALSE
    FROM settlement_journal j JOIN settlement_seller_allocation a USING (journal_id)
    WHERE a.seller_id = :'seller'::uuid AND j.checkout_id IS NOT NULL
      AND a.recorded_at >= :'from'::timestamptz AND a.recorded_at < :'to'::timestamptz
    UNION ALL
    SELECT j.gross_amount_won, TRUE
    FROM settlement_journal j
    WHERE j.seller_id = :'seller'::uuid AND j.source_refund_id IS NOT NULL
      AND j.recorded_at >= :'from'::timestamptz AND j.recorded_at < :'to'::timestamptz
    UNION ALL
    SELECT -j.gross_amount_won, TRUE
    FROM settlement_journal j
    WHERE j.seller_id = :'seller'::uuid AND j.source_credit_back_id IS NOT NULL
      AND j.recorded_at >= :'from'::timestamptz AND j.recorded_at < :'to'::timestamptz
), period_entries AS (
    SELECT
        COALESCE(SUM(CASE WHEN e.account_code = 'PLATFORM_FEE'
            THEN CASE WHEN e.entry_side = 'CREDIT' THEN e.amount_won ELSE -e.amount_won END
            ELSE 0 END), 0) AS fee,
        COALESCE(SUM(CASE WHEN e.account_code = 'SELLER_RESERVE'
            THEN CASE WHEN e.entry_side = 'CREDIT' THEN e.amount_won ELSE -e.amount_won END
            ELSE 0 END), 0) AS reserve
    FROM settlement_entry e
    WHERE e.seller_id = :'seller'::uuid AND e.account_code IN ('PLATFORM_FEE', 'SELLER_RESERVE')
      AND e.journal_id IN (
          SELECT j.journal_id FROM settlement_journal j
          WHERE j.seller_id = :'seller'::uuid
            AND j.recorded_at >= :'from'::timestamptz AND j.recorded_at < :'to'::timestamptz
          UNION ALL
          SELECT a.journal_id
          FROM settlement_journal j JOIN settlement_seller_allocation a USING (journal_id)
          WHERE a.seller_id = :'seller'::uuid AND j.checkout_id IS NOT NULL
            AND a.recorded_at >= :'from'::timestamptz AND a.recorded_at < :'to'::timestamptz)
), period_flows AS (
    SELECT COALESCE(SUM(amount) FILTER (WHERE NOT refund), 0) AS captured,
           COALESCE(-SUM(amount) FILTER (WHERE refund), 0) AS reversal,
           COALESCE(SUM(CASE WHEN refund THEN -amount ELSE amount END), 0) AS net
    FROM rows
), period_payouts AS (
    SELECT COALESCE(SUM(j.gross_amount_won), 0) AS paid_out
    FROM settlement_journal j
    WHERE j.seller_id = :'seller'::uuid AND j.source_payout_id IS NOT NULL
      AND j.recorded_at >= :'from'::timestamptz AND j.recorded_at < :'to'::timestamptz
)
SELECT flows.captured, flows.reversal, flows.net, entries.fee, entries.reserve, payouts.paid_out
FROM period_flows flows CROSS JOIN period_entries entries CROSS JOIN period_payouts payouts;

\echo '--- sellerStatementRows'
EXPLAIN (ANALYZE, BUFFERS)
WITH rows AS (
    SELECT j.journal_id, j.source_order_id AS order_id, j.source_attempt_id AS source_id,
           'ORDER_CAPTURE' AS type, j.recorded_at, j.gross_amount_won AS amount
    FROM settlement_journal j
    WHERE j.seller_id = :'seller'::uuid AND j.source_refund_id IS NULL AND j.checkout_id IS NULL
      AND j.source_payout_id IS NULL AND j.source_credit_back_id IS NULL
      AND j.recorded_at >= :'from'::timestamptz AND j.recorded_at < :'to'::timestamptz
    UNION ALL
    SELECT a.journal_id, a.order_id, j.checkout_id, 'CHECKOUT_ALLOCATION', a.recorded_at, a.amount_won
    FROM settlement_journal j JOIN settlement_seller_allocation a USING (journal_id)
    WHERE a.seller_id = :'seller'::uuid AND j.checkout_id IS NOT NULL
      AND a.recorded_at >= :'from'::timestamptz AND a.recorded_at < :'to'::timestamptz
    UNION ALL
    SELECT j.journal_id, j.source_order_id, j.source_refund_id, 'REFUND_REVERSAL', j.recorded_at,
           -j.gross_amount_won
    FROM settlement_journal j
    WHERE j.seller_id = :'seller'::uuid AND j.source_refund_id IS NOT NULL
      AND j.recorded_at >= :'from'::timestamptz AND j.recorded_at < :'to'::timestamptz
    UNION ALL
    SELECT j.journal_id, j.source_order_id, j.source_credit_back_id, 'CREDIT_BACK', j.recorded_at,
           j.gross_amount_won
    FROM settlement_journal j
    WHERE j.seller_id = :'seller'::uuid AND j.source_credit_back_id IS NOT NULL
      AND j.recorded_at >= :'from'::timestamptz AND j.recorded_at < :'to'::timestamptz
    UNION ALL
    SELECT j.journal_id, NULL::uuid, j.source_payout_id, 'PAYOUT', j.recorded_at,
           -j.gross_amount_won
    FROM settlement_journal j
    WHERE j.seller_id = :'seller'::uuid AND j.source_payout_id IS NOT NULL
      AND j.recorded_at >= :'from'::timestamptz AND j.recorded_at < :'to'::timestamptz
)
SELECT journal_id, order_id, source_id, type, recorded_at, amount
FROM rows
WHERE (NOT FALSE OR (recorded_at, journal_id) > (NULL::timestamptz, NULL::uuid))
ORDER BY recorded_at ASC, journal_id ASC
LIMIT 101;
