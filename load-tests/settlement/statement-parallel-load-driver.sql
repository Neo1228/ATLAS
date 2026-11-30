-- EXP-137: 정산서 조회 3문장(합계·잔액·행)과 같은 판매자 쓰기의 경합을 재는 드라이버.
-- 문장은 SettlementJournalRepository.sellerStatementTotals / sellerBalance / sellerStatementRows와
-- 같은 모양이다(파라미터만 psql 변수로 바꿨다). 바꿀 때는 원본 Java와 대조한다.

CREATE UNLOGGED TABLE IF NOT EXISTS probe_result (
    arm text, cell text, role text, worker int, iter int, ts timestamptz,
    totals_ms double precision, balance_ms double precision, rows_ms double precision,
    total_ms double precision,
    lock_wait_ms double precision, hold_ms double precision, commit_ms double precision
);
CREATE UNLOGGED TABLE IF NOT EXISTS probe_session (
    pid int, role text, arm text, cell text, started_at timestamptz
);
CREATE UNLOGGED TABLE IF NOT EXISTS probe_cell (
    cell text PRIMARY KEY, arm text, reader_kind text, parallel_setting text,
    seller_scale text, round int,
    start_at timestamptz, until_at timestamptz, ramp_seconds double precision,
    wall_seconds double precision, writers int, readers int, window_days int
);
CREATE UNLOGGED TABLE IF NOT EXISTS probe_gate (
    cell text PRIMARY KEY, load1_start text, load1_end text, load_start numeric, load_end numeric,
    other_stack text, clean boolean, pair_valid boolean, wal_bytes bigint
);
CREATE UNLOGGED TABLE IF NOT EXISTS probe_seed (max_entry_id uuid, seller_a uuid, seller_b uuid);

-- 쓰기 1회는 생산 recordRefund와 같은 순서다(EXP-133 드라이버와 같다):
--   판매자 advisory 락 -> 분개 1 + PSP_CLEARING 항목 1 -> 잔액 읽기(마감 + 꼬리) ->
--   SELLER_RESERVE/SELLER_PAYABLE 항목 2 -> COMMIT.
CREATE OR REPLACE PROCEDURE probe_write(
    p_arm text, p_cell text, p_worker int, p_until timestamptz, p_seller uuid)
LANGUAGE plpgsql AS $proc$
DECLARE
    t0 timestamptz; t1 timestamptz; t2 timestamptz; t3 timestamptz; t4 timestamptz;
    v_iter int := 0; v_journal uuid; v_rec timestamptz;
    v_cursor uuid; v_bp bigint; v_br bigint; v_bf bigint;
    v_payable bigint; v_reserve bigint; v_fee bigint;
    v_amount bigint := 10000; v_reserve_part bigint; v_payable_part bigint;
