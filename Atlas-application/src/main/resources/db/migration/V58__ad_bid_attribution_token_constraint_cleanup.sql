-- ADR-0175: 이전 V55가 만든 non-concurrent unique constraint를 제거하고 concurrent index로 대체한다.
-- 이미 운영 DB에 없던 새 table/column이므로 fresh DB에서는 no-op이다.
ALTER TABLE ad_bid_reservation
    DROP CONSTRAINT IF EXISTS ad_bid_reservation_attribution_token_key;
