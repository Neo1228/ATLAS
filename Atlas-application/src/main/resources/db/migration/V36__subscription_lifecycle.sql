-- 반복 구매 상품과 청구서. payment provider auto-charge는 후속이며, 이 단계는 plan/lifecycle/invoice/dunning이다.
CREATE TABLE subscription_plan (
    plan_id uuid NOT NULL,
    seller_id uuid NOT NULL,
    sku_id character varying(128) NOT NULL,
    name character varying(120) NOT NULL,
    amount_won bigint NOT NULL,
    billing_interval_days integer NOT NULL,
    status character varying(16) NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT subscription_plan_pkey PRIMARY KEY (plan_id),
    CONSTRAINT subscription_plan_amount_positive CHECK (amount_won > 0),
    CONSTRAINT subscription_plan_interval_valid CHECK (billing_interval_days BETWEEN 1 AND 366),
    CONSTRAINT subscription_plan_status_valid CHECK (status IN ('ACTIVE', 'INACTIVE'))
);

CREATE TABLE subscription (
    subscription_id uuid NOT NULL,
    plan_id uuid NOT NULL,
    seller_id uuid NOT NULL,
    sku_id character varying(128) NOT NULL,
    buyer_ref character varying(256) NOT NULL,
    quantity integer NOT NULL,
    unit_amount_won bigint NOT NULL,
    billing_interval_days integer NOT NULL,
    status character varying(16) NOT NULL,
    current_period_start timestamp with time zone NOT NULL,
    current_period_end timestamp with time zone NOT NULL,
    next_billing_at timestamp with time zone NOT NULL,
    failed_payment_count integer NOT NULL DEFAULT 0,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT subscription_pkey PRIMARY KEY (subscription_id),
    CONSTRAINT subscription_quantity_positive CHECK (quantity BETWEEN 1 AND 1000),
    CONSTRAINT subscription_unit_amount_positive CHECK (unit_amount_won > 0),
    CONSTRAINT subscription_interval_valid CHECK (billing_interval_days BETWEEN 1 AND 366),
    CONSTRAINT subscription_failed_nonnegative CHECK (failed_payment_count >= 0),
    CONSTRAINT subscription_status_valid CHECK (status IN ('ACTIVE', 'PAUSED', 'PAST_DUE', 'CANCELLED')),
    CONSTRAINT subscription_plan_fk FOREIGN KEY (plan_id) REFERENCES subscription_plan (plan_id)
);

CREATE INDEX subscription_due_idx ON subscription (next_billing_at) WHERE status = 'ACTIVE';
CREATE INDEX subscription_buyer_idx ON subscription (buyer_ref, created_at DESC);

CREATE TABLE subscription_invoice (
    invoice_id uuid NOT NULL,
    subscription_id uuid NOT NULL,
    period_start timestamp with time zone NOT NULL,
    period_end timestamp with time zone NOT NULL,
    amount_won bigint NOT NULL,
    status character varying(16) NOT NULL,
    attempt_count integer NOT NULL DEFAULT 0,
    next_attempt_at timestamp with time zone,
    failure_code character varying(64),
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT subscription_invoice_pkey PRIMARY KEY (invoice_id),
    CONSTRAINT subscription_invoice_amount_positive CHECK (amount_won > 0),
    CONSTRAINT subscription_invoice_period_valid CHECK (period_end > period_start),
    CONSTRAINT subscription_invoice_attempt_nonnegative CHECK (attempt_count >= 0),
    CONSTRAINT subscription_invoice_status_valid CHECK (status IN ('OPEN', 'PAID', 'FAILED', 'VOID')),
    CONSTRAINT subscription_invoice_unique_period UNIQUE (subscription_id, period_start),
    CONSTRAINT subscription_invoice_subscription_fk FOREIGN KEY (subscription_id)
        REFERENCES subscription (subscription_id)
);

CREATE INDEX subscription_invoice_subscription_idx
    ON subscription_invoice (subscription_id, period_start DESC);
