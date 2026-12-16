-- load-tests/pool-budget 전용 빈 DB. Flyway 또는 운영 경로에서 실행하지 않는다.
\set ON_ERROR_STOP on
BEGIN;
INSERT INTO inventory_location(location_id,seller_id,location_code,name)
VALUES ('00000000-0000-0000-0000-000000000001', seed_uuid('seller-1'), 'DEFAULT', 'isolated location');

-- 조회 전용 종료 상태: 직접 예약 쓰기, 예열, checkout 모집단에 포함하지 않는다.
INSERT INTO order_inventory_reservation_workflow
   (workflow_id, order_id, idempotency_key, workflow_state, next_attempt_at, created_at, updated_at)
SELECT ('00000000-0000-0000-0001-' || lpad(i::text, 12, '0'))::uuid,
       seed_uuid('read-' || i), 'pb-read-' || i, 'CANCELLED', now(), now(), now()
FROM generate_series(1, 256) AS i;

-- 지연 트리거가 쓰는 원장도 한 트랜잭션에 묶인다. 관측 시각과 실제 최초 커밋 시각을 구분한다.
CREATE SCHEMA budget_probe;
CREATE TABLE budget_probe.first_reserved (
    checkout_id uuid PRIMARY KEY,
    business_key text NOT NULL,
    observed_at timestamptz NOT NULL
);
CREATE FUNCTION budget_probe.on_checkout() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.state <> 'RESERVED' OR NEW.idempotency_key NOT LIKE 'pb-co-%' THEN RETURN NULL; END IF;
    INSERT INTO budget_probe.first_reserved
    SELECT c.checkout_id, c.idempotency_key, clock_timestamp()
      FROM buyer_checkout c
      JOIN purchase_order o ON o.checkout_id=c.checkout_id
      LEFT JOIN order_inventory_reservation_workflow w
        ON w.workflow_id=o.reservation_workflow_id AND w.order_id=o.order_id
     WHERE c.checkout_id=NEW.checkout_id AND c.state='RESERVED'
     GROUP BY c.checkout_id, c.idempotency_key
    HAVING bool_and(o.state='RESERVED' AND w.workflow_id IS NOT NULL AND w.workflow_state='RESERVED')
    ON CONFLICT (checkout_id) DO NOTHING;
    RETURN NULL;
END;
$$;
CREATE CONSTRAINT TRIGGER budget_first_complete
AFTER INSERT OR UPDATE ON buyer_checkout
DEFERRABLE INITIALLY DEFERRED
FOR EACH ROW EXECUTE FUNCTION budget_probe.on_checkout();
COMMIT;
