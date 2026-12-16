-- 환불 provider 호출을 인스턴스 간 lease로 펜스한다. payment_attempt의 phase claim과 같은 규칙이다.
ALTER TABLE payment_refund_operation
    ADD COLUMN provider_call_claim_token uuid,
    ADD COLUMN provider_call_claim_until timestamp with time zone,
    ADD CONSTRAINT payment_refund_operation_provider_call_claim_pair_check
        CHECK ((provider_call_claim_token IS NULL) = (provider_call_claim_until IS NULL)) NOT VALID;
