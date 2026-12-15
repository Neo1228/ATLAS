-- ADR-0174: 빈도 제한 예약 슬롯을 LOST·만료 시 해제할 수 있게 키를 기록한다.
ALTER TABLE ad_bid_reservation ADD COLUMN frequency_key varchar(255);
