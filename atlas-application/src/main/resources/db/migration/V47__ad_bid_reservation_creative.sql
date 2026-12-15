-- ADR-0173: 예약이 선택한 소재를 기억해 주문 전환 검증에 사용한다.
ALTER TABLE ad_bid_reservation ADD COLUMN creative_id uuid;
