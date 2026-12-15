-- ADR-0175: 귀속 창이 지난 미매칭 예약을 reconciliation에서 제외하기 위한 종료 시각.
ALTER TABLE ad_bid_reservation ADD COLUMN conversion_closed_at timestamptz;
