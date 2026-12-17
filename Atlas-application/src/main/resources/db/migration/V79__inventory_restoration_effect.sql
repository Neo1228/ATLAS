-- 환불 재고 복원 재실행을 막는 idempotency 기록. stock 복원과 같은 transaction에서 기록한다.
CREATE TABLE inventory_restoration_effect (
    effect_key varchar(255) PRIMARY KEY,
    created_at timestamp with time zone NOT NULL
);
