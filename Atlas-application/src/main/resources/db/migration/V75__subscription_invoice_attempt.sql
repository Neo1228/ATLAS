-- 한 청구서에서 같은 결과를 다시 받아도 최초 응답을 재생한다. 기존 청구서는 변경하지 않는다.
CREATE TABLE subscription_invoice_attempt (
    invoice_id uuid NOT NULL,
    request_key character varying(128) NOT NULL,
    action character varying(16) NOT NULL,
    request_failure_code character varying(64),
    recorded_at timestamp with time zone NOT NULL,
    status_after character varying(16) NOT NULL,
    count_after integer NOT NULL,
    next_attempt_after timestamp with time zone,
    failure_code_after character varying(64),
    CONSTRAINT subscription_invoice_attempt_pkey PRIMARY KEY (invoice_id, request_key),
    CONSTRAINT subscription_invoice_attempt_invoice_fk FOREIGN KEY (invoice_id)
        REFERENCES subscription_invoice (invoice_id),
    CONSTRAINT subscription_invoice_attempt_key_valid CHECK (length(request_key) > 0),
    CONSTRAINT subscription_invoice_attempt_action_valid CHECK (action IN ('PAID', 'FAILED')),
    CONSTRAINT subscription_invoice_attempt_status_valid CHECK (status_after IN ('OPEN', 'PAID', 'FAILED')),
    CONSTRAINT subscription_invoice_attempt_result_valid CHECK (
        ('PAID' = action AND request_failure_code IS NULL AND 'PAID' = status_after
            AND count_after BETWEEN 0 AND 2 AND next_attempt_after IS NULL)
        OR ('FAILED' = action AND request_failure_code IS NOT NULL AND length(request_failure_code) > 0
            AND failure_code_after IS NOT NULL AND failure_code_after = request_failure_code
            AND (('OPEN' = status_after AND count_after BETWEEN 1 AND 2 AND next_attempt_after IS NOT NULL)
                OR ('FAILED' = status_after AND count_after = 3 AND next_attempt_after IS NULL)))
    )
);
