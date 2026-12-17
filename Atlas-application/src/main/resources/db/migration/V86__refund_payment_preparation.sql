-- P2: 환불 요청 transaction에서 payment operation 준비와 settlement 예약을 분리하는 durable 준비 단계.
CREATE TABLE refund_payment_preparation (
    refund_id uuid PRIMARY KEY REFERENCES order_refund_request(refund_id),
    status varchar(16) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'DONE', 'FAILED')),
    lease_token uuid,
    lease_until timestamp with time zone,
    attempts integer NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    next_attempt_at timestamp with time zone NOT NULL,
    last_error_code varchar(64),
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT refund_payment_preparation_lease_pair_check
        CHECK ((lease_token IS NULL) = (lease_until IS NULL))
);

CREATE INDEX refund_payment_preparation_due_idx
    ON refund_payment_preparation (next_attempt_at, refund_id)
    WHERE status = 'PENDING';
