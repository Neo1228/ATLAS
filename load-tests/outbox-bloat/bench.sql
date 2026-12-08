-- EXP-147 outbox bloat harness: seed and per-transaction SQL.
--
-- Functions copy the production SQL in AccountNotificationRepository, PaymentRecoveryRepository,
-- JdbcPayoutDispatchRepository and ReservationEventRepository. The harness calls them through pgbench so a
-- transaction is one app-like unit (enqueue + claim + complete/reschedule). Table definitions come from
-- the real migrations (V1, V8, V9, V11); no benchmark-only columns or indexes are added.

\set ON_ERROR_STOP on

-- Notification accounts. account_id is deterministic md5(seq)::uuid so pgbench can compute it without a lookup.
INSERT INTO user_account (account_id, email, password_hash, status, email_verified_at)
SELECT md5(g::text)::uuid, 'bench-' || g || '@example.test', 'x', 'ACTIVE', now()
FROM generate_series(1, 200000) AS g
ON CONFLICT (account_id) DO NOTHING;

-- One seller is enough: payout FK needs settlement_payout, which needs seller.
INSERT INTO seller (seller_id) VALUES ('00000000-0000-0000-0000-000000000001')
ON CONFLICT DO NOTHING;

-- settlement_payout has a unique index on (seller_id, period_start, period_end) for non-failed states.
-- Each benchmark payout gets its own 1-second period so the real constraint stays in force.
DROP SEQUENCE IF EXISTS bench_payout_period_seq;
CREATE SEQUENCE bench_payout_period_seq;

-- Relay cursor starts below every event. Same shape as ReservationEventRepository.claimLease seed.
INSERT INTO order_inventory_event_cursor (consumer_group, last_tx_id, last_event_seq, updated_at)
VALUES ('bench-relay', CAST('0' AS xid8), 0, clock_timestamp())
ON CONFLICT (consumer_group) DO NOTHING;

CREATE OR REPLACE FUNCTION bench_notif_cycle(p_account uuid, p_purpose text, p_reschedule boolean)
RETURNS void
LANGUAGE plpgsql
AS $$
DECLARE
    c_account uuid;
    c_purpose text;
    c_lease uuid;
BEGIN
    -- AccountNotificationRepository.enqueue
    INSERT INTO account_notification_outbox (account_id, purpose, requested_at, available_at)
    VALUES (p_account, p_purpose, now(), now() - interval '1 millisecond')
    ON CONFLICT (account_id, purpose) DO UPDATE
    SET status = 'PENDING', attempts = 0, requested_at = EXCLUDED.requested_at,
        available_at = EXCLUDED.available_at, lease_owner = NULL, last_failure = NULL;

    -- AccountNotificationRepository.claimNext (lease 30 s)
    WITH next AS (
        SELECT account_id, purpose FROM account_notification_outbox
        WHERE status = 'PENDING' AND available_at <= now()
        ORDER BY available_at
        LIMIT 1
        FOR UPDATE SKIP LOCKED
    )
    UPDATE account_notification_outbox outbox
    SET lease_owner = gen_random_uuid(), available_at = now() + interval '30 seconds',
        attempts = outbox.attempts + 1
    FROM next
    WHERE outbox.account_id = next.account_id AND outbox.purpose = next.purpose
    RETURNING outbox.account_id, outbox.purpose, outbox.lease_owner
    INTO c_account, c_purpose, c_lease;

    IF c_lease IS NULL THEN
        RETURN;
    END IF;

    IF p_reschedule THEN
        -- AccountNotificationRepository.reschedule (5 s backoff)
        UPDATE account_notification_outbox
        SET available_at = now() + interval '5 seconds', last_failure = 'bench',
            lease_owner = NULL
        WHERE account_id = c_account AND purpose = c_purpose AND lease_owner = c_lease;
    ELSE
        -- AccountNotificationRepository.complete
        DELETE FROM account_notification_outbox
        WHERE account_id = c_account AND purpose = c_purpose AND lease_owner = c_lease;
    END IF;
END;
$$;

CREATE OR REPLACE FUNCTION bench_recovery_cycle()
RETURNS void
LANGUAGE plpgsql
AS $$
DECLARE
    v_attempt uuid := gen_random_uuid();
    v_job uuid;
    v_operation uuid;
    v_lease uuid := gen_random_uuid();
