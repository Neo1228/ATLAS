-- V42: Kafka consumer group의 중복 제거 inbox와 감사 이벤트 relay cursor (#1252, ADR-0169, EXP-191).
--
-- (1) event_inbox: 소비자(consumer)마다 처리한 이벤트 id를 기록해 같은 이벤트가 두 번 전달돼도 효과를 한 번만 낸다.
--     (consumer, event_id) 유일 제약이 중복 제거의 근거다. CLAIMED 는 처리 중이고, claimed_at 이 임대 기한을 넘기면 죽은
--     소비자의 행으로 보고 다른 소비자가 이어받는다. DONE 은 효과가 끝났다는 뜻이다.
--     행 삭제·보관 기간 DDL 은 넣지 않는다(ADR-0128 보류). 증가량과 정리 조건은 ADR-0169 재검토 조건에 둔다.
-- (2) domain_audit_event_relay_cursor: ADR-0102 가 예고한 감사 로그 소비 연결. ADR-0067 의 xmin 안전 cursor 와 같은 방식으로
--     (tx_id, event_id) 순서의 읽은 위치와 relay 임대를 둔다. domain_audit_event 는 추가 전용이라 relay 표시를 행에 쓸 수 없다.
CREATE TABLE event_inbox (
    consumer character varying(64) NOT NULL,
    event_id character varying(160) NOT NULL,
    status character varying(16) DEFAULT 'CLAIMED' NOT NULL,
    outcome character varying(32),
    claimed_by uuid NOT NULL,
    claimed_at timestamp with time zone DEFAULT clock_timestamp() NOT NULL,
    attempts integer DEFAULT 1 NOT NULL,
    done_at timestamp with time zone,
    CONSTRAINT event_inbox_pkey PRIMARY KEY (consumer, event_id),
    CONSTRAINT ck_event_inbox_status CHECK (status IN ('CLAIMED', 'DONE')),
    CONSTRAINT ck_event_inbox_done CHECK ((status = 'DONE') = (done_at IS NOT NULL))
);

CREATE TABLE domain_audit_event_relay_cursor (
    consumer_group character varying(64) NOT NULL,
    last_tx_id xid8 DEFAULT '0'::xid8 NOT NULL,
    last_event_id uuid DEFAULT '00000000-0000-0000-0000-000000000000' NOT NULL,
    lease_token uuid,
    lease_until timestamp with time zone,
    updated_at timestamp with time zone DEFAULT clock_timestamp() NOT NULL,
    CONSTRAINT domain_audit_event_relay_cursor_pkey PRIMARY KEY (consumer_group)
);
