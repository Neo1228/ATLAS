-- P2: checkout 결제 process outcome에 만료 상태를 추가한다.
ALTER TABLE checkout_payment_process DROP CONSTRAINT checkout_payment_process_outcome_check;
ALTER TABLE checkout_payment_process ADD CONSTRAINT checkout_payment_process_outcome_check
    CHECK (outcome IN ('PAID', 'CANCELLED', 'FAILED', 'EXPIRED')) NOT VALID;
