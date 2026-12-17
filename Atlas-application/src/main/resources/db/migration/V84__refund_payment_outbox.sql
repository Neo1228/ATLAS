-- P2: 환불 provider 실행 event을 주문 transaction의 outbox에 저장하고 relay와 Kafka consumer로 전달한다.
CREATE TABLE refund_payment_outbox (
    refund_id uuid PRIMARY KEY REFERENCES order_refund_request(refund_id),
    payment_operation_id uuid NOT NULL UNIQUE,
    order_id uuid NOT NULL,
    checkout_id uuid,
    amount_won bigint NOT NULL CHECK (amount_won > 0),
    payment_idempotency_key varchar(128) NOT NULL,
    status varchar(16) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'PUBLISHED', 'DONE')),
    lease_token uuid,
    lease_until timestamp with time zone,
    attempts integer NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    next_attempt_at timestamp with time zone NOT NULL,
    last_error_code varchar(64),
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT refund_payment_outbox_lease_pair_check
        CHECK ((lease_token IS NULL) = (lease_until IS NULL))
);

CREATE INDEX refund_payment_outbox_due_idx
    ON refund_payment_outbox (next_attempt_at, refund_id)
    WHERE status = 'PENDING';
