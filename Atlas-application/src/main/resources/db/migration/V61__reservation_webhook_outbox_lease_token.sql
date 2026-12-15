-- 예약 웹훅 outbox 재claim 시 이전 worker가 새 worker의 상태를 덮어쓰지 않도록 lease token으로 fencing한다.
ALTER TABLE order_inventory_webhook_outbox ADD COLUMN lease_token UUID;
