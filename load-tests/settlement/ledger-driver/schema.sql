-- EXP-115 재작성 구동기의 스키마. 측정에 쓰는 표·함수·트리거만 만든다.
-- 컬럼·제약·트리거 정의는 저장소 마이그레이션에서 그대로 옮겼다.
--   settlement_journal, settlement_entry        : V1__baseline.sql
--   추가 전용·분개 균형 트리거                  : V7__settlement_ledger_append_only_and_balance_guard.sql
--   마감 표 2개, 커서, entry_id 기본값 함수     : V10__seller_ledger_history_bounded_reads.sql
-- 측정 대상이 아닌 표(settlement_seller_allocation, settlement_payout 등)는 만들지 않는다.
-- 인덱스와 기본 키는 시드 뒤에 indexes.sql에서 만든다(적재 시간을 줄이려는 것뿐, 최종 상태는 같다).
\set ON_ERROR_STOP on
SET client_min_messages = warning;

CREATE TABLE settlement_journal (
    journal_id uuid DEFAULT uuidv7() NOT NULL,
    source_order_id uuid,
    source_attempt_id uuid,
    seller_id uuid,
    currency character(3) DEFAULT 'KRW'::bpchar NOT NULL,
    gross_amount_won bigint NOT NULL,
    recorded_at timestamp with time zone NOT NULL,
    source_refund_id uuid,
    checkout_id uuid,
    fee_amount_won bigint DEFAULT 0 NOT NULL,
    reserve_amount_won bigint DEFAULT 0 NOT NULL,
    fee_rate_bps integer DEFAULT 0 NOT NULL,
    reserve_rate_bps integer DEFAULT 0 NOT NULL,
    source_payout_id uuid,
    CONSTRAINT settlement_journal_amount_positive CHECK ((gross_amount_won > 0)),
    CONSTRAINT settlement_journal_fee_nonnegative CHECK ((fee_amount_won >= 0)),
    CONSTRAINT settlement_journal_krw_only CHECK ((currency = 'KRW'::bpchar)),
    CONSTRAINT settlement_journal_owner_xor CHECK ((((source_order_id IS NOT NULL) AND (checkout_id IS NULL) AND (source_refund_id IS NULL) AND (source_attempt_id IS NOT NULL) AND (source_payout_id IS NULL)) OR ((source_order_id IS NULL) AND (checkout_id IS NOT NULL) AND (source_refund_id IS NULL) AND (source_attempt_id IS NOT NULL) AND (source_payout_id IS NULL)) OR ((source_order_id IS NOT NULL) AND (checkout_id IS NULL) AND (source_refund_id IS NOT NULL) AND (source_attempt_id IS NULL) AND (source_payout_id IS NULL)) OR ((source_order_id IS NULL) AND (checkout_id IS NULL) AND (source_refund_id IS NULL) AND (source_attempt_id IS NULL) AND (source_payout_id IS NOT NULL) AND (seller_id IS NOT NULL)))),
    CONSTRAINT settlement_journal_rates_valid CHECK ((((fee_rate_bps >= 0) AND (fee_rate_bps <= 10000)) AND ((reserve_rate_bps >= 0) AND (reserve_rate_bps <= 10000)))),
    CONSTRAINT settlement_journal_reserve_nonnegative CHECK ((reserve_amount_won >= 0)),
    CONSTRAINT settlement_journal_split_within_gross CHECK (((fee_amount_won + reserve_amount_won) <= gross_amount_won))
);

-- V10: 항목 id는 트랜잭션이 xid를 받은 뒤에 시계를 읽는다. 구동기의 환불 쓰기도 이 기본값을 쓴다.
CREATE FUNCTION settlement_entry_next_id() RETURNS uuid
    LANGUAGE sql VOLATILE
    AS $$ SELECT CASE WHEN pg_current_xact_id() IS NOT NULL THEN uuidv7() END $$;

