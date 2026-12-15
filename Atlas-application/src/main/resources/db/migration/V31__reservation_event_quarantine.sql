CREATE TABLE order_inventory_event_quarantine (
    event_seq bigint PRIMARY KEY,
    tx_id xid8 NOT NULL,
    workflow_id uuid NOT NULL,
    order_id uuid NOT NULL,
    aggregate_version integer NOT NULL,
    event_type character varying(64) NOT NULL,
    last_error_code character varying(64),
    occurred_at timestamp with time zone NOT NULL,
    actor character varying(128) NOT NULL,
    reason character varying(500) NOT NULL,
    quarantined_at timestamp with time zone NOT NULL,
    payload jsonb NOT NULL
);
