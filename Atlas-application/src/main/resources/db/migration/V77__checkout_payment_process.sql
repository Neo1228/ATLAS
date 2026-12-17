-- P2: checkout 결제 결과 적용을 도메인별 local transaction 단계로 나누는 process manager.
CREATE TABLE checkout_payment_process (
    checkout_id uuid PRIMARY KEY REFERENCES buyer_checkout(checkout_id),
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
    CONSTRAINT checkout_payment_process_lease_pair_check
        CHECK ((lease_token IS NULL) = (lease_until IS NULL))
);

CREATE INDEX checkout_payment_process_due_idx
    ON checkout_payment_process (next_attempt_at, checkout_id)
    WHERE status = 'PENDING';
