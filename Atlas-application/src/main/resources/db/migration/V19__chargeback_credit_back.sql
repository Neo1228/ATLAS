-- 차지백에서 판매자가 이겨 PayPal 이 역전했던 돈을 돌려준 경우의 재입금(credit-back, ADR-0116).
-- PayPal REST 웹훅에는 "역전 취소" 사건이 없어(ADR-0116 출처 표) 운영자가 PayPal 에서 확인한 거래 id 로 기록한다.
--
-- 1. payment_provider_adjustment 에 재입금 행(kind CREDIT_BACK)을 둔다. provider_resource_id 는 그 거래 id 이고
--    ((kind, provider_resource_id) 유일 인덱스가 멱등을 맡는다), credited_adjustment_id 는 되돌리는 역전 행이다.
--    역전 하나에 재입금은 하나다.
-- 2. settlement_journal 에 재입금 분개(source_credit_back_id = 재입금 행 id)를 더한다. 항목은 원래 역전 분개의 항목을
--    반대 방향으로 옮긴 것이다. 원래 분개는 바꾸지 않는다(V7 추가 전용·균형 트리거가 그대로 걸린다).

ALTER TABLE payment_provider_adjustment DROP CONSTRAINT payment_provider_adjustment_kind_check;
ALTER TABLE payment_provider_adjustment ADD CONSTRAINT payment_provider_adjustment_kind_check
    CHECK (kind IN ('REFUND', 'REVERSAL', 'DENIAL', 'DISPUTE', 'CREDIT_BACK'));

ALTER TABLE payment_provider_adjustment
    ADD COLUMN credited_adjustment_id uuid REFERENCES payment_provider_adjustment (adjustment_id);

-- 재입금 행만 되돌리는 역전을 가리키고, 재입금 행은 반드시 가리킨다.
-- (NOT IN 으로 쓴다: EnumCheckConstraintContractTest 는 "= ANY" 와 "= '값'" 만 값 집합으로 읽는다.)
ALTER TABLE payment_provider_adjustment ADD CONSTRAINT payment_provider_adjustment_credit_back_target
    CHECK ((credited_adjustment_id IS NULL) = (kind NOT IN ('CREDIT_BACK')));

-- 보류와 무차감 종료는 여전히 분쟁에만 있다(V18 제약에 새 종류를 더한다).
ALTER TABLE payment_provider_adjustment DROP CONSTRAINT payment_provider_adjustment_dispute_only_states;
ALTER TABLE payment_provider_adjustment ADD CONSTRAINT payment_provider_adjustment_dispute_only_states CHECK (
    status NOT IN ('HOLD', 'CLOSED') OR kind NOT IN ('REFUND', 'REVERSAL', 'DENIAL', 'CREDIT_BACK'));

CREATE UNIQUE INDEX payment_provider_adjustment_credit_back_once
    ON payment_provider_adjustment (credited_adjustment_id) WHERE credited_adjustment_id IS NOT NULL;

-- 재입금 분개. 기존 네 모양(주문 capture, checkout capture, 환불, 지급)에 다섯째 모양을 더한다.
ALTER TABLE settlement_journal ADD COLUMN source_credit_back_id uuid;
ALTER TABLE settlement_journal DROP CONSTRAINT settlement_journal_owner_xor;
ALTER TABLE settlement_journal ADD CONSTRAINT settlement_journal_owner_xor CHECK (
    (source_credit_back_id IS NULL AND (
        (source_order_id IS NOT NULL AND checkout_id IS NULL AND source_refund_id IS NULL
            AND source_attempt_id IS NOT NULL AND source_payout_id IS NULL)
        OR (source_order_id IS NULL AND checkout_id IS NOT NULL AND source_refund_id IS NULL
            AND source_attempt_id IS NOT NULL AND source_payout_id IS NULL)
        OR (source_order_id IS NOT NULL AND checkout_id IS NULL AND source_refund_id IS NOT NULL
            AND source_attempt_id IS NULL AND source_payout_id IS NULL)
        OR (source_order_id IS NULL AND checkout_id IS NULL AND source_refund_id IS NULL
            AND source_attempt_id IS NULL AND source_payout_id IS NOT NULL AND seller_id IS NOT NULL)))
    OR (source_credit_back_id IS NOT NULL AND source_order_id IS NOT NULL AND seller_id IS NOT NULL
        AND checkout_id IS NULL AND source_refund_id IS NULL AND source_attempt_id IS NULL
        AND source_payout_id IS NULL));

CREATE UNIQUE INDEX settlement_journal_credit_back_unique
    ON settlement_journal (source_credit_back_id) WHERE source_credit_back_id IS NOT NULL;
