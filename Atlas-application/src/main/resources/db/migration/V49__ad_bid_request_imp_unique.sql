-- ADR-0173: 다중 인스턴스에 같은 OpenRTB 요청이 재시도돼도 imp당 입찰 예약이 하나만 남게 한다.
-- migration-lint: allow-file add-unique -- V44에서 추가한 atlas-ad 전용 table(운영 배포 전)의 유일성 강화
ALTER TABLE ad_bid_reservation DROP CONSTRAINT IF EXISTS ad_bid_reservation_request_id_imp_id_campaign_id_key;
ALTER TABLE ad_bid_reservation
    ADD CONSTRAINT ad_bid_reservation_request_imp_key UNIQUE (request_id, imp_id);
