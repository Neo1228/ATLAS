-- EXP-189, ADR-0167: 원장 항목 삽입을 별도 JVM·별도 DB의 정산 조회 투영으로 보내는 outbox(이벤트 로그).
--
-- 1. settlement_entry_event: 항목 삽입과 같은 트랜잭션에서 (tx_id, 항목 id, 판매자 id)만 기록한다. 금액·계정 같은
--    사실은 추가 전용 원장(V7)이 이미 가지고 있어 relay가 읽을 때 항목 표와 join 한다(사실의 사본 없음, SSOT).
--    읽기 규칙은 ADR-0067의 xmin 안전 이벤트 로그와 같다(tx_id < pg_snapshot_xmin, (tx_id, event_seq) 순).
-- 2. settlement_entry_event_cursor: relay 소비자 그룹별 cursor, relay lease, 대사 checksum 구간의 끝, coverage audit 의 끝.
-- 3. 트리거는 만들되 꺼 둔다(DISABLE). 켜기 전에는 쓰기 경로 비용 0, 행 증가 0이다(ADR-0128: 보관·삭제 DDL 보류 중이라
--    소비자가 없는 이벤트 로그가 자라지 않게 한다). 켜는 절차와 기존 항목 backfill 은 docs/operations-guide.md 의
--    "정산 조회 투영" 절과 load-tests/event-platform/a-settlement-projection/README.md 이다.
--
-- seller_id 가 NULL 인 항목(판매자에 귀속되지 않는 플랫폼 계정 항목)은 판매자 투영 대상이 아니라 이벤트를 만들지 않는다.
-- 롤백: scripts/db/rollback/V41__undo_settlement_entry_event_outbox.sql.

CREATE TABLE settlement_entry_event (
    event_seq bigint GENERATED ALWAYS AS IDENTITY NOT NULL,
    tx_id xid8 DEFAULT pg_current_xact_id() NOT NULL,
    ledger_entry_id uuid NOT NULL,
    seller_id uuid NOT NULL,
    occurred_at timestamp with time zone DEFAULT clock_timestamp() NOT NULL,
    CONSTRAINT settlement_entry_event_pkey PRIMARY KEY (tx_id, event_seq)
);

-- 항목 하나에 이벤트 하나. 같은 항목의 두 번째 이벤트를 DB 가 막고, 이벤트 없는 항목을 찾는 대조(coverage audit)가 이 인덱스로
-- 항목마다 한 번 탐색한다.
CREATE UNIQUE INDEX settlement_entry_event_entry_once ON settlement_entry_event (ledger_entry_id);

CREATE TABLE settlement_entry_event_cursor (
    consumer_group character varying(64) NOT NULL,
    last_tx_id xid8 NOT NULL,
    last_event_seq bigint NOT NULL,
    checksum_tx_id xid8 NOT NULL DEFAULT '0'::xid8,
    checksum_event_seq bigint NOT NULL DEFAULT 0,
    checksum_at timestamp with time zone NOT NULL DEFAULT clock_timestamp(),
    audit_entry_id uuid NOT NULL DEFAULT '00000000-0000-0000-0000-000000000000',
    lease_token uuid,
    lease_until timestamp with time zone,
    updated_at timestamp with time zone DEFAULT clock_timestamp() NOT NULL,
    CONSTRAINT settlement_entry_event_cursor_pkey PRIMARY KEY (consumer_group)
);

-- 이벤트 로그는 추가 전용이다(V7 원장, V11 order_inventory_event 와 같은 규칙. 보관·삭제는 ADR-0128 이 보류 중).
-- 거부 함수는 V7(reject_settlement_ledger_mutation)·V11(reject_append_only_mutation) 것을 빌리지 않고 이 이력 전용으로 둔다.
-- 빌리면 V7·V11 롤백 스크립트의 DROP FUNCTION 이 이 표의 트리거 의존성 때문에 실패해 앞선 버전 롤백이 막힌다.
CREATE FUNCTION reject_settlement_entry_event_mutation() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    RAISE EXCEPTION 'settlement_entry_event_is_append-only';
END;
$$;

CREATE TRIGGER settlement_entry_event_append_only BEFORE DELETE OR UPDATE ON settlement_entry_event
    FOR EACH ROW EXECUTE FUNCTION reject_settlement_entry_event_mutation();
CREATE TRIGGER settlement_entry_event_no_truncate BEFORE TRUNCATE ON settlement_entry_event
    FOR EACH STATEMENT EXECUTE FUNCTION reject_settlement_entry_event_mutation();

CREATE FUNCTION record_settlement_entry_event() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    INSERT INTO settlement_entry_event (ledger_entry_id, seller_id) VALUES (NEW.entry_id, NEW.seller_id);
    RETURN NULL;
END;
$$;

CREATE TRIGGER settlement_entry_event_capture AFTER INSERT ON settlement_entry
    FOR EACH ROW WHEN (NEW.seller_id IS NOT NULL) EXECUTE FUNCTION record_settlement_entry_event();
ALTER TABLE settlement_entry DISABLE TRIGGER settlement_entry_event_capture;
