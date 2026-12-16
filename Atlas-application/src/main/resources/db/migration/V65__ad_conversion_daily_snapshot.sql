-- 일별 광고 전환 스냅숏. /stats가 과거 UTC 날짜의 전환 가치와 건수를 라이브 재계산 대신
-- 고정 스냅숏으로 읽게 한다. 캠페인·UTC 날짜당 첫 캡처 한 행만 남고 이후 갱신·삭제는 거부한다.
CREATE TABLE ad_conversion_daily_snapshot (
    campaign_id uuid NOT NULL REFERENCES ad_campaign (campaign_id),
    snapshot_date date NOT NULL,
    original_value_micros bigint NOT NULL,
    adjustment_value_micros bigint NOT NULL,
    net_value_micros bigint NOT NULL,
    conversion_count bigint NOT NULL CHECK (conversion_count >= 0),
    captured_at timestamptz NOT NULL,
    CONSTRAINT ad_conversion_daily_snapshot_pk PRIMARY KEY (campaign_id, snapshot_date),
    CONSTRAINT ad_conversion_daily_snapshot_net_check CHECK (
        net_value_micros = original_value_micros + adjustment_value_micros)
);

CREATE FUNCTION ad_reject_conversion_daily_snapshot_mutation() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'ad_conversion_daily_snapshot is immutable';
END;
$$;

CREATE TRIGGER ad_conversion_daily_snapshot_immutable
    BEFORE UPDATE OR DELETE ON ad_conversion_daily_snapshot
    FOR EACH ROW EXECUTE FUNCTION ad_reject_conversion_daily_snapshot_mutation();