BEGIN
    INSERT INTO probe_session(pid, role, arm, cell, started_at)
        VALUES (pg_backend_pid(), 'writer', p_arm, p_cell, clock_timestamp());
    COMMIT;

    LOOP
        EXIT WHEN clock_timestamp() >= p_until;
        v_rec := clock_timestamp();
        t0 := clock_timestamp();
        PERFORM pg_advisory_xact_lock(hashtextextended('settlement-payout:' || p_seller::text, 0));
        t1 := clock_timestamp();

        INSERT INTO settlement_journal
            (source_order_id, source_refund_id, seller_id, gross_amount_won, recorded_at)
        VALUES (gen_random_uuid(), gen_random_uuid(), p_seller, v_amount, v_rec)
        RETURNING journal_id INTO v_journal;
        INSERT INTO settlement_entry (journal_id, seller_id, account_code, entry_side, amount_won, recorded_at)
        VALUES (v_journal, p_seller, 'PSP_CLEARING', 'CREDIT', v_amount, v_rec);
        t2 := clock_timestamp();

        SELECT c.entry_id, COALESCE(b.payable_won, 0), COALESCE(b.reserve_won, 0), COALESCE(b.fee_won, 0)
          INTO v_cursor, v_bp, v_br, v_bf
          FROM settlement_balance_checkpoint_cursor c
          LEFT JOIN settlement_seller_balance_checkpoint b ON b.seller_id = p_seller;
        EXECUTE format($f$
            SELECT COALESCE(SUM(CASE WHEN account_code = 'SELLER_PAYABLE'
                        THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0),
                   COALESCE(SUM(CASE WHEN account_code = 'SELLER_RESERVE'
                        THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0)
              FROM settlement_entry WHERE seller_id = %L AND entry_id >= %L::uuid
        $f$, p_seller, v_cursor) INTO v_payable, v_reserve;
        v_payable := v_payable + v_bp;
        v_reserve := v_reserve + v_br;

        v_reserve_part := CASE WHEN v_reserve >= 1000 THEN 1000 ELSE 0 END;
        v_payable_part := v_amount - v_reserve_part;
        INSERT INTO settlement_entry (journal_id, seller_id, account_code, entry_side, amount_won, recorded_at)
        VALUES (v_journal, p_seller, 'SELLER_RESERVE', 'DEBIT', v_reserve_part, v_rec);
        INSERT INTO settlement_entry (journal_id, seller_id, account_code, entry_side, amount_won, recorded_at)
        VALUES (v_journal, p_seller, 'SELLER_PAYABLE', 'DEBIT', v_payable_part, v_rec);
        t3 := clock_timestamp();

        COMMIT;
        t4 := clock_timestamp();

        INSERT INTO probe_result
            (arm, cell, role, worker, iter, ts, lock_wait_ms, hold_ms, commit_ms, total_ms)
        VALUES (p_arm, p_cell, 'writer', p_worker, v_iter, v_rec,
            extract(epoch FROM (t1 - t0)) * 1000,
            extract(epoch FROM (t3 - t1)) * 1000,
            extract(epoch FROM (t4 - t3)) * 1000,
            extract(epoch FROM (t4 - t0)) * 1000);
        COMMIT;
        v_iter := v_iter + 1;
    END LOOP;
END $proc$;

-- 정산서 요청 1회: 앱과 같은 순서의 세 문장을 REPEATABLE READ READ ONLY 트랜잭션에서 돈다.
-- p_parallel = 'default' | 'off'. 'off'는 이 트랜잭션에만 SET LOCAL을 건다(세션 기본값은 그대로).
CREATE OR REPLACE PROCEDURE probe_statement(
    p_arm text, p_cell text, p_worker int, p_until timestamptz,
    p_seller uuid, p_from timestamptz, p_to timestamptz, p_parallel text)
LANGUAGE plpgsql AS $proc$
DECLARE
    t0 timestamptz; t1 timestamptz; t2 timestamptz; t3 timestamptz;
    v_iter int := 0; v_n int; v_n_rows int; r record;
    v_captured bigint; v_reversal bigint; v_net bigint; v_fee bigint; v_reserve bigint; v_paid bigint;
    v_payable bigint; v_reserve_bal bigint; v_fee_bal bigint;
    v_cursor uuid; v_bp bigint; v_br bigint; v_bf bigint;
BEGIN
    INSERT INTO probe_session(pid, role, arm, cell, started_at)
        VALUES (pg_backend_pid(), 'reader:statement', p_arm, p_cell, clock_timestamp());
    COMMIT;
    -- 요청마다 새 트랜잭션(REPEATABLE READ READ ONLY)이어야 한다. 세션 기본값으로 두고,
    -- 결과 기록 트랜잭션만 READ WRITE로 연다(읽기 전용 트랜잭션에서는 probe_result에 쓸 수 없다).
    SET SESSION CHARACTERISTICS AS TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY;

    LOOP
        EXIT WHEN clock_timestamp() >= p_until;
        IF p_parallel = 'off' THEN
            SET LOCAL max_parallel_workers_per_gather = 0;
        END IF;
        t0 := clock_timestamp();

        -- sellerStatementTotals
        SELECT captured, reversal, net, fee, reserve, paid_out
          INTO v_captured, v_reversal, v_net, v_fee, v_reserve, v_paid
          FROM (
            WITH rows AS (
                SELECT j.gross_amount_won AS amount, FALSE AS refund
                FROM settlement_journal j
                WHERE j.seller_id = p_seller AND j.source_refund_id IS NULL AND j.checkout_id IS NULL
                  AND j.source_payout_id IS NULL AND j.source_credit_back_id IS NULL
                  AND j.recorded_at >= p_from AND j.recorded_at < p_to
                UNION ALL
                SELECT a.amount_won, FALSE
                FROM settlement_journal j JOIN settlement_seller_allocation a USING (journal_id)
                WHERE a.seller_id = p_seller AND j.checkout_id IS NOT NULL
                  AND a.recorded_at >= p_from AND a.recorded_at < p_to
                UNION ALL
                SELECT j.gross_amount_won, TRUE
                FROM settlement_journal j
                WHERE j.seller_id = p_seller AND j.source_refund_id IS NOT NULL
                  AND j.recorded_at >= p_from AND j.recorded_at < p_to
                UNION ALL
                SELECT -j.gross_amount_won, TRUE
                FROM settlement_journal j
                WHERE j.seller_id = p_seller AND j.source_credit_back_id IS NOT NULL
                  AND j.recorded_at >= p_from AND j.recorded_at < p_to
            ), period_entries AS (
                SELECT
                    COALESCE(SUM(CASE WHEN e.account_code = 'PLATFORM_FEE'
                        THEN CASE WHEN e.entry_side = 'CREDIT' THEN e.amount_won ELSE -e.amount_won END
                        ELSE 0 END), 0) AS fee,
                    COALESCE(SUM(CASE WHEN e.account_code = 'SELLER_RESERVE'
                        THEN CASE WHEN e.entry_side = 'CREDIT' THEN e.amount_won ELSE -e.amount_won END
                        ELSE 0 END), 0) AS reserve
                FROM settlement_entry e
                WHERE e.seller_id = p_seller AND e.account_code IN ('PLATFORM_FEE', 'SELLER_RESERVE')
                  AND e.journal_id IN (
                      SELECT j.journal_id FROM settlement_journal j
                      WHERE j.seller_id = p_seller AND j.recorded_at >= p_from AND j.recorded_at < p_to
                      UNION ALL
                      SELECT a.journal_id
                      FROM settlement_journal j JOIN settlement_seller_allocation a USING (journal_id)
                      WHERE a.seller_id = p_seller AND j.checkout_id IS NOT NULL
                        AND a.recorded_at >= p_from AND a.recorded_at < p_to)
            ), period_flows AS (
                SELECT COALESCE(SUM(amount) FILTER (WHERE NOT refund), 0) AS captured,
                       COALESCE(-SUM(amount) FILTER (WHERE refund), 0) AS reversal,
                       COALESCE(SUM(CASE WHEN refund THEN -amount ELSE amount END), 0) AS net
                FROM rows
            ), period_payouts AS (
                SELECT COALESCE(SUM(j.gross_amount_won), 0) AS paid_out
                FROM settlement_journal j
                WHERE j.seller_id = p_seller AND j.source_payout_id IS NOT NULL
                  AND j.recorded_at >= p_from AND j.recorded_at < p_to
            )
            SELECT flows.captured, flows.reversal, flows.net, entries.fee, entries.reserve, payouts.paid_out
            FROM period_flows flows CROSS JOIN period_entries entries CROSS JOIN period_payouts payouts
          ) t;
        t1 := clock_timestamp();

        -- sellerBalance (마감 행 + 커서 꼬리)
        SELECT c.entry_id, COALESCE(b.payable_won, 0), COALESCE(b.reserve_won, 0), COALESCE(b.fee_won, 0)
          INTO v_cursor, v_bp, v_br, v_bf
          FROM settlement_balance_checkpoint_cursor c
          LEFT JOIN settlement_seller_balance_checkpoint b ON b.seller_id = p_seller;
        EXECUTE format($f$
            SELECT COALESCE(SUM(CASE WHEN account_code = 'SELLER_PAYABLE'
                        THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0),
                   COALESCE(SUM(CASE WHEN account_code = 'SELLER_RESERVE'
                        THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0),
                   COALESCE(SUM(CASE WHEN account_code = 'PLATFORM_FEE'
                        THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0)
              FROM settlement_entry WHERE seller_id = %L AND entry_id >= %L::uuid
        $f$, p_seller, v_cursor) INTO v_payable, v_reserve_bal, v_fee_bal;
        v_payable := v_payable + v_bp;
        v_reserve_bal := v_reserve_bal + v_br;
        v_fee_bal := v_fee_bal + v_bf;
        t2 := clock_timestamp();

        -- sellerStatementRows (첫 페이지, cursor 없음, limit = 100 + 1)
        v_n_rows := 0;
        FOR r IN
            WITH rows AS (
                SELECT j.journal_id, j.source_order_id AS order_id, j.source_attempt_id AS source_id,
                       'ORDER_CAPTURE' AS type, j.recorded_at, j.gross_amount_won AS amount
                FROM settlement_journal j
                WHERE j.seller_id = p_seller AND j.source_refund_id IS NULL AND j.checkout_id IS NULL
                  AND j.source_payout_id IS NULL AND j.source_credit_back_id IS NULL
                  AND j.recorded_at >= p_from AND j.recorded_at < p_to
                UNION ALL
                SELECT a.journal_id, a.order_id, j.checkout_id, 'CHECKOUT_ALLOCATION', a.recorded_at, a.amount_won
                FROM settlement_journal j JOIN settlement_seller_allocation a USING (journal_id)
                WHERE a.seller_id = p_seller AND j.checkout_id IS NOT NULL
                  AND a.recorded_at >= p_from AND a.recorded_at < p_to
                UNION ALL
                SELECT j.journal_id, j.source_order_id, j.source_refund_id, 'REFUND_REVERSAL', j.recorded_at,
                       -j.gross_amount_won
                FROM settlement_journal j
                WHERE j.seller_id = p_seller AND j.source_refund_id IS NOT NULL
                  AND j.recorded_at >= p_from AND j.recorded_at < p_to
                UNION ALL
                SELECT j.journal_id, j.source_order_id, j.source_credit_back_id, 'CREDIT_BACK', j.recorded_at,
                       j.gross_amount_won
                FROM settlement_journal j
                WHERE j.seller_id = p_seller AND j.source_credit_back_id IS NOT NULL
                  AND j.recorded_at >= p_from AND j.recorded_at < p_to
                UNION ALL
                SELECT j.journal_id, NULL::uuid, j.source_payout_id, 'PAYOUT', j.recorded_at,
                       -j.gross_amount_won
                FROM settlement_journal j
                WHERE j.seller_id = p_seller AND j.source_payout_id IS NOT NULL
                  AND j.recorded_at >= p_from AND j.recorded_at < p_to
            )
            SELECT journal_id, order_id, source_id, type, recorded_at, amount
            FROM rows
            WHERE (NOT FALSE OR (recorded_at, journal_id) > (NULL::timestamptz, NULL::uuid))
            ORDER BY recorded_at ASC, journal_id ASC
            LIMIT 101
        LOOP
            v_n_rows := v_n_rows + 1;
        END LOOP;
        t3 := clock_timestamp();

        COMMIT;
        SET TRANSACTION READ WRITE;

        INSERT INTO probe_result
            (arm, cell, role, worker, iter, ts, totals_ms, balance_ms, rows_ms, total_ms)
        VALUES (p_arm, p_cell, 'reader:statement', p_worker, v_iter, t0,
            extract(epoch FROM (t1 - t0)) * 1000,
            extract(epoch FROM (t2 - t1)) * 1000,
            extract(epoch FROM (t3 - t2)) * 1000,
            extract(epoch FROM (t3 - t0)) * 1000);
        COMMIT;
        v_iter := v_iter + 1;
    END LOOP;
    COMMIT;   -- EXIT 조건이 연 읽기 전용 트랜잭션을 닫는다
END $proc$;

-- 시드 원장을 마감한다: 커서 아래 항목 합을 판매자별 마감 행에 넣고 커서를 최대 entry_id로 옮긴다.
-- 세션·쓰기가 없을 때만 부른다(운영 worker의 xid 경계 규칙은 EXP-115가 다룬다).
-- 이미 마감 행이 있으면 커서 이후 항목만 더한다(셀 정리 뒤 상태 복원에 쓴다).
CREATE OR REPLACE PROCEDURE fold_seed()
LANGUAGE plpgsql AS $proc$
DECLARE v_from uuid; v_to uuid;
BEGIN
    SELECT entry_id INTO v_from FROM settlement_balance_checkpoint_cursor FOR UPDATE;
    SELECT entry_id INTO v_to FROM settlement_entry ORDER BY entry_id DESC LIMIT 1;
    IF v_to IS NULL OR v_to <= v_from THEN COMMIT; RETURN; END IF;
    INSERT INTO settlement_seller_balance_checkpoint AS b (seller_id, payable_won, reserve_won, fee_won)
    SELECT seller_id,
        COALESCE(SUM(CASE WHEN account_code = 'SELLER_PAYABLE'
            THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0),
        COALESCE(SUM(CASE WHEN account_code = 'SELLER_RESERVE'
            THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0),
        COALESCE(SUM(CASE WHEN account_code = 'PLATFORM_FEE'
            THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0)
    FROM settlement_entry
    WHERE entry_id > v_from
    GROUP BY seller_id
    ON CONFLICT (seller_id) DO UPDATE
        SET payable_won = b.payable_won + excluded.payable_won,
            reserve_won = b.reserve_won + excluded.reserve_won,
            fee_won = b.fee_won + excluded.fee_won;
    UPDATE settlement_balance_checkpoint_cursor SET entry_id = v_to, folded_at = now();
    COMMIT;
END $proc$;
