-- P2: 주문 결제 process outcome에 만료 상태를 추가한다.
ALTER TABLE order_payment_process DROP CONSTRAINT order_payment_process_outcome_check;
ALTER TABLE order_payment_process ADD CONSTRAINT order_payment_process_outcome_check
    CHECK (outcome IN ('PAID', 'CANCELLED', 'FAILED', 'EXPIRED')) NOT VALID;
