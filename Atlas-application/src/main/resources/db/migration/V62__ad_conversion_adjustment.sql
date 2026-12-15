-- ADR-0183: 광고 전환을 불변 원장으로 두고 환불·분쟁 보정을 별도 전표로 쌓는다.

-- 전환 시점에 일치한 주문 항목별 금액 스냅숏. 공개 API 합산과 reconciliation 합계가 같은 기준을 쓰게 한다.
CREATE TABLE ad_conversion_item (
    conversion_event_id varchar(128) NOT NULL REFERENCES ad_event (event_id),
    order_item_id uuid NOT NULL,
    value_micros bigint NOT NULL,
    CONSTRAINT ad_conversion_item_pk PRIMARY KEY (conversion_event_id, order_item_id),
    CONSTRAINT ad_conversion_item_value_positive CHECK (value_micros > 0)
);

CREATE TABLE ad_conversion_adjustment (
    adjustment_id uuid PRIMARY KEY DEFAULT uuidv7(),
    conversion_event_id varchar(128) NOT NULL REFERENCES ad_event (event_id),
    bid_id uuid NOT NULL REFERENCES ad_bid_reservation (bid_id),
    adjustment_type varchar(16) NOT NULL,
    reason varchar(32) NOT NULL,
    delta_value_micros bigint NOT NULL,
    adjustment_key varchar(256) NOT NULL,
    source_type varchar(32) NOT NULL,
    source_id varchar(256) NOT NULL,
    occurred_at timestamptz NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    CONSTRAINT ad_conversion_adjustment_type_check CHECK (adjustment_type IN ('RETRACT', 'RESTATE')),
    CONSTRAINT ad_conversion_adjustment_reason_check CHECK (reason IN ('REFUND', 'DISPUTE', 'CANCELLATION')),
    CONSTRAINT ad_conversion_adjustment_sign_check CHECK (
        (adjustment_type = 'RETRACT' AND delta_value_micros < 0)
        OR (adjustment_type = 'RESTATE' AND delta_value_micros > 0)),
    CONSTRAINT ad_conversion_adjustment_key_unique UNIQUE (adjustment_key),
    CONSTRAINT ad_conversion_adjustment_source_unique UNIQUE (conversion_event_id, source_type, source_id)
);

CREATE INDEX ad_conversion_adjustment_bid_idx ON ad_conversion_adjustment (bid_id);
CREATE INDEX ad_conversion_adjustment_event_idx ON ad_conversion_adjustment (conversion_event_id);

-- 원 전환은 입찰당 하나만 허용하고, 값·주문·시각을 UPDATE/DELETE로 바꾸지 못하게 DB에서 고정한다.
-- migration-lint: allow create-index -- 기존 ad_event 표에 전환 불변 유일 인덱스를 새로 추가한다. 운영 배포에서는 CONCURRENTLY 선생성 가능.
CREATE UNIQUE INDEX ad_event_one_conversion_per_bid_idx
    ON ad_event (bid_id)
    WHERE event_type = 'CONVERSION';

CREATE FUNCTION ad_reject_conversion_mutation() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        IF OLD.event_type = 'CONVERSION' THEN
            RAISE EXCEPTION 'ad_event conversion is immutable';
        END IF;
        RETURN OLD;
    END IF;
    IF OLD.event_type = 'CONVERSION' THEN
        RAISE EXCEPTION 'ad_event conversion is immutable';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER ad_event_conversion_immutable
    BEFORE UPDATE OR DELETE ON ad_event
    FOR EACH ROW EXECUTE FUNCTION ad_reject_conversion_mutation();
