-- P2: 주문 결제 결과 적용을 도메인별 local transaction 단계로 나누는 process manager.
-- 각 단계는 멱등한 공개 계약을 다시 호출하므로 lease 만료 뒤 재시도해도 중복 효과가 없다.
CREATE TABLE order_payment_process (
    order_id uuid PRIMARY KEY REFERENCES purchase_order(order_id),
    attempt_id uuid,
    outcome varchar(16) NOT NULL CHECK (outcome IN ('PAID', 'CANCELLED', 'FAILED')),
    required_steps integer NOT NULL CHECK (required_steps > 0),
    completed_steps integer NOT NULL DEFAULT 0 CHECK (completed_steps >= 0),
    status varchar(16) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'DONE', 'FAILED')),
    lease_token uuid,
    lease_until timestamp with time zone,
    attempts integer NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    next_attempt_at timestamp with time zone NOT NULL,
    last_error_code varchar(64),
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT order_payment_process_lease_pair_check
        CHECK ((lease_token IS NULL) = (lease_until IS NULL))
);

CREATE INDEX order_payment_process_due_idx
    ON order_payment_process (next_attempt_at, order_id)
    WHERE status = 'PENDING';