BEGIN
    -- Owner transaction writes the attempt and the recovery job together (ADR-0046).
    INSERT INTO payment_attempt (order_id, attempt_id, state, payment_phase, authorization_active)
    VALUES (gen_random_uuid(), v_attempt, 'AUTHORIZED', 'AUTHORIZATION', true);

    -- PaymentRecoveryRepository.enqueueAttempt
    INSERT INTO payment_recovery_job (
        recovery_job_id, payment_attempt_id, operation_type, status,
        available_at, first_enqueued_at, retry_window_started_at, updated_at
    )
    VALUES (gen_random_uuid(), v_attempt, 'PAYMENT_ATTEMPT', 'PENDING',
        now() - interval '1 millisecond', now(), now(), now())
    ON CONFLICT (payment_attempt_id) DO NOTHING;

    -- PaymentRecoveryRepository.claimDue (limit 1, 30 s lease)
    WITH candidates AS (
        SELECT recovery_job_id
        FROM payment_recovery_job
        WHERE status = 'PENDING'
          AND available_at <= now()
          AND (lease_until IS NULL OR lease_until <= now())
        ORDER BY available_at, first_enqueued_at, recovery_job_id
        LIMIT 1
        FOR UPDATE SKIP LOCKED
    )
    UPDATE payment_recovery_job AS job
    SET lease_token = v_lease,
        lease_until = now() + interval '30 seconds',
        attempt_count = job.attempt_count + 1,
        abandoned_claim_count = job.abandoned_claim_count
            + CASE WHEN job.lease_token IS NULL THEN 0 ELSE 1 END,
        last_attempt_at = now(),
        updated_at = now()
    FROM candidates
    WHERE job.recovery_job_id = candidates.recovery_job_id
    RETURNING job.recovery_job_id, job.payment_attempt_id
    INTO v_job, v_operation;

    IF v_job IS NULL THEN
        RETURN;
    END IF;

    -- PaymentRecoveryRepository.markForApplication
    UPDATE payment_recovery_job
    SET work_stage = 'APPLY', status = 'PENDING', attempt_count = 0,
        retry_window_started_at = now(), available_at = now(),
        lease_token = CASE
            WHEN status = 'PENDING' AND lease_until > now() THEN lease_token ELSE NULL END,
        lease_until = CASE
            WHEN status = 'PENDING' AND lease_until > now() THEN lease_until ELSE NULL END,
        last_error_code = NULL, updated_at = now()
    WHERE payment_attempt_id = v_operation AND status <> 'COMPLETED';

    -- PaymentRecoveryRepository.markApplied; completed rows stay (no DELETE path).
    UPDATE payment_recovery_job
    SET status = 'COMPLETED', lease_token = NULL, lease_until = NULL,
        last_error_code = NULL, updated_at = now()
    WHERE payment_attempt_id = v_operation AND work_stage = 'APPLY';
END;
$$;

CREATE OR REPLACE FUNCTION bench_payout_cycle()
RETURNS void
LANGUAGE plpgsql
AS $$
DECLARE
    v_payout uuid := gen_random_uuid();
    v_batch text := gen_random_uuid()::text;
    v_item text := gen_random_uuid()::text;
    v_job record;
    v_period timestamptz;
