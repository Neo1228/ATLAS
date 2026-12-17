-- P2: 환불 결제 결과 적용을 도메인별 local transaction 단계로 나누는 process manager.
CREATE TABLE refund_payment_process (
    refund_id uuid PRIMARY KEY REFERENCES order_refund_request(refund_id),
    payment_operation_id uuid NOT NULL,
    outcome varchar(16) NOT NULL CHECK (outcome IN ('COMPLETED', 'FAILED')),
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
    CONSTRAINT refund_payment_process_lease_pair_check
        CHECK ((lease_token IS NULL) = (lease_until IS NULL))
);

CREATE INDEX refund_payment_process_due_idx
    ON refund_payment_process (next_attempt_at, refund_id)
    WHERE status = 'PENDING';