CREATE TABLE settlement_entry (
    entry_id uuid DEFAULT settlement_entry_next_id() NOT NULL,
    journal_id uuid NOT NULL,
    account_code character varying(32) NOT NULL,
    entry_side character varying(6) NOT NULL,
    amount_won bigint NOT NULL,
    recorded_at timestamp with time zone NOT NULL,
    seller_id uuid,
    CONSTRAINT settlement_entry_account_side CHECK (((((account_code)::text = 'PSP_CLEARING'::text) AND ((entry_side)::text = ANY ((ARRAY['DEBIT'::character varying, 'CREDIT'::character varying])::text[]))) OR (((account_code)::text = 'SELLER_PAYABLE'::text) AND ((entry_side)::text = ANY ((ARRAY['DEBIT'::character varying, 'CREDIT'::character varying])::text[]))) OR (((account_code)::text = 'PLATFORM_FEE'::text) AND ((entry_side)::text = 'CREDIT'::text)) OR (((account_code)::text = 'SELLER_RESERVE'::text) AND ((entry_side)::text = ANY ((ARRAY['DEBIT'::character varying, 'CREDIT'::character varying])::text[]))) OR (((account_code)::text = 'PLATFORM_PAYOUT_FEE'::text) AND ((entry_side)::text = 'DEBIT'::text)) OR (((account_code)::text = 'PLATFORM_PAYOUT_FX_ROUNDING'::text) AND ((entry_side)::text = 'DEBIT'::text)))),
    CONSTRAINT settlement_entry_amount_positive CHECK ((amount_won > 0))
);

-- V10: 판매자 잔액 마감과 커서. 항목 기록 경로는 이 두 표를 건드리지 않는다.
CREATE TABLE settlement_seller_balance_checkpoint (
    seller_id uuid PRIMARY KEY,
    payable_won bigint NOT NULL,
    reserve_won bigint NOT NULL,
    fee_won bigint NOT NULL
);

CREATE TABLE settlement_balance_checkpoint_cursor (
    singleton boolean PRIMARY KEY DEFAULT true CONSTRAINT settlement_balance_checkpoint_cursor_singleton CHECK (singleton),
    entry_id uuid NOT NULL,
    folded_at timestamp with time zone,
    pending_entry_id uuid,
    pending_xid xid8,
    CONSTRAINT settlement_balance_checkpoint_cursor_pending_pair
        CHECK ((pending_entry_id IS NULL) = (pending_xid IS NULL))
);

INSERT INTO settlement_balance_checkpoint_cursor (entry_id) VALUES ('00000000-0000-0000-0000-000000000000');

-- V7: 추가 전용과 분개 균형(지연 제약 트리거). 시드·정리는 session_replication_role=replica로 우회한다.
CREATE FUNCTION reject_settlement_ledger_mutation() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    RAISE EXCEPTION 'settlement_ledger_is_append-only';
END;
$$;

CREATE TRIGGER settlement_journal_append_only BEFORE DELETE OR UPDATE ON settlement_journal
    FOR EACH ROW EXECUTE FUNCTION reject_settlement_ledger_mutation();
CREATE TRIGGER settlement_journal_no_truncate BEFORE TRUNCATE ON settlement_journal
    FOR EACH STATEMENT EXECUTE FUNCTION reject_settlement_ledger_mutation();
CREATE TRIGGER settlement_entry_append_only BEFORE DELETE OR UPDATE ON settlement_entry
    FOR EACH ROW EXECUTE FUNCTION reject_settlement_ledger_mutation();
CREATE TRIGGER settlement_entry_no_truncate BEFORE TRUNCATE ON settlement_entry
    FOR EACH STATEMENT EXECUTE FUNCTION reject_settlement_ledger_mutation();

CREATE FUNCTION assert_settlement_journal_balanced() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    entry_count bigint;
    debit_total numeric;
    credit_total numeric;
BEGIN
    SELECT count(*),
           COALESCE(sum(amount_won) FILTER (WHERE entry_side = 'DEBIT'), 0),
           COALESCE(sum(amount_won) FILTER (WHERE entry_side = 'CREDIT'), 0)
      INTO entry_count, debit_total, credit_total
      FROM settlement_entry
     WHERE journal_id = NEW.journal_id;
    IF entry_count = 0 OR debit_total <> credit_total THEN
        RAISE EXCEPTION 'settlement_journal_unbalanced journal=% entries=% debit=% credit=%',
            NEW.journal_id, entry_count, debit_total, credit_total
            USING ERRCODE = 'integrity_constraint_violation';
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER settlement_journal_entries_balanced AFTER INSERT ON settlement_journal
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION assert_settlement_journal_balanced();
CREATE CONSTRAINT TRIGGER settlement_entry_journal_balanced AFTER INSERT ON settlement_entry
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION assert_settlement_journal_balanced();

-- 구동기 상태(커서, 꼬리 크기). 측정 표가 아니라 하네스 표다.
CREATE TABLE driver_state (
    seller_id uuid PRIMARY KEY,
    cursor uuid NOT NULL,
    tail_rows bigint NOT NULL,
    target_entries bigint NOT NULL,
    total_entries bigint NOT NULL
);
