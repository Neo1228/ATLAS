-- V68의 provider call claim pair 제약을 검증한다. ADD CONSTRAINT 시 table scan을 피하고 별도 validation으로 분리한다.
ALTER TABLE payment_refund_operation VALIDATE CONSTRAINT payment_refund_operation_provider_call_claim_pair_check;
