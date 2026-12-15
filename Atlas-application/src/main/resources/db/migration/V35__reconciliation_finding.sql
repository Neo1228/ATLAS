-- 원장 드리프트 scanner의 운영자 검토 queue(ADR-0135). 자금 이동 없이 finding만 기록한다.
CREATE TABLE reconciliation_finding (
    finding_id uuid NOT NULL,
    check_name character varying(64) NOT NULL,
    source_type character varying(32) NOT NULL,
    source_id character varying(128) NOT NULL,
    first_seen_at timestamp with time zone NOT NULL,
    last_seen_at timestamp with time zone NOT NULL,
    status character varying(16) NOT NULL,
    resolved_by character varying(128),
    resolved_at timestamp with time zone,
    resolution_note character varying(512),
    CONSTRAINT reconciliation_finding_pkey PRIMARY KEY (finding_id),
    CONSTRAINT reconciliation_finding_key_unique UNIQUE (check_name, source_type, source_id),
    CONSTRAINT reconciliation_finding_status_valid CHECK (status IN ('OPEN', 'RESOLVED')),
    CONSTRAINT reconciliation_finding_resolution_complete CHECK (
        (status = 'OPEN' AND resolved_by IS NULL AND resolved_at IS NULL AND resolution_note IS NULL)
        OR (status = 'RESOLVED' AND resolved_by IS NOT NULL AND resolved_at IS NOT NULL
            AND resolution_note IS NOT NULL)
    )
);

CREATE INDEX reconciliation_finding_open_idx
    ON reconciliation_finding (status, last_seen_at DESC);
