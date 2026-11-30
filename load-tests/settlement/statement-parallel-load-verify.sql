-- EXP-137 정확성 검사(시간 측정 밖): 두 arm(기본·병렬 끔)의 세 문장 결과가 같은지 비교한다.
-- 마감 커서는 문장 안 서브질의로 읽는다(계획 모양은 달라지고 값만 본다. 측정용 문장은 드라이버에 있다).
-- usage: psql -v seller=<> -v "from=<>" -v "to=<>" -v parallel_off=false|true -tA -f statement-parallel-load-verify.sql
\set ON_ERROR_STOP on
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
\if :parallel_off
SET LOCAL max_parallel_workers_per_gather = 0;
\endif

SELECT 'totals|captured=' || captured || '|reversal=' || reversal || '|net=' || net
       || '|fee=' || fee || '|reserve=' || reserve || '|paid=' || paid_out
FROM (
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
    FROM period_flows flows CROSS JOIN period_entries entries CROSS JOIN period_payouts payouts
) t;

SELECT 'balance|payable=' || COALESCE(b.payable_won, 0)
       || '|reserve=' || COALESCE(b.reserve_won, 0) || '|fee=' || COALESCE(b.fee_won, 0)
FROM settlement_balance_checkpoint_cursor c
LEFT JOIN settlement_seller_balance_checkpoint b ON b.seller_id = :'seller'::uuid;

SELECT 'rows|count=' || count(*) || '|sum=' || COALESCE(SUM(amount), 0)
FROM (
    WITH rows AS (
        SELECT j.journal_id, j.recorded_at, j.gross_amount_won AS amount
        FROM settlement_journal j
        WHERE j.seller_id = :'seller'::uuid AND j.source_refund_id IS NULL AND j.checkout_id IS NULL
          AND j.source_payout_id IS NULL AND j.source_credit_back_id IS NULL
          AND j.recorded_at >= :'from'::timestamptz AND j.recorded_at < :'to'::timestamptz
        UNION ALL
        SELECT a.journal_id, a.recorded_at, a.amount_won
        FROM settlement_journal j JOIN settlement_seller_allocation a USING (journal_id)
        WHERE a.seller_id = :'seller'::uuid AND j.checkout_id IS NOT NULL
          AND a.recorded_at >= :'from'::timestamptz AND a.recorded_at < :'to'::timestamptz
        UNION ALL
        SELECT j.journal_id, j.recorded_at, -j.gross_amount_won
        FROM settlement_journal j
        WHERE j.seller_id = :'seller'::uuid AND j.source_refund_id IS NOT NULL
          AND j.recorded_at >= :'from'::timestamptz AND j.recorded_at < :'to'::timestamptz
        UNION ALL
        SELECT j.journal_id, j.recorded_at, j.gross_amount_won
        FROM settlement_journal j
        WHERE j.seller_id = :'seller'::uuid AND j.source_credit_back_id IS NOT NULL
          AND j.recorded_at >= :'from'::timestamptz AND j.recorded_at < :'to'::timestamptz
        UNION ALL
        SELECT j.journal_id, j.recorded_at, -j.gross_amount_won
        FROM settlement_journal j
        WHERE j.seller_id = :'seller'::uuid AND j.source_payout_id IS NOT NULL
          AND j.recorded_at >= :'from'::timestamptz AND j.recorded_at < :'to'::timestamptz
    )
    SELECT journal_id, recorded_at, amount
    FROM rows
    WHERE (NOT FALSE OR (recorded_at, journal_id) > (NULL::timestamptz, NULL::uuid))
    ORDER BY recorded_at ASC, journal_id ASC
    LIMIT 101
) x;

COMMIT;
