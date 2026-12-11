-- 시나리오 C(EXP-191) 부하 생성기. 앱 코드가 쓰는 두 입구를 같은 SQL 로 채운다.
--  - account_notification_outbox: AccountNotificationRepository.enqueue 와 같은 INSERT ... ON CONFLICT
--  - domain_audit_event: 운영자 조치 트리거가 쓰는 것과 같은 행(직접 INSERT 는 추가 전용 가드가 허용한다)
-- ev_account 는 이 실험 전용 보조 표다(migration 아님). 요청 시각을 남겨 메일 도착 시각과 빼서 전달 지연을 계산한다.
CREATE TABLE IF NOT EXISTS ev_account (
    seq bigint PRIMARY KEY,
    account_id uuid NOT NULL,
    email text NOT NULL,
    requested_at timestamptz
);
CREATE TABLE IF NOT EXISTS ev_run (
    run_id bigserial PRIMARY KEY,
    started_at timestamptz NOT NULL,
    ended_at timestamptz,
    notifications integer NOT NULL DEFAULT 0,
    audits integer NOT NULL DEFAULT 0
);

CREATE OR REPLACE PROCEDURE ev_seed(accounts integer)
LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO user_account (email, password_hash)
    SELECT 'ev-' || g || '@load.test', 'x' FROM generate_series(1, accounts) g
    ON CONFLICT DO NOTHING;
    INSERT INTO ev_account (seq, account_id, email)
    SELECT row_number() OVER (ORDER BY email), account_id, email FROM user_account WHERE email LIKE 'ev-%@load.test'
    ON CONFLICT DO NOTHING;
END $$;

-- 100 ms 마다 한 묶음을 커밋한다. notification_rate 건/s 알림 + audit_rate 건/s 감사를 seconds 동안. 계정은 first_seq 부터
-- 순서대로 쓴다(한 run 안에서 같은 계정을 두 번 쓰지 않아야 메일 중복을 계정별로 센다).
CREATE OR REPLACE PROCEDURE ev_load(notification_rate integer, audit_rate integer, seconds integer, first_seq bigint)
LANGUAGE plpgsql AS $$
DECLARE
    tick integer;
    started timestamptz := clock_timestamp();
    ts timestamptz;
    notif_per_tick integer := notification_rate / 10;
    audit_per_tick integer := audit_rate / 10;
    next_seq bigint := first_seq;
    notif_total integer := 0;
    audit_total integer := 0;
    run bigint;
BEGIN
    INSERT INTO ev_run (started_at) VALUES (started) RETURNING run_id INTO run;
    FOR tick IN 1..seconds * 10 LOOP
        ts := clock_timestamp();
        IF notif_per_tick > 0 THEN
            WITH chosen AS (
                UPDATE ev_account SET requested_at = ts
                WHERE seq >= next_seq AND seq < next_seq + notif_per_tick
                RETURNING account_id
            )
            INSERT INTO account_notification_outbox (account_id, purpose, requested_at, available_at)
            SELECT account_id, 'EMAIL_VERIFICATION', ts, ts FROM chosen
            ON CONFLICT (account_id, purpose) DO UPDATE
            SET status = 'PENDING', attempts = 0, requested_at = EXCLUDED.requested_at,
                available_at = EXCLUDED.available_at, lease_owner = NULL, last_failure = NULL;
            next_seq := next_seq + notif_per_tick;
            notif_total := notif_total + notif_per_tick;
        END IF;
        IF audit_per_tick > 0 THEN
            INSERT INTO domain_audit_event (occurred_at, source_table, source_id, event_type, aggregate_type,
                                            aggregate_id, actor, payload)
            SELECT ts, 'ev_load', run || ':' || tick || ':' || g, 'LOAD_EVENT', 'load',
                   'agg-' || ((tick * 7 + g) % 100), 'loadgen', '{}'::jsonb
            FROM generate_series(1, audit_per_tick) g;
            audit_total := audit_total + audit_per_tick;
        END IF;
        UPDATE ev_run SET notifications = notif_total, audits = audit_total, ended_at = clock_timestamp()
        WHERE run_id = run;
        COMMIT;
        PERFORM pg_sleep(greatest(0, extract(epoch FROM started + tick * interval '100 ms' - clock_timestamp())));
    END LOOP;
END $$;
