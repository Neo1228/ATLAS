-- EXP-178, ADR-0161: 한 capture 의 환불 합계가 capture 를 넘지 못하게 DB 가 마지막으로 지킨다.
--
-- 앱은 payment_attempt 행 잠금과 advisory lock 아래에서 합계를 읽고 상한을 검사한다(ADR-0133). 이 잠금을 잡지 않는 경로가
-- 하나라도 생기면(새 코드, 다른 복제본의 버그, 수동 SQL) 두 트랜잭션이 같은 합계를 읽고 각각 상한 안이라고 판단해
-- capture 를 넘겨 환불한다. 잠금을 뺀 변이 시험에서 10,007원 capture 에 38,445원이 받아들여졌다(EXP-178).
--
-- 1. payment_attempt_refunded: DB 쪽 환불 합계의 단일 정의. 우리 환불 작업(FAILED 제외)과 provider 발 환불·역전·분쟁 차감
--    (POSTING, POSTED)을 더하고 재입금(CREDIT_BACK)을 뺀다. 아래 트리거가 이 함수를 쓴다.
--    앱의 PaymentRefundRepository.refundedTotalsForAttempt 와 ledger-audit.sql 의 PAYMENT_REFUND_EXCEEDS_CAPTURE(집합 질의)는
--    같은 정의를 따로 갖고(롤백이 앱과 독립이도록 함수에 의존하지 않는다), 세 값이 같다는 것을 통합 시험이 지킨다.
-- 2. 지연 제약 트리거: 환불 작업이나 차감이 새로 합계에 들어가는 행에서, 커밋 직전에 payment_attempt 행을 잠그고 합계를
--    다시 읽는다. 앱이 이미 그 행을 잠갔다면 같은 트랜잭션이라 추가 대기가 없고, 잠그지 않은 경로는 여기서 줄을 서서
--    먼저 커밋된 쪽의 행을 보고 거절된다.
--
-- 트리거의 잠금은 FOR NO KEY UPDATE 다. 환불 작업 INSERT 의 외래 키 검사가 payment_attempt 행에 FOR KEY SHARE 를 잡으므로
-- FOR UPDATE 를 쓰면 잠금 없는 두 작성자가 서로의 KEY SHARE 를 기다리다 교착(40P01)한다(첫 구현에서 8개 작성자 중 7개가
-- 그렇게 거절됐다). NO KEY UPDATE 는 KEY SHARE 와 충돌하지 않고 NO KEY UPDATE 끼리만 줄을 세운다.
--
-- 기존 행은 검사하지 않는다(트리거는 새 쓰기에만 발동). 적용 전 점검: ledger-audit.sql 의 PAYMENT_REFUND_EXCEEDS_CAPTURE 가 0이어야 한다.
-- 롤백: scripts/db/rollback/V39__undo_payment_refund_cap_guard.sql.

CREATE FUNCTION payment_attempt_refunded(p_attempt_id uuid, OUT amount_won bigint, OUT provider_amount_minor bigint)
    LANGUAGE sql STABLE
    AS $$
    SELECT COALESCE(SUM(refunded.amount_won), 0)::bigint,
           COALESCE(SUM(refunded.provider_amount_minor), 0)::bigint
    FROM (
        SELECT o.amount_won, o.provider_amount_minor FROM payment_refund_operation o
        WHERE o.attempt_id = p_attempt_id AND o.refund_state <> 'FAILED'
        UNION ALL
        SELECT CASE WHEN a.kind = 'CREDIT_BACK' THEN -a.amount_won ELSE a.amount_won END,
               CASE WHEN a.kind = 'CREDIT_BACK' THEN -a.provider_amount_minor ELSE a.provider_amount_minor END
        FROM payment_provider_adjustment a
        WHERE a.attempt_id = p_attempt_id AND a.kind IN ('REFUND', 'REVERSAL', 'DISPUTE', 'CREDIT_BACK')
          AND a.status IN ('POSTING', 'POSTED')
    ) refunded
    $$;

CREATE FUNCTION assert_payment_refund_within_capture() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    capture_won bigint;
    capture_minor bigint;
    refunded record;
BEGIN
    SELECT total_won, provider_amount_minor INTO capture_won, capture_minor
      FROM payment_attempt WHERE attempt_id = NEW.attempt_id FOR NO KEY UPDATE;
    IF capture_won IS NULL THEN
        RETURN NULL;
    END IF;
    SELECT * INTO refunded FROM payment_attempt_refunded(NEW.attempt_id);
    IF refunded.amount_won > capture_won
       OR (capture_minor IS NOT NULL AND refunded.provider_amount_minor > capture_minor) THEN
        RAISE EXCEPTION 'payment_refund_exceeds_capture attempt=% refunded_won=% capture_won=% refunded_minor=% capture_minor=%',
            NEW.attempt_id, refunded.amount_won, capture_won, refunded.provider_amount_minor, capture_minor
            USING ERRCODE = 'integrity_constraint_violation';
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER payment_refund_operation_within_capture AFTER INSERT ON payment_refund_operation
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION assert_payment_refund_within_capture();
CREATE CONSTRAINT TRIGGER payment_provider_adjustment_insert_within_capture AFTER INSERT ON payment_provider_adjustment
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
    WHEN (NEW.attempt_id IS NOT NULL AND NEW.status IN ('POSTING', 'POSTED'))
    EXECUTE FUNCTION assert_payment_refund_within_capture();
CREATE CONSTRAINT TRIGGER payment_provider_adjustment_status_within_capture AFTER UPDATE OF status ON payment_provider_adjustment
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
    WHEN (NEW.attempt_id IS NOT NULL AND NEW.status IN ('POSTING', 'POSTED') AND OLD.status NOT IN ('POSTING', 'POSTED'))
    EXECUTE FUNCTION assert_payment_refund_within_capture();
