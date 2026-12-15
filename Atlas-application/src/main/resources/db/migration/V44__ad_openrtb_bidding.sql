-- ADR-0170: 광고 입찰·집행(atlas-ad). 입찰 예약과 노출 과금을 같은 예산 버킷에서 조건부 UPDATE로 관리한다.
-- 금액은 모두 micro-won(1 KRW = 1,000,000 micro)이다. CPM을 정수 원 이하 정밀도로 정확히 차감하기 위해서다.

CREATE TABLE ad_campaign (
    campaign_id uuid PRIMARY KEY,
    seller_id uuid NOT NULL,
    name varchar(120) NOT NULL,
    status varchar(16) NOT NULL CHECK (status IN ('DRAFT', 'ACTIVE', 'PAUSED', 'ENDED')),
    daily_budget_won bigint NOT NULL CHECK (daily_budget_won > 0),
    bid_cpm_micros bigint NOT NULL CHECK (bid_cpm_micros > 0),
    starts_at timestamptz NOT NULL,
    ends_at timestamptz NOT NULL,
    site_ids varchar(500) NOT NULL DEFAULT '',
    widths varchar(200) NOT NULL DEFAULT '',
    heights varchar(200) NOT NULL DEFAULT '',
    created_at timestamptz NOT NULL,
    CHECK (ends_at > starts_at)
);

CREATE INDEX ad_campaign_biddable_idx ON ad_campaign (status, starts_at, ends_at);

CREATE TABLE ad_creative (
    creative_id uuid PRIMARY KEY,
    campaign_id uuid NOT NULL REFERENCES ad_campaign (campaign_id) ON DELETE CASCADE,
    name varchar(120) NOT NULL DEFAULT '',
    headline varchar(100) NOT NULL,
    image_url varchar(500) NOT NULL,
    landing_sku_id varchar(80) NOT NULL,
    width int NOT NULL CHECK (width > 0),
    height int NOT NULL CHECK (height > 0),
    status varchar(16) NOT NULL CHECK (status IN ('ACTIVE', 'PAUSED')),
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX ad_creative_campaign_idx ON ad_creative (campaign_id, status, width, height);

CREATE TABLE ad_budget_bucket (
    campaign_id uuid NOT NULL REFERENCES ad_campaign (campaign_id) ON DELETE CASCADE,
    budget_date date NOT NULL,
    limit_won bigint NOT NULL CHECK (limit_won > 0),
    reserved_micros bigint NOT NULL DEFAULT 0 CHECK (reserved_micros >= 0),
    spent_micros bigint NOT NULL DEFAULT 0 CHECK (spent_micros >= 0),
    PRIMARY KEY (campaign_id, budget_date),
    CHECK (spent_micros + reserved_micros <= limit_won * 1000000)
);

CREATE TABLE ad_bid_reservation (
    bid_id uuid PRIMARY KEY,
    request_id varchar(128) NOT NULL,
    imp_id varchar(128) NOT NULL,
    campaign_id uuid NOT NULL REFERENCES ad_campaign (campaign_id),
    budget_date date NOT NULL,
    amount_micros bigint NOT NULL CHECK (amount_micros > 0),
    status varchar(16) NOT NULL CHECK (status IN ('RESERVED', 'WON', 'CHARGED', 'RELEASED', 'EXPIRED')),
    expires_at timestamptz NOT NULL,
    created_at timestamptz NOT NULL,
    UNIQUE (request_id, imp_id, campaign_id)
);

CREATE INDEX ad_bid_reservation_expiry_idx ON ad_bid_reservation (expires_at)
    WHERE status IN ('RESERVED', 'WON');
CREATE INDEX ad_bid_reservation_campaign_idx ON ad_bid_reservation (campaign_id, status);

CREATE TABLE ad_event (
    event_id varchar(128) PRIMARY KEY,
    event_type varchar(16) NOT NULL CHECK (event_type IN ('IMPRESSION', 'CLICK', 'CONVERSION')),
    bid_id uuid NOT NULL REFERENCES ad_bid_reservation (bid_id),
    occurred_at timestamptz NOT NULL,
    received_at timestamptz NOT NULL,
    payload_hash char(64) NOT NULL
);

CREATE UNIQUE INDEX ad_event_one_impression_per_bid_idx ON ad_event (bid_id) WHERE event_type = 'IMPRESSION';
CREATE INDEX ad_event_occurred_idx ON ad_event (occurred_at);

CREATE TABLE ad_billing_ledger (
    entry_id uuid PRIMARY KEY,
    bid_id uuid NOT NULL REFERENCES ad_bid_reservation (bid_id),
    event_id varchar(128) NOT NULL REFERENCES ad_event (event_id),
    entry_type varchar(16) NOT NULL CHECK (entry_type IN ('CHARGE')),
    amount_micros bigint NOT NULL CHECK (amount_micros > 0),
    created_at timestamptz NOT NULL,
    UNIQUE (bid_id, entry_type)
);

CREATE INDEX ad_billing_ledger_event_idx ON ad_billing_ledger (event_id);
