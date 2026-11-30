CREATE UNLOGGED TABLE IF NOT EXISTS probe_result (
    arm text, cell text, role text, worker int, iter int, ts timestamptz,
    lock_wait_ms double precision, prewrite_ms double precision,
    balance_ms double precision, write_ms double precision,
    commit_ms double precision, hold_ms double precision, total_ms double precision
);
CREATE UNLOGGED TABLE IF NOT EXISTS probe_session (
    pid int, role text, arm text, cell text, started_at timestamptz
);
CREATE UNLOGGED TABLE IF NOT EXISTS probe_cell (
    cell text PRIMARY KEY, arm text, reader_kind text,
    start_at timestamptz, until_at timestamptz, ramp_seconds double precision,
    wall_seconds double precision
);
CREATE UNLOGGED TABLE IF NOT EXISTS probe_seed (max_entry_id uuid);
CREATE UNLOGGED TABLE IF NOT EXISTS wait_samples (
    cell text, ts timestamptz, waiter_pid int, waiter_role text,
    wait_ms double precision, locktype text, classid bigint, objid bigint,
    wait_event text, waiter_state text,
    blocker_pids int[], blocker_roles text, waiter_query text
);

-- Refund posting, exactly the shape of SettlementServiceImpl.recordRefund:
--   lockSellerPayouts -> journal + PSP_CLEARING entry -> reserveBalance -> 2 entries.
-- p_arm selects the balance statement: 'before' = seller-history SUM (A0),
-- 'after' = checkpoint row + tail with the cursor inlined as a literal
-- (SettlementJournalRepository.sellerBalance).
CREATE OR REPLACE PROCEDURE probe_write(
    p_arm text, p_cell text, p_worker int, p_until timestamptz, p_seller uuid)
