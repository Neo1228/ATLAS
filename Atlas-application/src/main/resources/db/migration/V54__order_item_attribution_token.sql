-- ADR-0175: 주문 항목이 결제 완료 후 서버 전환 reconciliation에 쓰는 attribution token을 보존한다.
ALTER TABLE order_item ADD COLUMN attribution_token varchar(128);