BEGIN
    v_period := '2000-01-01 00:00:00+00'::timestamptz
        + (nextval('bench_payout_period_seq') * 2) * interval '1 second';

    -- Settlement payout row and its dispatch outbox row are written together (ADR-0057).
    INSERT INTO settlement_payout (
        payout_id, seller_id, period_start, period_end, amount_won, state,
        idempotency_key, requested_at, updated_at
    )
    VALUES (v_payout, '00000000-0000-0000-0000-000000000001',
        v_period, v_period + interval '1 second', 10000, 'DISPATCHING', v_batch, now(), now());

    -- JdbcPayoutDispatchRepository.insert
    INSERT INTO settlement_payout_dispatch_outbox (
        payout_id, profile_version, recipient_email_ciphertext, recipient_country_code,
        payout_currency, requested_amount_won, provider_amount_minor, fx_rate_won_per_usd,
        fx_source, fx_as_of_date, provider_debit_book_value_won,
        payout_fx_rounding_expense_won, sender_batch_id, sender_item_id,
        paypal_request_id, request_payload_sha256, status, available_at,
        first_enqueued_at, created_at, updated_at
    )
    VALUES (v_payout, 1, 'bench', 'US', 'USD', 10000, 10, 1000, 'bench', current_date,
        10000, 0, v_batch, v_item, gen_random_uuid()::text, repeat('a', 64), 'PENDING',
        now() - interval '1 millisecond', now(), now(), now());

    -- JdbcPayoutDispatchRepository.claim (limit 1, 30 s lease)
    WITH candidates AS (
        SELECT o.payout_id
        FROM settlement_payout_dispatch_outbox o
        WHERE ((o.status IN ('PENDING', 'WAITING_PROVIDER') AND o.available_at <= now())
            OR (o.status = 'LEASED' AND o.lease_until <= now()))
        ORDER BY o.available_at, o.first_enqueued_at, o.payout_id
        LIMIT 1
        FOR UPDATE OF o SKIP LOCKED
    ), claimed AS (
        UPDATE settlement_payout_dispatch_outbox o
        SET status = 'LEASED', lease_token = gen_random_uuid(),
            lease_until = now() + interval '30 seconds',
            attempt_count = o.attempt_count + 1,
            last_attempt_at = now(), updated_at = now()
        FROM candidates c
        WHERE o.payout_id = c.payout_id
        RETURNING o.payout_id, o.lease_token
    )
    SELECT payout_id, lease_token INTO v_job FROM claimed;

    IF v_job.payout_id IS NULL THEN
        RETURN;
    END IF;

    -- JdbcPayoutDispatchRepository.transition(COMPLETED); completed rows stay (no DELETE path).
    UPDATE settlement_payout_dispatch_outbox
    SET status = 'COMPLETED', last_error_code = NULL, lease_token = NULL,
        lease_until = NULL, updated_at = now()
    WHERE payout_id = v_job.payout_id AND status = 'LEASED'
      AND lease_token = v_job.lease_token;
END;
$$;

-- order_inventory_event append path. The V1 trigger normally fills this table from reservation
-- transitions; here the log INSERT is exercised directly (EXP-113 already measured trigger cost).
CREATE OR REPLACE FUNCTION bench_event_insert(p_rollback boolean DEFAULT false)
RETURNS void
LANGUAGE plpgsql
AS $$
BEGIN
    IF p_rollback THEN
        BEGIN
            INSERT INTO order_inventory_event (
                workflow_id, order_id, aggregate_version, event_type
            )
            VALUES (gen_random_uuid(), gen_random_uuid(), 1, 'BENCH_ROLLBACK');
            RAISE EXCEPTION 'bench rollback';
        EXCEPTION WHEN OTHERS THEN
            NULL;
        END;
    ELSE
        INSERT INTO order_inventory_event (
            workflow_id, order_id, aggregate_version, event_type
        )
        VALUES (gen_random_uuid(), gen_random_uuid(), 1, 'BENCH_APPEND');
    END IF;
END;
$$;

-- domain_audit_event append path. Trigger cost was measured in EXP-113 H21; this exercises the log
-- table shape, its three secondary indexes and the append-only guards.
CREATE OR REPLACE FUNCTION bench_audit_insert(p_rollback boolean DEFAULT false)
RETURNS void
LANGUAGE plpgsql
AS $$
DECLARE
    v_payload jsonb := jsonb_build_object(
        'bench', true, 'reason_code', 'BENCH', 'target', gen_random_uuid()::text,
        'fields', jsonb_build_array('status', 'amount', 'operator'));
BEGIN
    IF p_rollback THEN
        BEGIN
            INSERT INTO domain_audit_event (
                occurred_at, source_table, source_id, event_type, aggregate_type,
                aggregate_id, actor, payload
            )
            VALUES (now(), 'bench_rollback', gen_random_uuid()::text, 'BENCH_ROLLBACK',
                'bench', gen_random_uuid()::text, 'bench', v_payload);
            RAISE EXCEPTION 'bench rollback';
        EXCEPTION WHEN OTHERS THEN
            NULL;
        END;
    ELSE
        INSERT INTO domain_audit_event (
            occurred_at, source_table, source_id, event_type, aggregate_type,
            aggregate_id, actor, payload
        )
        VALUES (now(), 'bench', gen_random_uuid()::text, 'BENCH_APPEND',
            'bench', gen_random_uuid()::text, 'bench', v_payload);
    END IF;
END;
$$;

-- ADR-0067 relay consumer: short read of up to 500 events below the xmin horizon, then cursor advance.
CREATE OR REPLACE FUNCTION bench_relay_tick()
RETURNS bigint
LANGUAGE plpgsql
AS $$
DECLARE
    v_tx xid8;
    v_seq bigint;
