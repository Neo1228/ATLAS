-- EXP-189, ADR-0167: 정산 조회 투영 전용 DB(order/settlement DB 와 분리). 원장 항목 이벤트를 소비해 만든 파생 데이터라
-- 원장에서 언제든 다시 만들 수 있다. 원본(settlement DB)을 직접 읽지 않고 이 DB 의 표만 읽고 쓴다.
--
-- settlement_projection_entry     항목 1건 = 1행. ledger_entry_id 유일 제약이 중복 전달을 막는다(원천 id 가 곧 중복 제거 키).
--                                 (tx_id, event_seq)는 원본 이벤트 로그의 순서 키라 대사 구간 비교에 쓴다.
-- settlement_projection_daily     (판매자, 날짜, 계정, 차대) 합계. 정산서 기간 조회용.
-- settlement_projection_seller    판매자별 잔액 3종과 적용한 마지막 event_seq(순서 역전이 와도 줄지 않는 워터마크).
-- settlement_projection_drift     대사 구간 값이 원본과 다른 구간만 남긴다(일치 구간은 counter 로만 센다).

CREATE TABLE settlement_projection_entry (
    ledger_entry_id uuid PRIMARY KEY,
    seller_id uuid NOT NULL,
    account_code character varying(32) NOT NULL,
    entry_side character varying(6) NOT NULL,
    amount_won bigint NOT NULL,
    recorded_at timestamp with time zone NOT NULL,
    tx_id bigint NOT NULL,
    event_seq bigint NOT NULL,
    projected_at timestamp with time zone DEFAULT clock_timestamp() NOT NULL,
    CONSTRAINT settlement_projection_entry_amount_positive CHECK (amount_won > 0),
    CONSTRAINT settlement_projection_entry_side CHECK (entry_side IN ('DEBIT', 'CREDIT'))
);

CREATE INDEX settlement_projection_entry_seller_seq_idx
    ON settlement_projection_entry (seller_id, tx_id, event_seq);

CREATE TABLE settlement_projection_daily (
    seller_id uuid NOT NULL,
    day date NOT NULL,
    account_code character varying(32) NOT NULL,
    entry_side character varying(6) NOT NULL,
    amount_won bigint NOT NULL,
    entry_count bigint NOT NULL,
    last_event_seq bigint NOT NULL,
    PRIMARY KEY (seller_id, day, account_code, entry_side)
);

CREATE TABLE settlement_projection_seller (
    seller_id uuid PRIMARY KEY,
    payable_won bigint NOT NULL,
    reserve_won bigint NOT NULL,
    fee_won bigint NOT NULL,
    last_event_seq bigint NOT NULL,
    last_recorded_at timestamp with time zone NOT NULL
);

CREATE TABLE settlement_projection_drift (
    drift_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    seller_id uuid NOT NULL,
    from_tx_id bigint NOT NULL,
    from_event_seq bigint NOT NULL,
    to_tx_id bigint NOT NULL,
    to_event_seq bigint NOT NULL,
    source_count bigint NOT NULL,
    source_signed_won bigint NOT NULL,
    source_hash bigint NOT NULL,
    projected_count bigint NOT NULL,
    projected_signed_won bigint NOT NULL,
    projected_hash bigint NOT NULL,
    detected_at timestamp with time zone DEFAULT clock_timestamp() NOT NULL
);