LANGUAGE plpgsql AS $proc$
DECLARE
    t0 timestamptz; t1 timestamptz; t2 timestamptz; t3 timestamptz; t4 timestamptz; t5 timestamptz;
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
            (source_order_id, source_attempt_id, source_refund_id, seller_id, gross_amount_won, recorded_at)
        VALUES (gen_random_uuid(), NULL, gen_random_uuid(), p_seller, v_amount, v_rec)
        RETURNING journal_id INTO v_journal;
        INSERT INTO settlement_entry (journal_id, seller_id, account_code, entry_side, amount_won, recorded_at)
        VALUES (v_journal, p_seller, 'PSP_CLEARING', 'CREDIT', v_amount, v_rec);
        t2 := clock_timestamp();

        IF p_arm = 'before' THEN
            SELECT COALESCE(SUM(CASE WHEN account_code = 'SELLER_PAYABLE'
                        THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0),
                   COALESCE(SUM(CASE WHEN account_code = 'SELLER_RESERVE'
                        THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0),
                   COALESCE(SUM(CASE WHEN account_code = 'PLATFORM_FEE'
                        THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0)
              INTO v_payable, v_reserve, v_fee
              FROM settlement_entry WHERE seller_id = p_seller;
        ELSE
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
            $f$, p_seller, v_cursor) INTO v_payable, v_reserve, v_fee;
            v_payable := v_payable + v_bp;
            v_reserve := v_reserve + v_br;
        END IF;
        t3 := clock_timestamp();

        v_reserve_part := CASE WHEN v_reserve >= 1000 THEN 1000 ELSE 0 END;
        v_payable_part := v_amount - v_reserve_part;
        INSERT INTO settlement_entry (journal_id, seller_id, account_code, entry_side, amount_won, recorded_at)
        VALUES (v_journal, p_seller, 'SELLER_RESERVE', 'DEBIT', v_reserve_part, v_rec);
        INSERT INTO settlement_entry (journal_id, seller_id, account_code, entry_side, amount_won, recorded_at)
        VALUES (v_journal, p_seller, 'SELLER_PAYABLE', 'DEBIT', v_payable_part, v_rec);
        t4 := clock_timestamp();

        COMMIT;                      -- deferred balance guards + advisory lock release
        t5 := clock_timestamp();

        INSERT INTO probe_result
            (arm, cell, role, worker, iter, ts, lock_wait_ms, prewrite_ms, balance_ms,
             write_ms, commit_ms, hold_ms, total_ms)
        VALUES (p_arm, p_cell, 'writer', p_worker, v_iter, v_rec,
            extract(epoch FROM (t1 - t0)) * 1000,
            extract(epoch FROM (t2 - t1)) * 1000,
            extract(epoch FROM (t3 - t2)) * 1000,
            extract(epoch FROM (t4 - t3)) * 1000,
            extract(epoch FROM (t5 - t4)) * 1000,
            extract(epoch FROM (t5 - t1)) * 1000,
            extract(epoch FROM (t5 - t0)) * 1000);
        COMMIT;
        v_iter := v_iter + 1;
    END LOOP;
END $proc$;

-- Read side. No lock is taken; the only question is whether it delays writers.
-- 'balance' = the same statement the write path runs (p_arm selects which).
-- 'statement' = the period_entries branch of sellerStatementTotals, the only
-- part of the 30-day statement that ADR-0104 changed (A0 joined every seller
-- entry; Ac cuts period journals first).
CREATE OR REPLACE PROCEDURE probe_read(
    p_arm text, p_cell text, p_worker int, p_kind text,
    p_until timestamptz, p_seller uuid, p_from timestamptz, p_to timestamptz)
LANGUAGE plpgsql AS $proc$
DECLARE
    t0 timestamptz; t1 timestamptz; v_iter int := 0;
    v_cursor uuid; v_bp bigint; v_br bigint; v_bf bigint;
    v_a bigint; v_b bigint; v_c bigint;
BEGIN
    INSERT INTO probe_session(pid, role, arm, cell, started_at)
        VALUES (pg_backend_pid(), 'reader:' || p_kind, p_arm, p_cell, clock_timestamp());
    COMMIT;

    LOOP
        EXIT WHEN clock_timestamp() >= p_until;
        t0 := clock_timestamp();
        IF p_kind = 'balance' THEN
            IF p_arm = 'before' THEN
                SELECT COALESCE(SUM(CASE WHEN account_code = 'SELLER_PAYABLE'
                            THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0),
                       COALESCE(SUM(CASE WHEN account_code = 'SELLER_RESERVE'
                            THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0),
                       COALESCE(SUM(CASE WHEN account_code = 'PLATFORM_FEE'
                            THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0)
                  INTO v_a, v_b, v_c
                  FROM settlement_entry WHERE seller_id = p_seller;
            ELSE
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
                $f$, p_seller, v_cursor) INTO v_a, v_b, v_c;
            END IF;
        ELSE
            IF p_arm = 'before' THEN
                SELECT COALESCE(SUM(CASE WHEN e.account_code = 'PLATFORM_FEE'
                            THEN CASE WHEN e.entry_side = 'CREDIT' THEN e.amount_won ELSE -e.amount_won END ELSE 0 END), 0),
                       COALESCE(SUM(CASE WHEN e.account_code = 'SELLER_RESERVE'
                            THEN CASE WHEN e.entry_side = 'CREDIT' THEN e.amount_won ELSE -e.amount_won END ELSE 0 END), 0)
                  INTO v_a, v_b
                  FROM settlement_entry e JOIN settlement_journal j USING (journal_id)
                 WHERE e.seller_id = p_seller
                   AND j.recorded_at >= p_from AND j.recorded_at < p_to;
            ELSE
                SELECT COALESCE(SUM(CASE WHEN e.account_code = 'PLATFORM_FEE'
                            THEN CASE WHEN e.entry_side = 'CREDIT' THEN e.amount_won ELSE -e.amount_won END ELSE 0 END), 0),
                       COALESCE(SUM(CASE WHEN e.account_code = 'SELLER_RESERVE'
                            THEN CASE WHEN e.entry_side = 'CREDIT' THEN e.amount_won ELSE -e.amount_won END ELSE 0 END), 0)
                  INTO v_a, v_b
                  FROM settlement_entry e
                 WHERE e.seller_id = p_seller
                   AND e.account_code IN ('PLATFORM_FEE', 'SELLER_RESERVE')
                   AND e.journal_id IN (
                       SELECT j.journal_id FROM settlement_journal j
                        WHERE j.seller_id = p_seller
                          AND j.recorded_at >= p_from AND j.recorded_at < p_to
                       UNION ALL
                       SELECT a.journal_id
                         FROM settlement_journal j JOIN settlement_seller_allocation a USING (journal_id)
                        WHERE a.seller_id = p_seller AND j.checkout_id IS NOT NULL
                          AND a.recorded_at >= p_from AND a.recorded_at < p_to);
            END IF;
        END IF;
        t1 := clock_timestamp();

        INSERT INTO probe_result (arm, cell, role, worker, iter, ts, balance_ms)
        VALUES (p_arm, p_cell, 'reader:' || p_kind, p_worker, v_iter, t0,
                extract(epoch FROM (t1 - t0)) * 1000);
        COMMIT;
        v_iter := v_iter + 1;
    END LOOP;
END $proc$;

-- Single-session cost of the balance statement per arm (no contention).
-- This is the amount of time the arm adds to the seller's critical section.
CREATE OR REPLACE PROCEDURE calibrate(p_arm text, p_seller uuid, p_iters int)
LANGUAGE plpgsql AS $proc$
DECLARE
    i int := 0; t0 timestamptz; t1 timestamptz;
    v_cursor uuid; v_bp bigint; v_br bigint; v_bf bigint;
    v_a bigint; v_b bigint; v_c bigint;
BEGIN
    WHILE i < p_iters LOOP
        t0 := clock_timestamp();
        IF p_arm = 'before' THEN
            SELECT COALESCE(SUM(CASE WHEN account_code = 'SELLER_PAYABLE'
                        THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0),
                   COALESCE(SUM(CASE WHEN account_code = 'SELLER_RESERVE'
                        THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0),
                   COALESCE(SUM(CASE WHEN account_code = 'PLATFORM_FEE'
                        THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0)
              INTO v_a, v_b, v_c
              FROM settlement_entry WHERE seller_id = p_seller;
        ELSE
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
            $f$, p_seller, v_cursor) INTO v_a, v_b, v_c;
        END IF;
        t1 := clock_timestamp();
        INSERT INTO probe_result (arm, cell, role, worker, iter, ts, balance_ms)
        VALUES (p_arm, 'calib', 'calib', 0, i, t0, extract(epoch FROM (t1 - t0)) * 1000);
        COMMIT;
        i := i + 1;
    END LOOP;
END $proc$;

-- One-shot checkpoint fold: cursor := the largest committed entry_id.
-- Called only with no client sessions running, so the xid-boundary rule of
-- SettlementBalanceCheckpointRepository is not exercised here (EXP-115 covers it).
CREATE OR REPLACE PROCEDURE fold_checkpoint(p_seller uuid)
LANGUAGE plpgsql AS $proc$
DECLARE v_from uuid; v_to uuid;
BEGIN
    PERFORM 1 FROM settlement_balance_checkpoint_cursor FOR UPDATE SKIP LOCKED;
    IF NOT FOUND THEN COMMIT; RETURN; END IF;
    SELECT entry_id INTO v_from FROM settlement_balance_checkpoint_cursor;
    SELECT entry_id INTO v_to FROM settlement_entry ORDER BY entry_id DESC LIMIT 1;
    IF v_to IS NULL THEN COMMIT; RETURN; END IF;
    IF v_to <= v_from THEN COMMIT; RETURN; END IF;
    INSERT INTO settlement_seller_balance_checkpoint AS b (seller_id, payable_won, reserve_won, fee_won)
    SELECT seller_id,
        COALESCE(SUM(CASE WHEN account_code = 'SELLER_PAYABLE'
            THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0),
        COALESCE(SUM(CASE WHEN account_code = 'SELLER_RESERVE'
            THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0),
        COALESCE(SUM(CASE WHEN account_code = 'PLATFORM_FEE'
            THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0)
      FROM settlement_entry
     WHERE entry_id >= v_from AND entry_id < v_to AND seller_id = p_seller
       AND account_code IN ('SELLER_PAYABLE', 'SELLER_RESERVE', 'PLATFORM_FEE')
     GROUP BY seller_id
    ON CONFLICT (seller_id) DO UPDATE SET
        payable_won = b.payable_won + EXCLUDED.payable_won,
        reserve_won = b.reserve_won + EXCLUDED.reserve_won,
        fee_won = b.fee_won + EXCLUDED.fee_won;
    UPDATE settlement_balance_checkpoint_cursor SET entry_id = v_to, folded_at = now();
    COMMIT;
END $proc$;

-- Lock-wait sampler. pg_locks.waitstart (PG 14+) gives the exact duration of a
-- wait at sample time; pg_blocking_pids gives the holder, and probe_session
-- maps that pid back to writer / reader.
CREATE OR REPLACE PROCEDURE sample_waits(p_cell text, p_until timestamptz)
LANGUAGE plpgsql AS $proc$
BEGIN
    WHILE clock_timestamp() < p_until LOOP
        INSERT INTO wait_samples
            (cell, ts, waiter_pid, waiter_role, wait_ms, locktype, classid, objid,
             wait_event, waiter_state, blocker_pids, blocker_roles, waiter_query)
        SELECT p_cell, clock_timestamp(), l.pid, COALESCE(s.role, '?'),
               extract(epoch FROM (clock_timestamp() - l.waitstart)) * 1000,
               l.locktype, l.classid::bigint, l.objid::bigint,
               a.wait_event_type || ':' || a.wait_event, a.state,
               pg_blocking_pids(l.pid),
               (SELECT string_agg(bs.role || '#' || bs.pid, ',')
                  FROM probe_session bs WHERE bs.pid = ANY (pg_blocking_pids(l.pid))),
               left(a.query, 90)
          FROM pg_locks l
          LEFT JOIN pg_stat_activity a ON a.pid = l.pid
          LEFT JOIN probe_session s ON s.pid = l.pid
         WHERE NOT l.granted AND l.pid <> pg_backend_pid();
        COMMIT;
        PERFORM pg_sleep(0.1);
        COMMIT;
    END LOOP;
END $proc$;
