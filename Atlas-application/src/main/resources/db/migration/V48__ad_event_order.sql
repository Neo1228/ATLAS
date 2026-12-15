-- ADR-0173: 실제 PAID 주문과 연결된 전환 이벤트를 기록한다.
ALTER TABLE ad_event ADD COLUMN order_id uuid;
