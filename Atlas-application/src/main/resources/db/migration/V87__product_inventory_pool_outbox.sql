-- P2: SKU 등록 뒤 inventory pool 생성을 catalog transaction 밖으로 분리하는 outbox.
CREATE TABLE product_inventory_pool_outbox (
    seller_id uuid NOT NULL,
    sku_id varchar(128) NOT NULL,
    initial_stock integer NOT NULL CHECK (initial_stock >= 0),
    status varchar(16) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'DONE')),
    lease_token uuid,
    lease_until timestamp with time zone,
    attempts integer NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    next_attempt_at timestamp with time zone NOT NULL,
    last_error_code varchar(64),
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    PRIMARY KEY (seller_id, sku_id),
    CONSTRAINT product_inventory_pool_outbox_lease_pair_check
        CHECK ((lease_token IS NULL) = (lease_until IS NULL))
);

CREATE INDEX product_inventory_pool_outbox_due_idx
    ON product_inventory_pool_outbox (next_attempt_at, seller_id, sku_id)
    WHERE status = 'PENDING';