BEGIN
    WITH batch AS (
        SELECT e.tx_id, e.event_seq
        FROM order_inventory_event e
        WHERE e.tx_id < pg_snapshot_xmin(pg_current_snapshot())
          AND (e.tx_id, e.event_seq) > (
              SELECT last_tx_id, last_event_seq
              FROM order_inventory_event_cursor
              WHERE consumer_group = 'bench-relay')
        ORDER BY e.tx_id, e.event_seq
        LIMIT 500
    ), last AS (
        SELECT tx_id, event_seq FROM batch ORDER BY tx_id DESC, event_seq DESC LIMIT 1
    )
    SELECT tx_id, event_seq INTO v_tx, v_seq FROM last;

    IF v_seq IS NULL THEN
        RETURN 0;
    END IF;

    INSERT INTO order_inventory_event_cursor (consumer_group, last_tx_id, last_event_seq, updated_at)
    VALUES ('bench-relay', v_tx, v_seq, clock_timestamp())
    ON CONFLICT (consumer_group) DO UPDATE
    SET last_tx_id = EXCLUDED.last_tx_id,
        last_event_seq = EXCLUDED.last_event_seq,
        updated_at = EXCLUDED.updated_at
    WHERE (order_inventory_event_cursor.last_tx_id, order_inventory_event_cursor.last_event_seq)
        < (EXCLUDED.last_tx_id, EXCLUDED.last_event_seq);

    RETURN 1;
END;
$$;

-- Claim-only probes. They take the same lease as production claimNext; the row stays PENDING and
-- becomes claimable again when the 30 s lease expires, so a probe adds claim latency samples without
-- deleting or completing rows.
CREATE OR REPLACE FUNCTION bench_notif_claim_probe()
RETURNS uuid
LANGUAGE plpgsql
AS $$
DECLARE
    c_lease uuid;
BEGIN
    WITH next AS (
        SELECT account_id, purpose FROM account_notification_outbox
        WHERE status = 'PENDING' AND available_at <= now()
        ORDER BY available_at
        LIMIT 1
        FOR UPDATE SKIP LOCKED
    )
    UPDATE account_notification_outbox outbox
    SET lease_owner = gen_random_uuid(), available_at = now() + interval '30 seconds',
        attempts = outbox.attempts + 1
    FROM next
    WHERE outbox.account_id = next.account_id AND outbox.purpose = next.purpose
    RETURNING outbox.lease_owner INTO c_lease;
    RETURN c_lease;
END;
$$;

CREATE OR REPLACE FUNCTION bench_recovery_claim_probe()
RETURNS uuid
LANGUAGE plpgsql
AS $$
DECLARE
    v_lease uuid := gen_random_uuid();
BEGIN
    WITH candidates AS (
        SELECT recovery_job_id
        FROM payment_recovery_job
        WHERE status = 'PENDING'
          AND available_at <= now()
          AND (lease_until IS NULL OR lease_until <= now())
        ORDER BY available_at, first_enqueued_at, recovery_job_id
        LIMIT 1
        FOR UPDATE SKIP LOCKED
    )
    UPDATE payment_recovery_job AS job
    SET lease_token = v_lease,
        lease_until = now() + interval '30 seconds',
        attempt_count = job.attempt_count + 1,
        abandoned_claim_count = job.abandoned_claim_count
            + CASE WHEN job.lease_token IS NULL THEN 0 ELSE 1 END,
        last_attempt_at = now(), updated_at = now()
    FROM candidates
    WHERE job.recovery_job_id = candidates.recovery_job_id;
    RETURN v_lease;
END;
$$;

CREATE OR REPLACE FUNCTION bench_payout_claim_probe()
RETURNS uuid
LANGUAGE plpgsql
AS $$
DECLARE
    v_lease uuid;
BEGIN
    WITH candidates AS (
        SELECT o.payout_id
        FROM settlement_payout_dispatch_outbox o
        WHERE ((o.status IN ('PENDING', 'WAITING_PROVIDER') AND o.available_at <= now())
            OR (o.status = 'LEASED' AND o.lease_until <= now()))
        ORDER BY o.available_at, o.first_enqueued_at, o.payout_id
        LIMIT 1
        FOR UPDATE OF o SKIP LOCKED
    )
    UPDATE settlement_payout_dispatch_outbox o
    SET status = 'LEASED', lease_token = gen_random_uuid(),
        lease_until = now() + interval '30 seconds',
        attempt_count = o.attempt_count + 1,
        last_attempt_at = now(), updated_at = now()
    FROM candidates c
    WHERE o.payout_id = c.payout_id
    RETURNING o.lease_token INTO v_lease;
    RETURN v_lease;
END;
$$;
