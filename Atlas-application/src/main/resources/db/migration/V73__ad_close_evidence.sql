-- ADR-0204: 광고 마감의 진행 상태와 최초 입력 명세. 기존 V65를 갱신하거나 일괄 채우지 않는다.
CREATE TABLE ad_close_day (
    campaign_id uuid NOT NULL REFERENCES ad_campaign (campaign_id),
    snapshot_date date NOT NULL,
    state varchar(20) NOT NULL CHECK (state IN ('PENDING','WAITING','REVIEW','LEGACY_REVIEW','SEALED')),
    generation bigint NOT NULL DEFAULT 0 CHECK (generation >= 0),
    attempts integer NOT NULL DEFAULT 0 CHECK (attempts BETWEEN 0 AND 5),
    first_due_at timestamptz NOT NULL,
    next_attempt_at timestamptz NOT NULL,
    last_reason varchar(48) NOT NULL,
    resumed_at timestamptz,
    resume_reason varchar(48),
    observed_at timestamptz,
    input_snapshot text,
    input_count integer CHECK (input_count >= 0),
    input_digest char(64),
    run_id uuid,
    sealed_at timestamptz,
    next_audit_at timestamptz,
    PRIMARY KEY (campaign_id, snapshot_date),
    CHECK ((state = 'SEALED') = (sealed_at IS NOT NULL)),
    CHECK (sealed_at IS NULL OR (observed_at IS NOT NULL AND input_snapshot IS NOT NULL
        AND input_count IS NOT NULL AND input_digest IS NOT NULL AND run_id IS NOT NULL AND next_audit_at IS NOT NULL))
);

CREATE INDEX ad_close_pending_idx ON ad_close_day (snapshot_date, campaign_id, next_attempt_at)
    WHERE state IN ('PENDING','WAITING');
CREATE INDEX ad_close_audit_idx ON ad_close_day (next_audit_at, snapshot_date, campaign_id)
    WHERE state = 'SEALED';

CREATE TABLE ad_close_fact (
    campaign_id uuid NOT NULL,
    snapshot_date date NOT NULL,
    event_id varchar(128) NOT NULL,
    kind varchar(16) NOT NULL CHECK (kind IN ('ORIGINAL','ITEM','ADJUSTMENT')),
    source_key varchar(300) NOT NULL,
    amount_micros bigint NOT NULL,
    PRIMARY KEY (campaign_id, snapshot_date, event_id, kind, source_key),
    FOREIGN KEY (campaign_id, snapshot_date) REFERENCES ad_conversion_daily_snapshot (campaign_id, snapshot_date)
);

CREATE TABLE ad_close_difference (
    campaign_id uuid NOT NULL,
    snapshot_date date NOT NULL,
    event_id varchar(128) NOT NULL,
    kind varchar(16) NOT NULL CHECK (kind IN ('ORIGINAL','ITEM','ADJUSTMENT')),
    source_key varchar(300) NOT NULL,
    difference_kind varchar(24) NOT NULL CHECK (difference_kind IN ('ADDED','REMOVED','AMOUNT','UNKNOWN_BASELINE')),
    source_version char(64) NOT NULL,
    previous_micros bigint,
    current_micros bigint,
    first_seen_at timestamptz NOT NULL,
    run_id uuid NOT NULL,
    PRIMARY KEY (campaign_id, snapshot_date, event_id, kind, source_key, difference_kind, source_version),
    FOREIGN KEY (campaign_id, snapshot_date) REFERENCES ad_close_day (campaign_id, snapshot_date)
);

CREATE FUNCTION ad_guard_close_evidence() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_TABLE_NAME = 'ad_close_day' AND TG_OP = 'UPDATE' THEN
        IF OLD.state NOT IN ('SEALED','LEGACY_REVIEW') THEN
            RETURN NEW;
        END IF;
        IF OLD.state = 'SEALED' AND (to_jsonb(NEW) - 'next_audit_at') = (to_jsonb(OLD) - 'next_audit_at') THEN
            RETURN NEW;
        END IF;
    END IF;
    IF TG_TABLE_NAME = 'ad_close_fact' AND TG_OP = 'INSERT' THEN
        -- 마감 트랜잭션이 진행 행을 잠근 상태에서만 사실을 추가한다. 확정 뒤 INSERT도 거부한다.
        PERFORM 1 FROM ad_close_day WHERE campaign_id = NEW.campaign_id AND snapshot_date = NEW.snapshot_date
            AND state IN ('PENDING','WAITING') FOR UPDATE;
        IF FOUND THEN
            RETURN NEW;
        END IF;
    END IF;
    RAISE EXCEPTION 'immutable ad close evidence';
END;
$$;

CREATE TRIGGER ad_close_day_immutable BEFORE UPDATE OR DELETE ON ad_close_day
    FOR EACH ROW EXECUTE FUNCTION ad_guard_close_evidence();
CREATE TRIGGER ad_close_fact_immutable BEFORE INSERT OR UPDATE OR DELETE ON ad_close_fact
    FOR EACH ROW EXECUTE FUNCTION ad_guard_close_evidence();
CREATE TRIGGER ad_close_difference_immutable BEFORE UPDATE OR DELETE ON ad_close_difference
    FOR EACH ROW EXECUTE FUNCTION ad_guard_close_evidence();
