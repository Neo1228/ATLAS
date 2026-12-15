-- ADR-0175: 광고 예약이 소유하는 불투명 attribution token.
-- UNIQUE 제약은 같은 이름의 concurrent unique index를 V59에서 만든다.
ALTER TABLE ad_bid_reservation ADD COLUMN attribution_token varchar(128);
