-- ADR-0184: 여러 replica가 같은 환율 quote와 fetched_at·backoff를 공유하도록 DB에 마지막 성공값을 둔다.
CREATE TABLE payment_fx_quote (
    id smallint PRIMARY KEY DEFAULT 1 CHECK (id = 1),
    won_per_usd numeric(18, 6) NOT NULL CHECK (won_per_usd > 0),
    source varchar(128) NOT NULL,
    as_of_date date NOT NULL,
    fetched_at timestamptz NOT NULL,
    retry_not_before timestamptz,
    updated_at timestamptz NOT NULL
);
