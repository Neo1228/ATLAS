-- ADR-0175: 광고 예약이 소유하는 불투명 attribution token.
ALTER TABLE ad_bid_reservation ADD COLUMN attribution_token varchar(128);
-- migration-lint: allow-file add-unique -- atlas-ad 전용 table, 운영 배포 전. random token 충돌과 중복 연결을 막는다.
ALTER TABLE ad_bid_reservation
    ADD CONSTRAINT ad_bid_reservation_attribution_token_key UNIQUE (attribution_token);
