-- 결제·원장 대조(EXP-128, ADR-0119)의 두 영속 상태. V22 뒤에 적용한다.
-- checkpoint: 윈도우마다 인스턴스 하나만 실행하게 하는 공유 lease와 마지막 성공 시각.
CREATE TABLE payment_provider_reconciliation_checkpoint (
    job_key character varying(64) NOT NULL,
    last_successful_at timestamp with time zone,
    last_completed_at timestamp with time zone,
    lease_token uuid,
    lease_until timestamp with time zone,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT payment_provider_reconciliation_checkpoint_pkey PRIMARY KEY (job_key),
    CONSTRAINT payment_provider_reconciliation_checkpoint_lease_pair_check CHECK (((lease_token IS NULL) = (lease_until IS NULL)))
);

-- pull observation: webhook event id와 분리된, provider 스냅숏 사실의 멱등 키.
-- resource_type은 REFUND·DISPUTE, facts_hash는 canonical 사실의 SHA-256 hex다.
CREATE TABLE payment_provider_pull_observation (
    resource_type character varying(32) NOT NULL,
    provider_resource_id character varying(128) NOT NULL,
    facts_hash character varying(64) NOT NULL,
    observed_at timestamp with time zone NOT NULL,
    CONSTRAINT payment_provider_pull_observation_pkey
        PRIMARY KEY (resource_type, provider_resource_id, facts_hash),
    CONSTRAINT payment_provider_pull_observation_facts_hash_check
        CHECK (facts_hash ~ '^[0-9a-f]{64}$')
);
