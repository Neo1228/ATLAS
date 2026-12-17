-- P2: 환불 결과 event를 payment transaction의 outbox에 저장하고 relay와 Kafka consumer로 주문에 전달한다.
CREATE TABLE payment_refund_result_outbox (
    refund_operation_id uuid PRIMARY KEY REFERENCES payment_refund_operation(refund_operation_id),
    attempt_id uuid NOT NULL,
    result_status varchar(16) NOT NULL CHECK (result_status IN ('COMPLETED', 'FAILED')),
    provider_refund_id varchar(128),
    amount_won bigint NOT NULL CHECK (amount_won > 0),
    currency varchar(3) NOT NULL CHECK (currency = 'KRW'),
    aggregate_version integer NOT NULL DEFAULT 1 CHECK (aggregate_version > 0),
    status varchar(16) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'PUBLISHED', 'DONE')),
    lease_token uuid,
    lease_until timestamp with time zone,
    attempts integer NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    next_attempt_at timestamp with time zone NOT NULL,
    last_error_code varchar(64),
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT payment_refund_result_outbox_lease_pair_check
        CHECK ((lease_token IS NULL) = (lease_until IS NULL))
);

CREATE INDEX payment_refund_result_outbox_due_idx
    ON payment_refund_result_outbox (next_attempt_at, refund_operation_id)
    WHERE status = 'PENDING';
