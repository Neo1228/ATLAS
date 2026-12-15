-- ADR-0175: attribution token UNIQUE 인덱스를 concurrent로 만든다. null은 기본 Postgres unique처럼 중복 허용한다.
CREATE UNIQUE INDEX CONCURRENTLY IF NOT EXISTS ad_bid_reservation_attribution_token_uidx
    ON ad_bid_reservation (attribution_token);
